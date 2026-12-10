package app.playa.playback

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Where long tracks (mixes, radio shows, DJ sets) were left, so starting one again carries on
 * from there. Only tracks at least [minMs] long; a track heard to its last minute starts over next
 * time. Kept on the phone for the 300 most recent.
 */
class Resume(ctx: Context, private val enabled: () -> Boolean, private val minMs: () -> Long) {
    private val file = File(ctx.filesDir, "resume.json")
    private val spots: LinkedHashMap<String, Long> = load()

    private fun long(lengthMs: Long) = enabled() && lengthMs >= minMs()

    /** Where to start [key] (0: from the top). */
    @Synchronized fun at(key: String, lengthMs: Long): Long = if (long(lengthMs)) spots[key] ?: 0 else 0

    /** Notes that [key] was at [posMs] of [lengthMs]. */
    @Synchronized fun note(key: String, posMs: Long, lengthMs: Long) {
        if (!long(lengthMs)) return
        val before = spots[key]
        if (posMs < 60_000 || posMs > lengthMs - 60_000) spots.remove(key) else { spots.remove(key); spots[key] = posMs }
        while (spots.size > 300) spots.remove(spots.keys.first())
        if (spots[key] != before) save()
    }

    @Synchronized fun forget(key: String) { if (spots.remove(key) != null) save() }

    private fun load(): LinkedHashMap<String, Long> = runCatching {
        val o = JSONObject(file.readText()); LinkedHashMap(o.keys().asSequence().associateWith { o.getLong(it) })
    }.getOrElse { LinkedHashMap() }

    private fun save() = runCatching {
        val o = JSONObject(); spots.forEach { (k, v) -> o.put(k, v) }
        val tmp = File(file.path + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(file)
    }
}
