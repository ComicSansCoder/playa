package app.playa.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.online.Online
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer

/**
 * A Media3 [Player] whose audio comes from libVLC. Media3 supplies the media session,
 * notification and lock-screen controls; libVLC supplies format support.
 * The queue is kept here; shuffle reorders it in place and remembers the original order.
 */
@UnstableApi
class VlcPlayer(private val ctx: Context, private var replayGain: String = "Off") : SimpleBasePlayer(Looper.getMainLooper()) {
    private class Entry(val uid: Long, val track: Track)

    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Audio only, and nothing libVLC would fetch or open on its own: no subtitle files looked
    // for next to the media, no artwork or metadata fetched from the network, no cookies passed on.
    private fun options() = arrayListOf("--no-video", "--audio-time-stretch", "--http-reconnect",
        "--no-sub-autodetect-file", "--no-metadata-network-access", "--no-http-forward-cookies", "--no-stats",
        "--audio-replay-gain-mode=" + when (replayGain) { "Track" -> "track"; "Album" -> "album"; else -> "none" })
    private var vlc = LibVLC(ctx, options())
    private var mp = VlcMediaPlayer(vlc)
    private var nextUid = 1L

    private var queue = mutableListOf<Entry>()
    private var unshuffled: MutableList<Entry>? = null
    private var index = 0
    private var playWhenReady = false
    private var state = STATE_IDLE
    private var repeat = REPEAT_MODE_OFF
    private var shuffle = false
    private var error: PlaybackException? = null
    private var speed = 1f

    private var loadJob: Job? = null
    private var loadedUid = -1L      // entry whose media is set on libVLC
    private var started = false      // libVLC has been told to play that media at least once
    private var pendingSeekMs = 0L   // applied once libVLC is playing
    private var lengthMs = 0L
    private var pfd: ParcelFileDescriptor? = null

    init { listen() }

    private fun listen() {
        mp.setEventListener { e ->
            when (e.type) {
                VlcMediaPlayer.Event.Playing -> {
                    state = STATE_READY
                    prefetchNext()
                    if (pendingSeekMs > 0) { mp.time = pendingSeekMs; pendingSeekMs = 0 }
                    if (speed != 1f) mp.rate = speed
                    if (!playWhenReady) mp.pause()
                }
                VlcMediaPlayer.Event.Buffering -> state = if (e.buffering < 100f && started) STATE_BUFFERING else STATE_READY
                VlcMediaPlayer.Event.LengthChanged -> lengthMs = mp.length
                VlcMediaPlayer.Event.EndReached -> { val from = mp; Handler(Looper.getMainLooper()).post { if (from === mp) onEnded() }; return@setEventListener }
                VlcMediaPlayer.Event.EncounteredError -> fail(IllegalStateException("libVLC couldn't play this track"))
                else -> return@setEventListener
            }
            invalidateState()
        }
    }

    // ---------- Sound: ReplayGain, equaliser, volume ----------

    /**
     * ReplayGain is a libVLC-wide setting, so changing it means a new libVLC: the track carries on
     * from where it was.
     */
    fun setReplayGain(mode: String) {
        if (mode == replayGain) return
        replayGain = mode
        val pos = positionMs()
        val wasLoaded = loadedUid >= 0 && loadedUid == queue.getOrNull(index)?.uid
        loadJob?.cancel()
        mp.setEventListener(null); mp.stop(); mp.release(); vlc.release()
        vlc = LibVLC(ctx, options()); mp = VlcMediaPlayer(vlc)
        listen(); applyEqualizer(); started = false; loadedUid = -1
        if (wasLoaded) load(index, pos) else invalidateState()
    }

    private var eqPreset: String = "Off"

    /** The equaliser's presets, by name, as libVLC has them. */
    val equalizerPresets: List<String> by lazy { (0 until VlcMediaPlayer.Equalizer.getPresetCount()).map { VlcMediaPlayer.Equalizer.getPresetName(it) } }

    /** "Off", or the name of one of [equalizerPresets]. */
    fun setEqualizer(preset: String) { eqPreset = preset; applyEqualizer() }

    private fun applyEqualizer() {
        val i = equalizerPresets.indexOf(eqPreset)
        mp.setEqualizer(if (i < 0) null else VlcMediaPlayer.Equalizer.createFromPreset(i))
    }

    /** libVLC's volume, 0–100 (used by the sleep timer to fade out). */
    var volume: Int
        get() = mp.volume
        set(v) { mp.volume = v.coerceIn(0, 100) }

    /** Pause when the playing track ends (the sleep timer's "end of track"); [onPausedAtEnd] is told. */
    var pauseAtEnd = false
    var onPausedAtEnd: (() -> Unit)? = null

    // ---------- Track <-> MediaItem ----------

    private fun Track.toItem(): MediaItem = MediaItem.Builder()
        .setMediaId(key)
        .setUri(uri)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(uri)).build())
        .setMediaMetadata(MediaMetadata.Builder()
            .setTitle(title).setArtist(artist).setAlbumTitle(album)
            .setArtworkUri(artUri?.let(Uri::parse))
            .setDurationMs(durationMs.takeIf { it > 0 })
            .setExtras(Bundle().apply { putString("folder", folder); putLong("albumId", albumId) })
            .setIsPlayable(true).setIsBrowsable(false)
            .build())
        .build()

    private fun MediaItem.toTrack(): Track {
        val m = mediaMetadata
        val u = localConfiguration?.uri ?: requestMetadata.mediaUri
        return Track(
            key = mediaId,
            uri = u?.toString() ?: mediaId.substringAfter("web:"),
            title = m.title?.toString() ?: "Unknown",
            artist = m.artist?.toString() ?: "",
            album = m.albumTitle?.toString(),
            durationMs = m.durationMs ?: 0,
            artUri = m.artworkUri?.toString(),
            folder = m.extras?.getString("folder"),
            albumId = m.extras?.getLong("albumId") ?: 0,
        )
    }

    private fun entries(items: List<MediaItem>) = items.map { Entry(nextUid++, it.toTrack()) }

    // ---------- Public helpers for the UI ----------

    val queueTracks: List<Track> get() = queue.map { it.track }
    val currentTrack: Track? get() = queue.getOrNull(index)?.track
    /** True while an online track is being resolved or is buffering. */
    val isBuffering: Boolean get() = state == STATE_BUFFERING

    /**
     * Whether a file address may be opened: only documents inside the folders the user chose
     * (set by the app). Anything else, such as another app's provider or a file:// path, is refused
     * before libVLC sees a byte of it.
     */
    var allowLocal: (Uri) -> Boolean = { false }

    private fun openLocal(uri: String): ParcelFileDescriptor {
        val u = Uri.parse(uri)
        if (!allowLocal(u)) error("This file isn't in a folder Playa was given")
        return ctx.contentResolver.openFileDescriptor(u, "r") ?: error("File not found")
    }

    /** The stream address a site gave us, if it's plain http(s); libVLC could otherwise open smb://, file:// and more. */
    private fun streamUrl(url: String): String {
        val u = Uri.parse(url)
        require(u.scheme == "https" || u.scheme == "http") { "The site gave an address Playa won't open" }
        require(!u.host.isNullOrBlank()) { "The site gave an address Playa won't open" }
        return url
    }

    /** Finds the file on the phone for a stream you already own (set by the app). */
    var localFor: ((Track) -> Track?)? = null
    private fun own(t: List<Track>) = t.map { if (it.isOnline) localFor?.invoke(it) ?: it else it }

    /** Replaces everything after the current track with [tracks] (a mix). */
    fun replaceUpcoming(tracks: List<Track>) {
        if (mediaItemCount == 0) return playTracks(tracks)
        val after = currentMediaItemIndex + 1
        if (after < mediaItemCount) removeMediaItems(after, mediaItemCount)
        addMediaItems(own(tracks).map { it.toItem() })
    }

    fun playTracks(tracks0: List<Track>, start: Int = 0, shuffled: Boolean = false) {
        if (tracks0.isEmpty()) return
        val tracks = own(tracks0)
        shuffleModeEnabled = false
        setMediaItems(tracks.map { it.toItem() }, start.coerceIn(tracks.indices), 0)
        if (shuffled) shuffleModeEnabled = true
        prepare(); play()
    }

    /** Puts back a saved queue, paused at [positionMs], without starting playback. */
    fun restore(tracks: List<Track>, index: Int, positionMs: Long, repeatMode: Int, shuffled: Boolean) {
        if (tracks.isEmpty()) return
        setMediaItems(tracks.map { it.toItem() }, index.coerceIn(tracks.indices), positionMs)
        repeat = repeatMode; shuffle = shuffled
        state = STATE_READY
        invalidateState()
    }

    /** Moves a queue entry up or down by one. */
    fun nudge(i: Int, by: Int) { val j = i + by; if (i in 0 until mediaItemCount && j in 0 until mediaItemCount) moveMediaItem(i, j) }

    fun playNext(tracks: List<Track>) {
        if (mediaItemCount == 0) return playTracks(tracks)
        addMediaItems(currentMediaItemIndex + 1, own(tracks).map { it.toItem() })
    }

    fun enqueue(tracks: List<Track>) {
        if (mediaItemCount == 0) return playTracks(tracks)
        addMediaItems(own(tracks).map { it.toItem() })
    }

    /**
     * Counts changes to the queue made through the player (by hand, or by anything but [arrange]),
     * so a mix being sorted in the background can tell it's been edited and leave it alone.
     */
    var queueEdits = 0L; private set

    /**
     * Reorders the queue without anything being added or removed: the places after [after]
     * held by tracks keyed in [ranked] are refilled in that order (see MixRanker.arrange).
     * Not while shuffled: shuffle has its own order to keep.
     */
    fun arrange(ranked: List<String>, after: Int) {
        if (shuffle || queue.isEmpty()) return
        val order = app.playa.discover.MixRanker.arrange(queue.map { it.track.key }, after, ranked)
        val byKey = HashMap<String, ArrayDeque<Entry>>()
        queue.forEachIndexed { i, e -> if (i > after) byKey.getOrPut(e.track.key) { ArrayDeque() }.addLast(e) }
        val cur = queue.getOrNull(index)
        val next = queue.mapIndexed { i, e -> if (i <= after) e else byKey.getValue(order[i]).removeFirst() }
        if (next.map { it.uid } == queue.map { it.uid }) return
        queue = next.toMutableList()
        index = cur?.let { queue.indexOf(it) }?.coerceAtLeast(0) ?: 0
        invalidateState()
    }

    /** Puts back [tracks] at [at] (undoing a removal from the queue). */
    fun insert(at: Int, tracks: List<Track>) = addMediaItems(at.coerceIn(0, mediaItemCount), tracks.map { it.toItem() })

    // ---------- SimpleBasePlayer ----------

    override fun getState(): State {
        val commands = Player.Commands.Builder().addAll(
            COMMAND_PLAY_PAUSE, COMMAND_PREPARE, COMMAND_STOP, COMMAND_RELEASE,
            COMMAND_SEEK_TO_DEFAULT_POSITION, COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS,
            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_MEDIA_ITEM,
            COMMAND_SEEK_BACK, COMMAND_SEEK_FORWARD,
            COMMAND_SET_SHUFFLE_MODE, COMMAND_SET_REPEAT_MODE, COMMAND_SET_SPEED_AND_PITCH,
            COMMAND_GET_CURRENT_MEDIA_ITEM, COMMAND_GET_TIMELINE, COMMAND_GET_METADATA,
            COMMAND_SET_MEDIA_ITEM, COMMAND_CHANGE_MEDIA_ITEMS,
        ).build()
        val playlist = queue.mapIndexed { i, e ->
            val dur = if (i == index && lengthMs > 0) lengthMs else e.track.durationMs
            MediaItemData.Builder(e.uid)
                .setMediaItem(e.track.toItem())
                .setDurationUs(if (dur > 0) dur * 1000 else C.TIME_UNSET)
                .setIsSeekable(true)
                .build()
        }
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(if (queue.isEmpty()) C.INDEX_UNSET else index)
            .setPlayWhenReady(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (queue.isEmpty()) STATE_IDLE else state)
            .setRepeatMode(repeat)
            .setShuffleModeEnabled(shuffle)
            .setPlayerError(error)
            .setPlaybackParameters(PlaybackParameters(speed))
            .setContentPositionMs(PositionSupplier { positionMs() })
            .build()
    }

    private fun positionMs(): Long =
        if (pendingSeekMs > 0 || !started || loadedUid != queue.getOrNull(index)?.uid) pendingSeekMs
        else mp.time.coerceAtLeast(0)

    override fun handleSetPlayWhenReady(play: Boolean): ListenableFuture<*> {
        playWhenReady = play
        if (play) {
            if (state == STATE_ENDED && queue.isNotEmpty()) load(index, 0)
            else if (loadedUid == queue.getOrNull(index)?.uid) { mp.play(); started = true }
            else if ((state == STATE_IDLE || state == STATE_READY) && queue.isNotEmpty() && loadJob?.isActive != true) load(index, pendingSeekMs)
        } else if (started) mp.pause()
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        error = null
        if (queue.isNotEmpty() && loadedUid != queue[index].uid && loadJob?.isActive != true) load(index, pendingSeekMs)
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        loadJob?.cancel(); mp.stop(); started = false; loadedUid = -1; state = STATE_IDLE
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        handleStop(); main.cancel(); mp.release(); vlc.release(); pfd?.close()
        return done()
    }

    override fun handleSetRepeatMode(mode: Int): ListenableFuture<*> { repeat = mode; return done() }

    override fun handleSetPlaybackParameters(p: PlaybackParameters): ListenableFuture<*> {
        speed = p.speed; if (started) mp.rate = speed; return done()
    }

    override fun handleSetShuffleModeEnabled(on: Boolean): ListenableFuture<*> {
        if (on == shuffle) return done()
        shuffle = on
        val cur = queue.getOrNull(index)
        if (on) {
            unshuffled = queue.toMutableList()
            val rest = queue.filter { it !== cur }.shuffled()
            queue = (listOfNotNull(cur) + rest).toMutableList(); index = 0
        } else {
            val orig = unshuffled ?: queue
            // Keep anything added while shuffled, after the original order.
            queue = (orig.filter { it in queue } + queue.filter { it !in orig }).toMutableList()
            index = cur?.let { queue.indexOf(it) }?.coerceAtLeast(0) ?: 0
            unshuffled = null
        }
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (queue.isEmpty()) return done()
        val pos = if (positionMs == C.TIME_UNSET) 0 else positionMs
        val target = mediaItemIndex.coerceIn(queue.indices)
        if (target == index && loadedUid == queue[index].uid && state != STATE_ENDED) {
            if (started) mp.time = pos else pendingSeekMs = pos
        } else load(target, pos)
        return done()
    }

    override fun handleSetMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        queueEdits++
        queue = entries(items).toMutableList(); unshuffled = null; shuffle = false
        index = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
        handleStop()
        pendingSeekMs = if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs
        return done()
    }

    override fun handleAddMediaItems(at: Int, items: List<MediaItem>): ListenableFuture<*> {
        queueEdits++
        val add = entries(items)
        val i = at.coerceIn(0, queue.size)
        queue.addAll(i, add)
        unshuffled?.addAll(add)
        if (i <= index && queue.size > add.size) index += add.size
        return done()
    }

    override fun handleRemoveMediaItems(from: Int, to: Int): ListenableFuture<*> {
        queueEdits++
        val removingCurrent = index in from until to
        val removed = queue.subList(from, to).toList()
        queue.subList(from, to).clear()
        unshuffled?.removeAll(removed)
        when {
            queue.isEmpty() -> { handleStop(); index = 0 }
            removingCurrent -> { index = from.coerceAtMost(queue.size - 1); if (playWhenReady) load(index, 0) else handleStop() }
            index >= to -> index -= (to - from)
        }
        return done()
    }

    override fun handleMoveMediaItems(from: Int, to: Int, newIndex: Int): ListenableFuture<*> {
        queueEdits++
        val cur = queue.getOrNull(index)
        val moved = queue.subList(from, to).toList()
        queue.subList(from, to).clear()
        queue.addAll(newIndex.coerceIn(0, queue.size), moved)
        index = cur?.let { queue.indexOf(it) } ?: 0
        return done()
    }

    // ---------- Loading ----------

    /**
     * Smoother track changes: while a track plays, the next one is got ready. A stream's address
     * is looked up ahead (that's most of the wait between online tracks); a file is opened ahead.
     */
    private class Ready(val uid: Long, val url: String?, val fd: ParcelFileDescriptor?, val at: Long)
    private var ready: Ready? = null
    private var prefetchJob: Job? = null

    private fun nextIndex(): Int = when {
        repeat == REPEAT_MODE_ONE -> index
        index + 1 < queue.size -> index + 1
        repeat == REPEAT_MODE_ALL && queue.isNotEmpty() -> 0
        else -> -1
    }

    private fun prefetchNext() {
        val n = nextIndex(); if (n < 0) return
        val e = queue[n]
        if (e.track.isOnline && app.playa.online.NetGate.offline) return
        if (ready?.uid == e.uid || prefetchJob?.isActive == true) return
        prefetchJob = main.launch {
            runCatching {
                val r = if (e.track.isOnline) Ready(e.uid, withContext(Dispatchers.IO) { streamUrl(Online.resolveAudio(e.track.uri).url) }, null, System.currentTimeMillis())
                    else Ready(e.uid, null, withContext(Dispatchers.IO) { openLocal(e.track.uri) }, System.currentTimeMillis())
                ready?.fd?.takeIf { it !== pfd }?.close()
                ready = r
            }
        }
    }

    /** Takes what was got ready for [e], if it's still fresh (stream addresses expire after a few hours). */
    private fun takeReady(e: Entry): Ready? {
        val r = ready ?: return null
        if (r.uid != e.uid) return null
        ready = null
        if (System.currentTimeMillis() - r.at > 60 * 60_000L) { r.fd?.close(); return null }
        return r
    }

    private fun load(i: Int, startMs: Long) {
        loadJob?.cancel()
        index = i; error = null; started = false; loadedUid = -1; lengthMs = 0
        pendingSeekMs = startMs; state = STATE_BUFFERING
        mp.stop()
        val entry = queue[i]
        loadJob = main.launch {
            try {
                val early = takeReady(entry)
                val media = if (entry.track.isOnline) {
                    // libVLC does its own downloading, outside NetGate: check here.
                    app.playa.online.NetGate.check()
                    val url = early?.url ?: withContext(Dispatchers.IO) { streamUrl(Online.resolveAudio(entry.track.uri).url) }
                    Media(vlc, Uri.parse(url)).apply { addOption(":http-user-agent=${app.playa.online.NetGate.USER_AGENT}") }
                } else {
                    val fd = early?.fd ?: withContext(Dispatchers.IO) { openLocal(entry.track.uri) }
                    pfd?.close(); pfd = fd
                    // Files start faster with a small read-ahead (libVLC's default is a full second).
                    Media(vlc, fd.fileDescriptor).apply { addOption(":file-caching=150") }
                }
                media.addOption(":no-video")
                mp.media = media
                media.release()
                loadedUid = entry.uid
                if (playWhenReady) { mp.play(); started = true } else state = STATE_READY
                invalidateState()
            } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(if (entry.track.isOnline) IllegalStateException(Online.explain(e), e) else e) }
        }
        invalidateState()
    }

    /**
     * Offline only was just turned on. libVLC fetches streams itself, so a stream that's playing
     * (or was looked up ahead) would carry on downloading: stop it. Files keep playing.
     */
    fun offlineNow() {
        prefetchJob?.cancel()
        ready?.takeIf { it.url != null }?.let { ready = null }
        if (currentTrack?.isOnline != true) return
        playWhenReady = false
        handleStop()
        fail(app.playa.online.OfflineException())
    }

    private fun fail(e: Throwable) {
        state = STATE_IDLE; started = false
        error = PlaybackException(e.message ?: "Playback failed", e, PlaybackException.ERROR_CODE_UNSPECIFIED)
        invalidateState()
    }

    private fun onEnded() {
        started = false; loadedUid = -1
        val next = nextIndex()
        if (pauseAtEnd) {
            pauseAtEnd = false; playWhenReady = false
            if (next >= 0) load(next, 0) else { state = STATE_ENDED; invalidateState() }
            onPausedAtEnd?.invoke()
            return
        }
        if (next >= 0) load(next, 0) else { state = STATE_ENDED; playWhenReady = false; invalidateState() }
    }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()
}
