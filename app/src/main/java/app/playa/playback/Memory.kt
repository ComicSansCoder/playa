package app.playa.playback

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
 * A listen counts after 30 seconds, or half the track if it's shorter than a minute.
 */
@UnstableApi
class Memory(private val p: VlcPlayer, private val store: QueueStore, private val dao: MusicDao, private val scope: CoroutineScope, private val resume: Resume? = null) : Player.Listener {
    private var current: Track? = null
    private var lastPos = 0L
    private var recorded = false

    fun start() {
        store.load()?.let { s ->
            // Tracks saved under Android's old media addresses can't be opened with folder access.
            val ok = s.tracks.filterNot { it.uri.startsWith("content://media/") }
            if (ok.size == s.tracks.size) p.restore(s.tracks, s.index, s.positionMs, s.repeat, s.shuffle)
            else if (ok.isNotEmpty()) p.restore(ok, 0, 0, s.repeat, s.shuffle)
        }
        current = p.currentTrack
        p.addListener(this)
        // While playing, note the position every few seconds so a closed app resumes close to where it was.
        scope.launch {
            while (true) {
                delay(4000)
                if (p.playWhenReady) { lastPos = p.currentPosition; maybeRecord(); save(); noteSpot() }
            }
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val now = p.currentTrack
        if (now?.key != current?.key || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
            maybeRecord()
            // Leaving a long track: where it was left (or, played to the end, that it starts over).
            current?.let { t -> val len = lengthOf(t); if (lastPos >= len - 60_000 && len > 0) resume?.forget(t.key) else resume?.note(t.key, lastPos, len) }
            current = now; lastPos = 0; recorded = false
        } else lastPos = p.currentPosition
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) save()
    }

    private fun lengthOf(t: Track) = if (p.currentTrack?.key == t.key && p.duration > 0) p.duration else t.durationMs

    // The player may only be asked on the main thread; only the writing is done elsewhere.
    private fun noteSpot() { val t = current ?: return; val pos = lastPos; val len = lengthOf(t); scope.launch(Dispatchers.IO) { resume?.note(t.key, pos, len) } }

    private fun maybeRecord() {
        val t = current ?: return
        if (recorded || t.key.startsWith(app.playa.Requests.OPENED)) return
        val need = if (t.durationMs in 1 until 60_000) t.durationMs / 2 else 30_000
        if (lastPos < need) return
        recorded = true
        val ms = lastPos
        scope.launch(Dispatchers.IO) { dao.upsertTracks(listOf(t)); dao.insertPlay(Play(trackKey = t.key, at = System.currentTimeMillis(), ms = ms)) }
    }

    private fun save() {
        // Files opened from another app can't be read again later, so the saved queue goes without them.
        val all = p.queueTracks; val at = p.currentMediaItemIndex.coerceAtLeast(0)
        fun kept(t: Track) = !t.key.startsWith(app.playa.Requests.OPENED)
        val s = QueueStore.Saved(all.filter(::kept), all.take(at).count(::kept), if (all.getOrNull(at)?.let(::kept) != false) p.currentPosition else 0, p.repeatMode, p.shuffleModeEnabled)
        val order = store.order()
        scope.launch(Dispatchers.IO) { runCatching { store.save(s, order) }.onFailure { android.util.Log.w("Playa", "queue not saved", it) } }
    }
}
