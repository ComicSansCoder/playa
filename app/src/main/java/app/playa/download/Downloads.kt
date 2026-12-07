package app.playa.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** One in-app download. [state] is "queued", "running", "done" or "failed". */
data class Download(
    val id: Long, val track: Track, val state: String = "queued", val done: Long = 0, val total: Long = 0,
    val error: String? = null, val file: String? = null, val name: String? = null, val at: Long = System.currentTimeMillis(),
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
                private val writer: TagWriter, private val onSaved: () -> Unit) {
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
            if (gone.isNotEmpty()) { _list.value = _list.value.filterNot { it.id in gone }; save() }
        }
        scope.launch(Dispatchers.IO) {
            for (id in queue) {
                val d = _list.value.firstOrNull { it.id == id && it.state == "queued" } ?: continue
                val job = launch { run(d) }
                synchronized(jobs) { jobs[id] = job }
                job.join()
                synchronized(jobs) { jobs.remove(id) }
            }
        }
    }

    /** Queues [tracks] (streams). Returns how many were queued (ones already queued are skipped). */
    fun add(tracks: List<Track>): Int {
        val busy = _list.value.filter { it.state == "queued" || it.state == "running" }.map { it.track.key }.toSet()
        val fresh = tracks.filter { it.isOnline && it.key !in busy }
        fresh.forEach { t -> val d = Download(ids.incrementAndGet(), t); update(d); queue.trySend(d.id) }
        return fresh.size
    }

    fun cancel(id: Long) {
        synchronized(jobs) { jobs[id] }?.cancel()
        _list.value = _list.value.filterNot { it.id == id && it.state != "done" }
        save()
    }

    fun retry(id: Long) {
        val d = _list.value.firstOrNull { it.id == id } ?: return
        update(d.copy(state = "queued", done = 0, total = 0, error = null)); queue.trySend(id)
    }

    /** Forgets finished and failed downloads (the files stay). */
    fun clearFinished() { _list.value = _list.value.filter { it.state == "queued" || it.state == "running" }; save() }

    private fun update(d: Download) {
        val l = _list.value
        _list.value = if (l.any { it.id == d.id }) l.map { if (it.id == d.id) d else it } else l + d
        if (d.state == "done" || d.state == "failed") save()
    }

    private suspend fun run(d0: Download) {
        var d = d0.copy(state = "running")
        update(d)
        val tmp = File(ctx.cacheDir, "dl-${d.id}")
        try {
            val t = d.track
            val pick = withContext(Dispatchers.IO) { Online.resolveAudio(t.uri, preferTaggable = settings.downloadFormat.value == "M4A") }
            if (!pick.progressive) error("This track only streams in small pieces (HLS), so it can't be saved")
            // In 1 MB ranges: YouTube slows down one long request to playback speed.
            val chunk = 1L shl 20
            var total = -1L
            tmp.outputStream().use { out ->
                var pos = 0L
                while (total < 0 || pos < total) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val req = Request.Builder().url(pick.url).header("User-Agent", NetGate.USER_AGENT)
                        .header("Range", "bytes=$pos-${pos + chunk - 1}").build()
                    NetGate.client.newCall(req).execute().use { r ->
                        if (r.code != 200 && r.code != 206) error("The server said ${r.code}")
                        if (total < 0) total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: r.body.contentLength()
                        val n = r.body.byteStream().use { it.copyTo(out) }
                        pos += n
                        if (r.code == 200 || n == 0L) total = pos   // the whole file came at once (or nothing more)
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
            // Tags and cover, where the format holds them; the name already says who and what.
            runCatching {
                val cover = t.artUri?.let { cover(it) }
                writer.write(uri, TagSet(title = t.title, artist = artist, album = t.album ?: ""), cover, null, "")
            }.onFailure { android.util.Log.w("Playa", "download tags not written", it) }
            d = d.copy(state = "done", file = uri.toString(), name = name, at = System.currentTimeMillis()); update(d)
            onSaved()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            d = d.copy(state = "failed", error = Online.explain(e)); update(d)
        } finally { tmp.delete() }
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

    private fun safe(s: String) = s.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().take(150)

    /** Copies [tmp] into "Playa downloads" in the library folder (made if needed). */
    private fun saveToFolder(tmp: File, name: String, mime: String): Uri {
        val cr = ctx.contentResolver
        val tree = settings.libraryFolder.value.ifBlank { settings.musicFolders.value.firstOrNull() ?: "" }
        if (tree.isBlank()) error("Choose a music folder in Settings first")
        val treeUri = Uri.parse(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val dir = child(treeUri, root, FOLDER) ?: DocumentsContract.createDocument(cr, root, Document.MIME_TYPE_DIR, FOLDER)
            ?: error("Couldn't make the $FOLDER folder")
        val doc = DocumentsContract.createDocument(cr, dir, mime, name) ?: error("Couldn't create the file")
        cr.openOutputStream(doc, "w")!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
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
        val bytes = NetGate.client.newCall(Request.Builder().url(url).header("User-Agent", NetGate.USER_AGENT).build()).execute().use { it.body.bytes() }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val side = minOf(bmp.width, bmp.height)
        val sq = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
        ByteArrayOutputStream().also { sq.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }.getOrNull()

    private fun load(): List<Download> = runCatching {
        val a = JSONArray(File(ctx.filesDir, "downloads.json").readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val t = Track.web(o.getString("url"), o.getString("title"), o.getString("artist"), o.optLong("ms"), o.optString("art").ifEmpty { null }, o.optString("album").ifEmpty { null })
            Download(o.getLong("id"), t, o.getString("state"), error = o.optString("error").ifEmpty { null },
                file = o.optString("file").ifEmpty { null }, name = o.optString("name").ifEmpty { null }, at = o.optLong("at"))
        }
    }.getOrElse { emptyList() }

    private fun save() = runCatching {
        val a = JSONArray()
        _list.value.filter { it.state == "done" || it.state == "failed" }.takeLast(200).forEach { d ->
            a.put(JSONObject().put("id", d.id).put("url", d.track.uri).put("title", d.track.title).put("artist", d.track.artist)
                .put("ms", d.track.durationMs).put("art", d.track.artUri ?: "").put("album", d.track.album ?: "")
                .put("state", d.state).put("error", d.error ?: "").put("file", d.file ?: "").put("name", d.name ?: "").put("at", d.at))
        }
        logFile.writeText(a.toString())
    }

    companion object { const val FOLDER = "Playa downloads" }
}
