package app.playa.playback

import androidx.media3.common.util.UnstableApi
import android.content.Context
import app.playa.data.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** The queue, current track and position, kept in a file so they survive the app closing. */
@UnstableApi
class QueueStore(ctx: Context) {
    private val file = File(ctx.filesDir, "queue.json")

    data class Saved(val tracks: List<Track>, val index: Int, val positionMs: Long, val repeat: Int, val shuffle: Boolean,
        val origin: VlcPlayer.Origin? = null, val extended: Boolean = false)

    private val orders = java.util.concurrent.atomic.AtomicLong()
    private var written = 0L
    /** Taken when the queue is looked at, so a save that was overtaken by a newer one is dropped. */
    fun order(): Long = orders.incrementAndGet()

    @Synchronized fun save(s: Saved, order: Long = order()) {
        if (order < written) return
        val arr = JSONArray()
        s.tracks.forEach { t ->
            arr.put(JSONObject().put("k", t.key).put("u", t.uri).put("t", t.title).put("a", t.artist).put("al", t.album ?: "")
                .put("d", t.durationMs).put("art", t.artUri ?: "").put("f", t.folder ?: "").put("aid", t.albumId).put("y", t.year))
        }
        val o = JSONObject().put("tracks", arr).put("index", s.index).put("pos", s.positionMs).put("repeat", s.repeat).put("shuffle", s.shuffle)
            .put("from", s.origin?.key).put("fromName", s.origin?.name).put("extended", s.extended)
        val tmp = File(file.path + ".tmp")
        tmp.writeText(o.toString()); if (tmp.renameTo(file)) written = order
    }

    fun load(): Saved? = runCatching {
        val o = JSONObject(file.readText())
        val arr = o.getJSONArray("tracks")
        val tracks = (0 until arr.length()).map { i ->
            val j = arr.getJSONObject(i)
            Track(j.getString("k"), j.getString("u"), j.getString("t"), j.getString("a"), j.optString("al").ifBlank { null },
                j.optLong("d"), j.optString("art").ifBlank { null }, j.optString("f").ifBlank { null }, j.optLong("aid"), j.optInt("y"))
        }
        if (tracks.isEmpty()) null else Saved(tracks, o.optInt("index"), o.optLong("pos"), o.optInt("repeat"), o.optBoolean("shuffle"),
            o.optString("from").ifEmpty { null }?.let { VlcPlayer.Origin(it, o.optString("fromName")) }, o.optBoolean("extended"))
    }.getOrNull()
}
