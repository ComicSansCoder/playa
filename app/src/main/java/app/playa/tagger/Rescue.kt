package app.playa.tagger

import java.io.File

/**
 * Android only lets a song be replaced by emptying it and writing it again. If Playa dies or the
 * phone fills up part-way, what's left in the folder is half a song. So the finished copy waits in
 * [dir] (Playa's own storage) until the write is done, with the address it belongs to beside it,
 * and [recover] finishes the job at the next launch.
 */
class Rescue(private val dir: File) {
    private val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Moves [tmp] into safe keeping, runs [write] with it, and lets it go only if that worked. */
    fun keeping(address: String, tmp: File, write: (File) -> Unit) {
        dir.mkdirs()
        val id = java.util.UUID.randomUUID().toString()
        val copy = File(dir, id); val note = File(dir, "$id.to")
        busy += id
        try {
            // The song first, then the note: a note always has a whole song beside it.
            if (!tmp.renameTo(copy)) tmp.copyTo(copy)
            note.writeText(address)
            write(copy)
            note.delete(); copy.delete()
        } finally { busy -= id }
    }

    /** Runs [write] for each copy left behind; it says whether it wrote. A copy whose write fails again stays. */
    fun recover(write: (String, File) -> Boolean): Int {
        val files = dir.listFiles().orEmpty()
        var n = 0
        for (note in files.filter { it.name.endsWith(".to") && it.name.removeSuffix(".to") !in busy }) {
            val copy = File(dir, note.name.removeSuffix(".to"))
            val address = runCatching { note.readText() }.getOrNull()
            if (address.isNullOrBlank() || !copy.exists()) { note.delete(); continue }
            val ok = runCatching { write(address, copy) }.onFailure { android.util.Log.w("Playa", "rescue failed, kept for later", it) }
            // Tried at each launch for a month; by then the song itself is gone.
            if (ok.isFailure && System.currentTimeMillis() - note.lastModified() < 30 * 86_400_000L) continue
            if (ok.getOrDefault(false)) n++
            note.delete(); copy.delete()
        }
        // Copies with no note: Playa stopped before touching the song.
        files.filter { !it.name.endsWith(".to") && it.name !in busy && !File(dir, it.name + ".to").exists() }.forEach { it.delete() }
        return n
    }
}
