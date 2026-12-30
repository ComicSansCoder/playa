package app.playa.playback

import kotlinx.coroutines.async
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.playa.data.MusicDao
import app.playa.data.Play
import app.playa.data.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the queue on disk and records listens for History & Stats.
 * A listen counts after 30 seconds heard, or half the track if it's shorter than a minute; how long it
 * was heard, and whether to its end, is filled in as it goes on (see [Listening]).
 */
@UnstableApi
class Memory(private val p: VlcPlayer, private val store: QueueStore, private val dao: MusicDao, private val scope: CoroutineScope, private val resume: Resume? = null) : Player.Listener {
    private var current: Track? = null
    private var lastPos = 0L
    private var listening: Listening? = null
    /** The listen's row, once it counts. */
    private var row: kotlinx.coroutines.Deferred<Long>? = null
    private var failed = false
    private var wasAt = 0
    /** Told how each song was left (main thread). Not for one that failed, was gone back from, or whose queue was replaced. */
    var onLeft: ((Track, Verdict) -> Unit)? = null
    /** What leaving the song that's playing now would say. */
    fun verdictNow(): Verdict? { heardMore(); return listening?.verdict() }

    fun start() {
        store.load()?.let { s ->
            // Tracks saved under Android's old media addresses can't be opened with folder access.
            val ok = s.tracks.filterNot { it.uri.startsWith("content://media/") }
            if (ok.size == s.tracks.size) p.restore(s.tracks, s.index, s.positionMs, s.repeat, s.shuffle)
            else if (ok.isNotEmpty()) p.restore(ok, 0, 0, s.repeat, s.shuffle)
            p.origin.value = s.origin; p.extended.value = s.extended
        }
        current = p.currentTrack; wasAt = p.currentMediaItemIndex; begin()
        p.addListener(this)
        // While playing, note the position every few seconds so a closed app resumes close to where it was.
        scope.launch {
            var n = 0
            while (true) {
                delay(1000)
                if (!p.playWhenReady) continue
                heardMore(); lastPos = p.currentPosition
                if (++n % 4 == 0) { record(); save(); noteSpot() }
            }
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val now = p.currentTrack
        if (now?.key != current?.key || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
            leave(now)
            // Leaving a long track: where it was left (or, played to the end, that it starts over).
            current?.let { t -> val len = lengthOf(t); if (lastPos >= len - 60_000 && len > 0) resume?.forget(t.key) else resume?.note(t.key, lastPos, len) }
            current = now; lastPos = 0; begin()
        } else { heardMore(); lastPos = p.currentPosition }
        if (events.contains(Player.EVENT_PLAYER_ERROR) && p.playerError != null) failed = true
        wasAt = p.currentMediaItemIndex
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) save()
    }

    private fun lengthOf(t: Track) = if (p.currentTrack?.key == t.key && p.duration > 0) p.duration else t.durationMs

    // The player may only be asked on the main thread; only the writing is done elsewhere.
    private fun noteSpot() { val t = current ?: return; val pos = lastPos; val len = lengthOf(t); scope.launch(Dispatchers.IO) { resume?.note(t.key, pos, len) } }

    private fun begin() {
        val t = current
        listening = if (t == null) null else Listening(t.durationMs, p.currentPosition, android.os.SystemClock.elapsedRealtime())
        row = null; failed = false
    }

    private fun heardMore() {
        val t = current ?: return
        // Already on to the next song: its place isn't this one's.
        if (p.currentTrack?.key == t.key) listening?.tick(android.os.SystemClock.elapsedRealtime(), p.currentPosition, p.duration.takeIf { it > 0 } ?: 0)
    }

    /** The song was left for [next]: its listen is finished, and what that says is passed on. */
    private fun leave(next: Track?) {
        val t = current ?: return
        val v = listening?.verdict() ?: return
        record(v)
        // Still in its place, with the player further on: heard out or skipped. Otherwise it was gone back from, or the queue is another one.
        val passed = p.currentMediaItemIndex > wasAt && p.queueTracks.getOrNull(wasAt)?.key == t.key
        if (app.playa.BuildConfig.DEBUG) android.util.Log.i("PlayaAutoplay", "left ${t.title}: $v, heard ${listening?.heard} ms, at $wasAt then ${p.currentMediaItemIndex}, failed $failed")
        if (!failed && passed && next != null) onLeft?.invoke(t, v)
    }

    /** Writes the listen once it counts, then how much of it was heard; [end]: how it was left. */
    private fun record(end: Verdict? = null) {
        val t = current ?: return
        val l = listening ?: return
        if (!l.counts || t.key.startsWith(app.playa.Requests.OPENED)) return
        val ms = l.heard
        val done = when (end) { null -> 0; Verdict.DONE -> 1; else -> 2 }
        val r = row ?: scope.async(Dispatchers.IO) { dao.upsertTracks(listOf(t)); dao.insertPlay(Play(trackKey = t.key, at = System.currentTimeMillis(), ms = ms)) }.also { row = it }
        scope.launch(Dispatchers.IO) { runCatching { dao.heardMore(r.await(), ms, done) } }
    }

    private fun save() {
        // Files opened from another app can't be read again later, so the saved queue goes without them.
        val all = p.queueTracks; val at = p.currentMediaItemIndex.coerceAtLeast(0)
        fun kept(t: Track) = !t.key.startsWith(app.playa.Requests.OPENED)
        val s = QueueStore.Saved(all.filter(::kept), all.take(at).count(::kept), if (all.getOrNull(at)?.let(::kept) != false) p.currentPosition else 0, p.repeatMode, p.shuffleModeEnabled, p.origin.value, p.extended.value)
        val order = store.order()
        scope.launch(Dispatchers.IO) { runCatching { store.save(s, order) }.onFailure { android.util.Log.w("Playa", "queue not saved", it) } }
    }
}
