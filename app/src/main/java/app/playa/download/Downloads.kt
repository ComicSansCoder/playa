package app.playa.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import app.playa.data.Limits
import app.playa.data.Settings
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import app.playa.tagger.TagSet
import app.playa.tagger.TagWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** One in-app download. [state] is "queued", "running", "wifi" (waiting for Wi-Fi), "resting" (the site asked for a break), "done" or "failed". */
data class Download(
    val id: Long, val track: Track, val state: String = "queued", val done: Long = 0, val total: Long = 0,
    val error: String? = null, val file: String? = null, val name: String? = null, val at: Long = System.currentTimeMillis(),
    /** What to write into the file, if more is known than the stream says (its place in an album). */
    val tags: TagSet? = null,
    /** A file of the same album: its cover is this one's, and this one is filed beside it. */
    val beside: String? = null,
) {
    val fraction get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * Saves online tracks as files with NewPipe, for music Soulseek doesn't have (live sets, mixes).
 * One at a time. Files go to "Playa downloads" in the library folder (or the first music
 * folder), named "Artist - Title", with title, artist and cover written in when the format
 * allows (M4A does; Opus/WebM doesn't). Finished and failed downloads are remembered.
 */
class Downloads(private val ctx: Context, private val scope: CoroutineScope, private val settings: Settings,
                private val writer: TagWriter, private val net: app.playa.online.NetworkWatch, private val onSaved: () -> Unit) {
    /** Partly downloaded files, kept until done or stopped so a download picks up where it left off. */
    private val partial = File(ctx.filesDir, "partial").apply { mkdirs() }
    private fun part(id: Long) = File(partial, "dl-$id")
    /** What the partial file is: "suffix|total bytes", so a different stream isn't appended to it. */
    private fun partMeta(id: Long) = File(partial, "dl-$id.meta")
    private val _list = MutableStateFlow(load())
    val list: StateFlow<List<Download>> = _list
    private val ids = AtomicLong(System.currentTimeMillis())
    private val queue = Channel<Long>(Channel.UNLIMITED)
    private val jobs = HashMap<Long, Job>()
    private val logFile = File(ctx.filesDir, "downloads.json")

    init {
        // Forget finished downloads whose file has since been deleted.
        scope.launch(Dispatchers.IO) {
            val gone = _list.value.filter { it.state == "done" && it.file != null && !exists(Uri.parse(it.file)) }.map { it.id }.toSet()
            if (gone.isNotEmpty()) { _list.update { l -> l.filterNot { it.id in gone } }; save() }
        }
        // Downloads that were waiting or under way when Playa closed carry on.
        _list.value.filter { it.state in ACTIVE }.forEach { queue.trySend(it.id) }
        // Partial files no download refers to any more.
        scope.launch(Dispatchers.IO) {
            val ids = _list.value.map { "dl-${it.id}" }.toSet()
            partial.listFiles()?.filter { it.name.substringBefore('.') !in ids }?.forEach { it.delete() }
        }
        scope.launch(Dispatchers.IO) {
            for (id in queue) {
                val d = _list.value.firstOrNull { it.id == id && it.state in ACTIVE } ?: continue
                val job = launch { run(d) }
                synchronized(jobs) { jobs[id] = job }
                job.join()
                synchronized(jobs) { jobs.remove(id) }
            }
        }
    }

    /** Queues [tracks] (streams). Returns how many were queued (ones already queued are skipped). */
    fun add(tracks: List<Track>, beside: String? = null, tags: (Track) -> TagSet? = { null }): Int {
        val busy = _list.value.filter { it.state in ACTIVE }.map { it.track.key }.toSet()
        val fresh = tracks.filter { it.isOnline && it.key !in busy }
        val new = fresh.distinctBy { it.key }.map { Download(ids.incrementAndGet(), it, tags = tags(it), beside = beside) }
        if (new.isEmpty()) return 0
        _list.update { it + new }; save()
        new.forEach { queue.trySend(it.id) }
        return new.size
    }

    fun cancel(id: Long) {
        synchronized(jobs) { jobs[id] }?.cancel()
        _list.update { l -> l.filterNot { it.id == id && it.state != "done" } }
        part(id).delete(); partMeta(id).delete()
        save()
    }

    fun retry(id: Long) {
        val d = _list.value.firstOrNull { it.id == id } ?: return
        update(d.copy(state = "queued", done = 0, total = 0, error = null)); queue.trySend(id)
    }

    /** Forgets finished and failed downloads (the files stay). */
    fun clearFinished() {
        _list.value.filter { it.state == "failed" }.forEach { part(it.id).delete(); partMeta(it.id).delete() }
        _list.update { l -> l.filter { it.state in ACTIVE } }; save()
    }

    private fun update(d: Download) {
        // Only a download still listed: one that was cancelled a moment ago doesn't come back.
        _list.update { l -> l.map { if (it.id == d.id) d else it } }
        if (d.state != "running" || d.done == 0L) save()
    }

    private suspend fun run(d0: Download) {
        var d = d0.copy(state = "running")
        update(d)
        val tmp = part(d.id)
        var finished = false
        var rests = 0
        try {
            val t = d.track
            while (true) try {
            awaitNetwork { d = d.copy(state = "wifi"); update(d) }
            d = d.copy(state = "running"); update(d)
            // Stream addresses expire, so each try looks the track up again; the partial file is
            // only continued if it's the same stream (same format and size).
            val pick = withContext(Dispatchers.IO) { Online.resolveAudio(t, preferTaggable = settings.downloadFormat.value == "M4A", whole = true) }
            // In 1 MB ranges: YouTube slows down one long request to playback speed.
            val chunk = 1L shl 20
            val meta = runCatching { partMeta(d.id).readText().split('|') }.getOrNull()
            var total = meta?.let { m -> m.getOrNull(1)?.toLongOrNull()?.takeIf { m[0] == pick.suffix } } ?: -1L
            if (total < 0) tmp.delete()
            java.io.RandomAccessFile(tmp, "rw").use { out ->
                var pos = out.length()
                out.seek(pos)
                while (total < 0 || pos < total) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    awaitNetwork { d = d.copy(state = "wifi"); update(d) }
                    if (d.state != "running") { d = d.copy(state = "running"); update(d) }
                    val req = Request.Builder().url(pick.url).header("User-Agent", NetGate.USER_AGENT)
                        .header("Range", "bytes=$pos-${pos + chunk - 1}").build()
                    if (trial?.invoke() == true) throw Refused()
                    NetGate.client.newCall(req).execute().use { r ->
                        if (r.code != 200 && r.code != 206) error(when (r.code) { 403, 429 -> throw Refused(); 404, 410 -> "The site doesn't have this song any more."; else -> "The site had a problem of its own (code ${r.code}). Try again later." })
                        if (r.code == 200 && pos > 0) { out.setLength(0); out.seek(0); pos = 0 }   // no ranges: start over
                        val size = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: r.body.contentLength().takeIf { r.code == 200 } ?: -1L
                        if (total < 0 && size > 0) { total = size; partMeta(d.id).writeText("${pick.suffix}|$total") }
                        else if (size > 0 && size != total) error("The site changed the file half way. Retry starts it again.")
                        if (total > Limits.DOWNLOAD) error("This is over ${Limits.DOWNLOAD shr 30} GB, too big for Playa to save.")
                        val n = r.body.byteStream().use { Limits.copy(it, java.nio.channels.Channels.newOutputStream(out.channel), Limits.DOWNLOAD - pos, "This track") }
                        pos += n
                        if (n == 0L) { if (pos == 0L || pos < total) error("The site stopped sending. Retry carries on from here."); total = pos }
                        if (r.code == 200) { if (total > 0 && pos < total) error("The connection dropped. Retry starts it again."); total = pos }   // the whole file came at once
                    }
                    d = d.copy(done = pos, total = total); update(d)
                }
            }
            val artist = t.artist.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim()
            val name = safe("${artist.ifBlank { "Unknown artist" }} - ${t.title}") + "." + pick.suffix
            // YouTube's M4A comes in fragments, which tags can't be written into: repackage it as a
            // plain M4A first (same audio, nothing re-encoded).
            val plain = if (pick.suffix == "m4a") remux(tmp) else null
            val uri = try { saveToFolder(plain ?: tmp, name, pick.mime) } finally { plain?.delete() }
            finished = true
            var saved: Uri = uri
            // Tags and cover, where the format holds them; the name already says who and what.
            runCatching {
                val cover = d.beside?.let { b -> runCatching { writer.cover(Uri.parse(b)) }.getOrNull() } ?: t.artUri?.let { cover(it) }
                val tags = d.tags ?: TagSet(title = t.title, artist = artist, album = t.album ?: "")
                // Beside the rest of its album, if that's where the naming script puts them.
                val filed = d.beside?.let { b -> runCatching { writer.filed(Uri.parse(b), settings.namingScript.value, settings.libraryFolder.value) }.getOrDefault(false) } == true
                writer.write(uri, tags, cover, settings.namingScript.value.takeIf { filed }, settings.libraryFolder.value.takeIf { filed }.orEmpty()).moved?.let { saved = it }
            }.onFailure { android.util.Log.w("Playa", "download tags not written", it) }
            d = d.copy(state = "done", file = saved.toString(), name = name, at = System.currentTimeMillis()); update(d)
            onSaved()
            break
            } catch (e: Exception) {
                // Too many requests: a short rest, then this same song goes on from where it stopped, before any other is begun.
                if (finished || !(e is Refused || e is org.schabi.newpipe.extractor.exceptions.ReCaptchaException) || rests++ >= RESTS) throw e
                android.util.Log.i("Playa", "download: the site refused, resting (${rests})")
                d = d.copy(state = "resting"); update(d)
                kotlinx.coroutines.delay(REST_MS)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // The partial file stays, so Retry continues from where this stopped.
            d = d.copy(state = "failed", error = Online.explain(e)); update(d)
        } finally { if (finished) { tmp.delete(); partMeta(d.id).delete() } }
    }

    /** With Wi-Fi only on, waits (showing it) until the phone is on Wi-Fi. */
    private suspend fun awaitNetwork(waiting: () -> Unit) {
        if (!settings.wifiOnly.value || net.unmetered.value) return
        waiting()
        kotlinx.coroutines.flow.combine(net.unmetered, settings.wifiOnly) { u, w -> u || !w }.first { it }
    }

    /** Copies the audio of [src] into a plain (unfragmented) MP4 file. Null if that fails. */
    private fun remux(src: File): File? {
        val out = File(ctx.cacheDir, src.name + "-plain.m4a")
        val ex = android.media.MediaExtractor()
        var mux: android.media.MediaMuxer? = null
        return try {
            ex.setDataSource(src.path)
            val i = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ex.selectTrack(i)
            val fmt = ex.getTrackFormat(i)
            mux = android.media.MediaMuxer(out.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val ti = mux.addTrack(fmt); mux.start()
            val size = if (fmt.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) fmt.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE) else 1 shl 18
            val buf = java.nio.ByteBuffer.allocate(maxOf(size, 1 shl 16))
            val info = android.media.MediaCodec.BufferInfo()
            while (true) {
                val n = ex.readSampleData(buf, 0); if (n < 0) break
                info.set(0, n, ex.sampleTime, if (ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                mux.writeSampleData(ti, buf, info); ex.advance()
            }
            mux.stop(); out
        } catch (e: Exception) {
            android.util.Log.w("Playa", "remux failed", e); out.delete(); null
        } finally { runCatching { mux?.release() }; ex.release() }
    }

    private fun exists(u: Uri) = runCatching {
        ctx.contentResolver.query(u, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
    }.getOrDefault(true)

    private fun safe(s: String) = s.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().let(app.playa.tagger.PicardScript::fit).ifBlank { "track" }

    /** Copies [tmp] into "Playa downloads" in the library folder (made if needed). */
    private fun saveToFolder(tmp: File, name: String, mime: String): Uri {
        val cr = ctx.contentResolver
        val tree = settings.libraryFolder.value.ifBlank { settings.musicFolders.value.firstOrNull() ?: "" }
        if (tree.isBlank()) error("There's no music folder to save to yet.")
        val treeUri = Uri.parse(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val dir = child(treeUri, root, FOLDER) ?: DocumentsContract.createDocument(cr, root, Document.MIME_TYPE_DIR, FOLDER)
            ?: error("Android didn't let Playa make its \"$FOLDER\" folder. Is your music folder still there?")
        val doc = DocumentsContract.createDocument(cr, dir, mime, name) ?: error("Android didn't let Playa make the file. Is the phone full?")
        // A full phone, or the folder going away: half a song isn't left behind.
        try { (cr.openOutputStream(doc, "w") ?: error("Android didn't let Playa write the file. Is the phone full?")).use { out -> tmp.inputStream().use { it.copyTo(out) } } }
        catch (e: Throwable) { runCatching { DocumentsContract.deleteDocument(cr, doc) }; throw e }
        return doc
    }

    private fun child(tree: Uri, parent: Uri, name: String): Uri? {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        ctx.contentResolver.query(kids, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name && c.getString(2) == Document.MIME_TYPE_DIR) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        return null
    }

    /** The track's picture as a square JPEG (video thumbnails are cropped to their middle). */
    private fun cover(url: String): ByteArray? = runCatching {
        val bytes = NetGate.client.newCall(Request.Builder().url(url).header("User-Agent", NetGate.USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            ByteArrayOutputStream().also { Limits.copy(r.body.byteStream(), it, 16L shl 20, "The cover") }.toByteArray()
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val side = minOf(bmp.width, bmp.height)
        val sq = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
        ByteArrayOutputStream().also { sq.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }.getOrNull()

    /** Debug builds: true makes the site seem to refuse once, to try what happens then. */
    var trial: (() -> Boolean)? = null

    /** The site said too many requests. */
    private class Refused : java.io.IOException("The site is refusing downloads just now, even after a few breaks. Try again in a while.")

    private fun load(): List<Download> = runCatching {
        val a = JSONArray(File(ctx.filesDir, "downloads.json").readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val t = Track.web(o.getString("url"), o.getString("title"), o.getString("artist"), o.optLong("ms"), o.optString("art").ifEmpty { null }, o.optString("album").ifEmpty { null })
            Download(o.getLong("id"), t, o.getString("state"), error = o.optString("error").ifEmpty { null },
                file = o.optString("file").ifEmpty { null }, name = o.optString("name").ifEmpty { null }, at = o.optLong("at"),
                tags = o.optJSONObject("tags")?.let(TagSet::from), beside = o.optString("beside").ifEmpty { null })
        }
    }.getOrElse { emptyList() }

    private fun save() = synchronized(logFile) { runCatching {
        val a = JSONArray()
        // Unfinished ones too, so they carry on next time (as queued).
        _list.value.takeLast(200).forEach { d ->
            a.put(JSONObject().put("id", d.id).put("url", d.track.uri).put("title", d.track.title).put("artist", d.track.artist)
                .put("ms", d.track.durationMs).put("art", d.track.artUri ?: "").put("album", d.track.album ?: "")
                .put("state", if (d.state in ACTIVE) "queued" else d.state).put("error", d.error ?: "").put("file", d.file ?: "").put("name", d.name ?: "").put("at", d.at).put("tags", d.tags?.toJson()).put("beside", d.beside ?: ""))
        }
        val tmp = File(logFile.path + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(logFile)
    }.onFailure { android.util.Log.w("Playa", "downloads list not saved", it) } }

    companion object {
        const val FOLDER = "Playa downloads"
        /** How long it rests when the site says there were too many requests, and how many times for one song. */
        const val REST_MS = 5_000L
        const val RESTS = 3
        val ACTIVE = setOf("queued", "running", "wifi", "resting")
    }
}
