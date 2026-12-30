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
    private inner class Entry(val uid: Long, val track: Track) {
        /** Built once: the session asks for the whole queue on every change of state. */
        val item: MediaItem by lazy { track.toItem() }
        private var data: MediaItemData? = null
        private var dataMs = -1L
        /** The same, as the session's playlist holds it; made again only when the length changes. */
        fun data(ms: Long): MediaItemData = data?.takeIf { dataMs == ms } ?: MediaItemData.Builder(uid).setMediaItem(item)
            .setDurationUs(if (ms > 0) ms * 1000 else C.TIME_UNSET).setIsSeekable(true).build().also { data = it; dataMs = ms }
    }

    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        CoroutineExceptionHandler { _, e -> android.util.Log.e("Playa", "player job failed", e) })
    // Audio only, and nothing libVLC would fetch or open on its own: no subtitle files looked
    // for next to the media, no artwork or metadata fetched from the network, no cookies passed on.
    private val debug = (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    // Debug builds log libVLC in detail while a file named vlc-verbose is in the app's files.
    private fun options() = arrayListOf(*(if (debug && java.io.File(ctx.filesDir, "vlc-verbose").exists()) arrayOf("-vv") else emptyArray()), "--no-video", "--audio-time-stretch", "--http-reconnect",
        "--no-sub-autodetect-file", "--no-metadata-network-access", "--no-http-forward-cookies", "--no-stats",
        "--audio-replay-gain-mode=" + when (replayGain) { "Track" -> "track"; "Album" -> "album"; else -> "none" })
    private var vlc = LibVLC(ctx, options())
    private var mp = VlcMediaPlayer(vlc)
    /**
     * libVLC's stop waits for the stream it's reading to close, which for a stalled network
     * stream can take many seconds. Never on the main thread: a player that's done with is
     * handed to this thread to stop and free, and a fresh one takes its place.
     */
    private val reaper = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vlc-reaper") }
    private var vol = 100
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

    init { listen(mp) }

    private fun listen(player: VlcMediaPlayer) {
        player.setEventListener { e ->
            // Events still queued from a player that's been replaced are ignored.
            if (player !== mp) return@setEventListener
            when (e.type) {
                VlcMediaPlayer.Event.Playing -> {
                    if (debug) android.util.Log.d("Playa", "playing after ${System.currentTimeMillis() - loadAt}ms")
                    state = STATE_READY; error = null; failedInRow = 0
                    prefetchNext()
                    if (pendingSeekMs > 0) { mp.time = pendingSeekMs; pendingSeekMs = 0 }
                    if (speed != 1f) mp.rate = speed
                    if (!playWhenReady) mp.pause()
                }
                VlcMediaPlayer.Event.Buffering -> {
                    // After an error the player stays failed until something new is loaded.
                    if (error != null) return@setEventListener
                    val s = if (e.buffering < 100f && started) STATE_BUFFERING else STATE_READY
                    // libVLC reports buffering many times a second; only a change is news.
                    if (s == state) return@setEventListener
                    state = s
                }
                VlcMediaPlayer.Event.LengthChanged -> lengthMs = mp.length
                VlcMediaPlayer.Event.TimeChanged -> {
                    heardMs = e.timeChanged
                    // Playing well again: an earlier hiccup is forgotten.
                    if (tries > 0 && heardMs > triedAt + 20_000) tries = 0
                    return@setEventListener
                }
                VlcMediaPlayer.Event.EndReached -> { Handler(Looper.getMainLooper()).post { if (player === mp) { if (!(cutShort() && again("the stream stopped at ${heardMs / 1000}s"))) onEnded() } }; return@setEventListener }
                VlcMediaPlayer.Event.EncounteredError -> { Handler(Looper.getMainLooper()).post { if (player === mp && !again("libVLC error")) fail(IllegalStateException("This song couldn't be played: the file may be damaged, or the stream has ended.")) }; return@setEventListener }
                else -> return@setEventListener
            }
            invalidateState()
        }
    }

    /** Swaps in a fresh libVLC player; the old one is stopped and freed off the main thread, with the file it had open. */
    private fun retire(alsoVlc: LibVLC? = null) {
        val old = mp; val oldFd = pfd
        old.setEventListener(null)
        pfd = null
        if (alsoVlc == null) {
            mp = VlcMediaPlayer(vlc); listen(mp); applyEqualizer(); mp.volume = heard()
        }
        reaper.execute {
            runCatching { old.stop() }; runCatching { old.release() }
            runCatching { oldFd?.close() }
            alsoVlc?.let { runCatching { it.release() } }
        }
        // A file got ready for the next track was open alongside; it stays open for that track.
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
        retire(alsoVlc = vlc)
        vlc = LibVLC(ctx, options()); mp = VlcMediaPlayer(vlc)
        listen(mp); applyEqualizer(); mp.volume = heard(); started = false; loadedUid = -1
        if (wasLoaded) load(index, pos) else invalidateState()
    }

    /** dB for each of libVLC's bands, or null with the equaliser off. */
    private var eqBands: FloatArray? = null

    /** The equaliser's bands (Hz), as libVLC has them (ten). */
    val equalizerBands: List<Float> by lazy { (0 until VlcMediaPlayer.Equalizer.getBandCount()).map { VlcMediaPlayer.Equalizer.getBandFrequency(it) } }

    /** Sets each band (dB, −12 to +12), or turns the equaliser off with null. */
    fun setEqualizer(bands: FloatArray?) { eqBands = bands; applyEqualizer() }

    /** One of libVLC's old presets as band values (to carry over the old preset choice), or null. */
    fun presetBands(name: String): FloatArray? {
        val i = (0 until VlcMediaPlayer.Equalizer.getPresetCount()).firstOrNull { VlcMediaPlayer.Equalizer.getPresetName(it) == name } ?: return null
        val eq = VlcMediaPlayer.Equalizer.createFromPreset(i)
        return FloatArray(VlcMediaPlayer.Equalizer.getBandCount()) { eq.getAmp(it) }
    }

    private fun applyEqualizer() {
        val b = eqBands
        if (b == null) { mp.setEqualizer(null); return }
        val eq = VlcMediaPlayer.Equalizer.create()
        // Boosting would clip: the whole is lowered by the biggest boost.
        eq.setPreAmp(-(b.maxOrNull() ?: 0f).coerceAtLeast(0f))
        b.forEachIndexed { i, dB -> if (i < VlcMediaPlayer.Equalizer.getBandCount()) eq.setAmp(i, dB.coerceIn(-20f, 20f)) }
        mp.setEqualizer(eq)
    }

    /** libVLC's volume, 0–100 (used by the sleep timer to fade out). */
    var volume: Int
        get() = vol
        set(v) { vol = v.coerceIn(0, 100); mp.volume = heard() }

    /** Quieter for a moment while another app speaks (a navigation prompt). */
    private var ducked = false
    fun duck(on: Boolean) { ducked = on; mp.volume = heard() }
    private fun heard() = if (hushed) 0 else if (ducked) vol * 3 / 10 else vol
    /** Silent while the song is moved by hand (the scratch is heard instead). */
    private var hushed = false
    fun hush(on: Boolean) { if (hushed != on) { hushed = on; mp.volume = heard() } }

    /** Pause when the playing track ends (the sleep timer's "end of track"); [onPausedAtEnd] is told. */
    var pauseAtEnd = false
    var onPausedAtEnd: (() -> Unit)? = null

    // ---------- Track <-> MediaItem ----------

    fun Track.toItem(): MediaItem = MediaItem.Builder()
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

    /** A stream was renamed: its places in the queue take the new name (main thread). */
    fun retitle(key: String, title: String, artist: String) {
        fun fix(l: MutableList<Entry>) = l.replaceAll { e -> if (e.track.key == key) Entry(e.uid, e.track.copy(title = title, artist = artist)) else e }
        if (queue.none { it.track.key == key }) return
        fix(queue); unshuffled?.let(::fix)
        invalidateState()
    }
    /** A file was renamed or moved: its places in the queue take the new address (main thread). What's playing carries on. */
    fun readdress(old: String, new: String) {
        fun at(e: Entry) = e.track.uri == old
        if (queue.none(::at)) return
        fun fix(l: MutableList<Entry>) = l.replaceAll { e -> if (at(e)) Entry(e.uid, e.track.copy(key = "local:$new", uri = new, artUri = new)) else e }
        fix(queue); unshuffled?.let(::fix)
        invalidateState()
    }
    /** A file became a stream: its places in the queue play the stream from now on (main thread). */
    fun replace(oldKey: String, new: Track) {
        if (queue.none { it.track.key == oldKey }) return
        fun fix(l: MutableList<Entry>) = l.replaceAll { e -> if (e.track.key == oldKey) Entry(e.uid, new) else e }
        fix(queue); unshuffled?.let(::fix)
        invalidateState()
    }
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
        if (!allowLocal(u)) error("This file is in a folder Playa can't open. Add the folder in Settings.")
        return ctx.contentResolver.openFileDescriptor(u, "r") ?: error("This file isn't there any more: moved or deleted.")
    }

    /** The stream address a site gave us, if it's plain http(s); libVLC could otherwise open smb://, file:// and more. */
    private fun streamUrl(url: String): String {
        val u = Uri.parse(url)
        require(u.scheme == "https" || u.scheme == "http") { "The site gave an address Playa won't open" }
        require(!u.host.isNullOrBlank()) { "The site gave an address Playa won't open" }
        return url
    }

    /**
     * What libVLC is given for a stream: a plain file over http(s) goes through [StreamRelay]
     * (libVLC's own requests wait half a minute for YouTube); a playlist (HLS) as it is.
     */
    private fun playable(t: Track): String {
        val pick = Online.resolveAudio(t)
        val url = streamUrl(pick.url)
        // The site can stop honouring an address early (YouTube ties it to the network it was asked
        // from, so changing from Wi-Fi to mobile is enough): the relay then asks for a new one.
        return if (pick.progressive) StreamRelay.address(url, cache?.tee(t)) { Online.resolveAudio(t).takeIf { it.progressive }?.let { streamUrl(it.url) } } else url
    }

    /** Streams kept on the phone: they play like files, connection or not (set by the app). */
    var cache: StreamCache? = null

    /** Finds the file on the phone for a stream you already own (set by the app). */
    var localFor: ((Track) -> Track?)? = null
    private fun own(t: List<Track>, exact: Boolean = false) = if (exact) t else t.map { if (it.isOnline) localFor?.invoke(it) ?: it else it }

    /** Replaces everything after the current track with [tracks] (a mix). */
    fun replaceUpcoming(tracks: List<Track>) {
        if (mediaItemCount == 0) return playTracks(tracks)
        val after = currentMediaItemIndex + 1
        if (after < mediaItemCount) removeMediaItems(after, mediaItemCount)
        addMediaItems(own(tracks).map { it.toItem() })
    }

    /** [exact]: play these streams as they are, even where a file on the phone looks like the same song (an online search). */
    /** Where a queue is from: [key] leads there ("pl:12", "al:77", "search"…), [name] says it. */
    data class Origin(val key: String, val name: String)
    val origin = kotlinx.coroutines.flow.MutableStateFlow<Origin?>(null)
    /** Autoplay has added to this queue. */
    val extended = kotlinx.coroutines.flow.MutableStateFlow(false)
    fun playTracks(tracks0: List<Track>, start: Int = 0, shuffled: Boolean = false, exact: Boolean = false, from: Origin? = null) {
        if (tracks0.isEmpty()) return
        val tracks = own(tracks0, exact)
        shuffleModeEnabled = false
        setMediaItems(tracks.map { it.toItem() }, start.coerceIn(tracks.indices), 0)
        origin.value = from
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

    fun playNext(tracks: List<Track>, exact: Boolean = false) {
        if (mediaItemCount == 0) return playTracks(tracks, exact = exact)
        addMediaItems(currentMediaItemIndex + 1, own(tracks, exact).map { it.toItem() })
    }

    fun enqueue(tracks: List<Track>, exact: Boolean = false) {
        if (mediaItemCount == 0) return playTracks(tracks, exact = exact)
        addMediaItems(own(tracks, exact).map { it.toItem() })
    }

    /** Puts back [tracks] at [at] (undoing a removal from the queue). */
    fun insert(at: Int, tracks: List<Track>) { if (tracks.isNotEmpty()) addMediaItems(at.coerceIn(0, mediaItemCount), tracks.map { it.toItem() }) }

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
            e.data(if (i == index && lengthMs > 0) lengthMs else e.track.durationMs)
        }
        val st = if (queue.isEmpty()) STATE_IDLE else state
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(if (queue.isEmpty()) C.INDEX_UNSET else index)
            .setPlayWhenReady(playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(st)
            .setRepeatMode(repeat)
            .setShuffleModeEnabled(shuffle)
            // Media3 allows an error only while idle.
            .setPlayerError(if (st == STATE_IDLE) error else null)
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
        loadJob?.cancel(); retire(); started = false; loadedUid = -1; state = STATE_IDLE
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        loadJob?.cancel(); prefetchJob?.cancel(); main.cancel()
        val r = ready; ready = null
        retire(alsoVlc = vlc)
        reaper.execute { runCatching { r?.fd?.close() } }
        started = false; loadedUid = -1; state = STATE_IDLE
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
            val now = queue.toHashSet(); val before = orig.toHashSet()
            queue = (orig.filter { it in now } + queue.filter { it !in before }).toMutableList()
            index = cur?.let { queue.indexOf(it) }?.coerceAtLeast(0) ?: 0
            unshuffled = null
        }
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (queue.isEmpty()) return done()
        // Media3 asks to seek "nowhere" when there's nothing to go to, e.g. Next on the last track
        // without repeat. That ends the queue; it must not wrap round to the first track.
        if (mediaItemIndex == C.INDEX_UNSET) {
            if (seekCommand == COMMAND_SEEK_TO_NEXT || seekCommand == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
                if (more?.invoke() == true) return done()
                handleStop(); playWhenReady = false; pendingSeekMs = 0; state = STATE_ENDED
            }
            return done()
        }
        val pos = if (positionMs == C.TIME_UNSET) 0 else positionMs
        val target = mediaItemIndex.coerceIn(queue.indices)
        if (target == index && loadedUid == queue[index].uid && state != STATE_ENDED) {
            if (started) mp.time = pos else pendingSeekMs = pos
        } else load(target, pos)
        return done()
    }

    override fun handleSetMediaItems(items: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        queue = entries(items).toMutableList(); unshuffled = null; shuffle = false
        origin.value = null; extended.value = false
        index = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
        handleStop()
        pendingSeekMs = if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs
        return done()
    }

    override fun handleAddMediaItems(at: Int, items: List<MediaItem>): ListenableFuture<*> {
        val add = entries(items)
        val i = at.coerceIn(0, queue.size)
        queue.addAll(i, add)
        unshuffled?.addAll(add)
        if (i <= index && queue.size > add.size) index += add.size
        return done()
    }

    override fun handleRemoveMediaItems(from: Int, to: Int): ListenableFuture<*> {
        val removingCurrent = index in from until to
        val removed = queue.subList(from, to).toList()
        queue.subList(from, to).clear()
        unshuffled?.removeAll(removed.toHashSet())
        when {
            queue.isEmpty() -> { handleStop(); index = 0 }
            removingCurrent -> { index = from.coerceAtMost(queue.size - 1); if (playWhenReady) load(index, 0) else { handleStop(); state = STATE_READY; pendingSeekMs = 0; lengthMs = 0 } }
            index >= to -> index -= (to - from)
        }
        return done()
    }

    override fun handleMoveMediaItems(from: Int, to: Int, newIndex: Int): ListenableFuture<*> {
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
        if (e.track.isOnline && app.playa.online.NetGate.offline && cache?.has(e.track) != true) return
        if (ready?.uid == e.uid || prefetchJob?.isActive == true) return
        prefetchJob = main.launch {
            runCatching {
                val kept = if (e.track.isOnline) withContext(Dispatchers.IO) { cache?.open(e.track) } else null
                val r = if (kept != null) Ready(e.uid, null, kept, System.currentTimeMillis())
                    else if (e.track.isOnline) Ready(e.uid, withContext(Dispatchers.IO) { playable(e.track) }, null, System.currentTimeMillis())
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

    private var loadAt = 0L
    /** The playing stream plays from the cache. */
    private var fromCache = false

    /** Where a long track was left, to start it there instead of from the top (set by the app). */
    var resumeAt: ((Track) -> Long)? = null

    private fun load(i: Int, startMs0: Long) {
        loadJob?.cancel(); skipJob?.cancel()
        loadAt = System.currentTimeMillis()
        val entry = queue[i]
        val startMs = if (startMs0 == 0L) resumeAt?.invoke(entry.track) ?: 0L else startMs0
        index = i; error = null; started = false; loadedUid = -1; lengthMs = 0; heardMs = startMs
        if (entry.uid != triedUid) tries = 0
        pendingSeekMs = startMs; state = STATE_BUFFERING
        retire()
        loadJob = main.launch {
            try {
                val early = takeReady(entry)
                fromCache = false
                val kept = if (!entry.track.isOnline) null else early?.fd ?: if (early?.url != null) null else withContext(Dispatchers.IO) { cache?.open(entry.track) }
                val media = if (entry.track.isOnline && kept == null) {
                    // libVLC does its own downloading, outside NetGate: check here.
                    app.playa.online.NetGate.check()
                    val url = early?.url ?: withContext(Dispatchers.IO) { playable(entry.track) }
                    reaper.execute { StreamRelay.forgetParts(url) }
                    if (debug) android.util.Log.d("Playa", "stream address ${if (early != null) "ready" else "looked up"} after ${System.currentTimeMillis() - loadAt}ms")
                    Media(vlc, Uri.parse(url)).apply { addOption(":http-user-agent=${app.playa.online.NetGate.USER_AGENT}") }
                } else {
                    // If a quicker tap replaces this load while the file opens, the file is closed again.
                    var opened: ParcelFileDescriptor? = null
                    fromCache = kept != null
                    reaper.execute { StreamRelay.forgetParts(null) }
                    val fd = kept ?: early?.fd ?: try { withContext(Dispatchers.IO) { openLocal(entry.track.uri).also { opened = it } } }
                        catch (c: CancellationException) { opened?.let { f -> reaper.execute { runCatching { f.close() } } }; throw c }
                    // From the top: a file opened ahead shares its place with whoever read it before.
                    runCatching { android.system.Os.lseek(fd.fileDescriptor, 0, android.system.OsConstants.SEEK_SET) }
                    pfd?.let { old -> reaper.execute { runCatching { old.close() } } }; pfd = fd
                    // Files start faster with a small read-ahead (libVLC's default is a full second).
                    Media(vlc, fd.fileDescriptor).apply { addOption(":file-caching=150") }
                }
                media.addOption(":no-video")
                mp.media = media
                media.release()
                loadedUid = entry.uid
                if (playWhenReady) { mp.play(); started = true } else state = STATE_READY
                invalidateState()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (entry.track.isOnline && passing(e) && again("$e")) return@launch
                fail(if (entry.track.isOnline) IllegalStateException(Online.explain(e), e) else e)
            }
        }
        invalidateState()
    }

    /** Where libVLC last said it was, and the second goes given to the entry [triedUid] (from [triedAt]). */
    private var heardMs = 0L
    private var triedUid = -1L
    private var triedAt = 0L
    private var tries = 0

    /**
     * Something went wrong with the playing track. It's nearly always passing (the address ran out,
     * the connection dropped, the file was being written), and the same track plays a moment later:
     * so it's opened afresh, where it was, twice, before anyone is told. False once that's used up.
     */
    private fun again(why: String): Boolean {
        val e = queue.getOrNull(index) ?: return false
        // A cached copy that won't play is thrown away, and the song streams instead.
        if (fromCache) { fromCache = false; cache?.drop(e.track) }
        if (e.track.isOnline && app.playa.online.NetGate.offline) return false
        if (e.uid != triedUid) { triedUid = e.uid; tries = 0 }
        if (tries >= 2) return false
        val at = maxOf(heardMs, pendingSeekMs)
        val wait = if (tries++ == 0) 100L else 1200L
        triedAt = at
        android.util.Log.w("Playa", "trying again (${tries}): $why")
        ready?.takeIf { it.uid == e.uid }?.let { r -> ready = null; reaper.execute { runCatching { r.fd?.close() } } }
        state = STATE_BUFFERING; started = false; loadedUid = -1; pendingSeekMs = at
        skipJob?.cancel()
        skipJob = main.launch { delay(wait); if (queue.getOrNull(index)?.uid == e.uid && loadedUid != e.uid) load(index, at) }
        invalidateState()
        return true
    }

    /** A stream that ended well before its length: the connection went, not the music. */
    private fun cutShort(): Boolean {
        val t = queue.getOrNull(index)?.track ?: return false
        val len = if (lengthMs > 0) lengthMs else t.durationMs
        return t.isOnline && len > 0 && heardMs in 1 until len - 15_000
    }

    /** Whether looking a stream up might work a moment later; not when the site said it's gone, private or paid. */
    private fun passing(e: Throwable) = e !is app.playa.online.OfflineException && e.cause !is app.playa.online.OfflineException &&
        e !is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException && e !is app.playa.online.OtherCopy.None && e !is org.schabi.newpipe.extractor.exceptions.ReCaptchaException

    /**
     * Offline only was just turned on. libVLC fetches streams itself, so a stream that's playing
     * (or was looked up ahead) would carry on downloading: stop it. Files keep playing.
     */
    fun offlineNow() {
        prefetchJob?.cancel()
        ready?.takeIf { it.url != null }?.let { ready = null }
        if (currentTrack?.isOnline != true || fromCache) return
        playWhenReady = false
        // Back online, it carries on from here.
        val pos = positionMs()
        handleStop()
        pendingSeekMs = pos
        fail(app.playa.online.OfflineException())
    }

    private fun fail(e: Throwable) {
        // Nothing is loaded now: Play opens the track afresh, where it was, not the player that failed.
        state = STATE_IDLE; started = false; loadedUid = -1; pendingSeekMs = maxOf(heardMs, pendingSeekMs)
        error = PlaybackException(e.message ?: "Playback failed", e, PlaybackException.ERROR_CODE_UNSPECIFIED)
        invalidateState()
        skipAfterFailure(e)
    }

    /**
     * A track that can't be played (a video taken down, a file gone) doesn't stop the music: after
     * a moment to show why, the next one starts. Not when offline, and not round and round.
     */
    private var failedInRow = 0
    private var skipJob: Job? = null
    private fun skipAfterFailure(e: Throwable) {
        if (!playWhenReady || e is app.playa.online.OfflineException || e.cause is app.playa.online.OfflineException) return
        val n = nextIndex()
        if (n < 0 || n == index || ++failedInRow >= 5) { failedInRow = 0; return }
        val from = queue.getOrNull(index)?.uid
        skipJob = main.launch {
            delay(1500)
            if (error != null && playWhenReady && queue.getOrNull(index)?.uid == from) load(nextIndex().takeIf { it >= 0 } ?: return@launch, 0)
        }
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
        if (next >= 0) load(next, 0)
        // Autoplay is still choosing: on hold, not over.
        else if (more?.invoke() == true) { state = STATE_BUFFERING; invalidateState() }
        else { state = STATE_ENDED; playWhenReady = false; invalidateState() }
    }

    /**
     * Asked when there's nothing after the song that ended or was skipped: true if songs are on their
     * way (set by autoplay, which then goes on to them, or says [nothingMore]).
     */
    var more: (() -> Boolean)? = null
    fun nothingMore() { handleStop(); playWhenReady = false; pendingSeekMs = 0; state = STATE_ENDED; invalidateState() }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()
}
