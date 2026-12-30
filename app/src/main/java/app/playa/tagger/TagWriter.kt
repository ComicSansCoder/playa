package app.playa.tagger

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.TagOptionSingleton
import org.jaudiotagger.tag.images.ArtworkFactory
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

/** What is currently in a file, read before matching. */
data class FileInfo(val displayName: String, val relativePath: String, val tags: TagSet, val hasCover: Boolean)

/**
 * Reads and writes tags with jaudiotagger, and renames and moves files inside the folders the user chose.
 * Android doesn't let apps edit files in place, so each file is copied to the cache,
 * tagged there, and written back. Files the app didn't create need the user's one-time
 * Playa can change only files inside folders the user picked (Android's folder picker).
 */
class TagWriter(private val ctx: Context) {
    init {
        TagOptionSingleton.getInstance().isAndroid = true
        // WAV keeps tags in two places (an ID3 chunk and a RIFF INFO list); write both, so other
        // players that read only INFO see them too.
        TagOptionSingleton.getInstance().wavSaveOptions = org.jaudiotagger.audio.wav.WavSaveOptions.SAVE_BOTH_AND_SYNC
        Logger.getLogger("org.jaudiotagger").level = Level.OFF
    }

    private val taggable = setOf("mp3", "m4a", "mp4", "aac", "flac", "ogg", "oga", "opus", "wav", "aif", "aiff", "wma", "dsf")

    fun read(uri: Uri): FileInfo {
        val (name, rel) = nameAndPath(uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in taggable) return FileInfo(name, rel, TagSet(title = name.substringBeforeLast('.')), false)
        // Read straight from the open file where possible; copying a 40 MB FLAC just to read its tags is slow.
        direct(uri, ext)?.let { tag ->
            fun f(k: FieldKey) = runCatching { tag.getFirst(k) }.getOrNull().orEmpty()
            return FileInfo(name, rel, tagSet(::f, name), tag.cover != null)
        }
        val tmp = copyToCache(uri, ext)
        try {
            val tag = AudioFileIO.read(tmp).tag
            fun f(k: FieldKey) = runCatching { tag?.getFirst(k) }.getOrNull().orEmpty()
            return FileInfo(name, rel, tagSet(::f, name), tag?.firstArtwork != null)
        } catch (e: Exception) {
            return FileInfo(name, rel, TagSet(title = name.substringBeforeLast('.')), false)
        } finally { tmp.delete() }
    }

    private fun tagSet(f: (FieldKey) -> String, name: String) = TagSet(
        title = f(FieldKey.TITLE).ifBlank { name.substringBeforeLast('.') },
        artist = f(FieldKey.ARTIST), album = f(FieldKey.ALBUM), albumArtist = f(FieldKey.ALBUM_ARTIST),
        date = f(FieldKey.YEAR), track = f(FieldKey.TRACK).substringBefore('/').trim().toIntOrNull(), disc = f(FieldKey.DISC_NO).substringBefore('/').trim().toIntOrNull(),
        discTotal = f(FieldKey.DISC_TOTAL).toIntOrNull(), trackTotal = f(FieldKey.TRACK_TOTAL).toIntOrNull(),
        genre = f(FieldKey.GENRE), mbRecordingId = f(FieldKey.MUSICBRAINZ_TRACK_ID).ifBlank { null },
        mbReleaseId = f(FieldKey.MUSICBRAINZ_RELEASEID).ifBlank { null },
        // Several artists' ids can share a field: the first is the main one.
        mbArtistId = mbid(f(FieldKey.MUSICBRAINZ_ARTISTID)), mbAlbumArtistId = mbid(f(FieldKey.MUSICBRAINZ_RELEASEARTISTID)),
        mbReleaseGroupId = mbid(f(FieldKey.MUSICBRAINZ_RELEASE_GROUP_ID)),
    )

    private fun mbid(s: String) = s.trim().take(36).takeIf { MBID.matches(it) }

    /**
     * Tags and cover read with jaudiotagger, for files Android's own reader can't see into
     * (it ignores the tags in WAV, AIFF, DSF and WMA). Null if the file can't be read.
     */
    fun peek(uri: Uri): Pair<TagSet, ByteArray?>? {
        val name = nameAndPath(uri).first
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in taggable) return null
        val tag = direct(uri, ext) ?: run {
            val tmp = copyToCache(uri, ext)
            try { runCatching { AudioFileIO.read(tmp).tag?.let(::TagPeek) }.getOrNull() } finally { tmp.delete() }
        } ?: return null
        fun f(k: FieldKey) = runCatching { tag.getFirst(k) }.getOrNull().orEmpty()
        return tagSet(::f, name) to tag.cover
    }

    /**
     * Tags read straight from the open file, without copying it (see [DirectRead]). Null for
     * formats it doesn't cover, or if reading fails; callers then copy the file.
     */
    private fun direct(uri: Uri, ext: String): Peeked? = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).channel.use { DirectRead.read(it, ext) }
        }
    }.onFailure { android.util.Log.w("Playa", "direct tag read failed: $it") }.getOrNull()

    /**
     * Renames and moves a file by the naming [script] using the tags already in it (nothing is
     * written into the file). Returns (new "path/name", new address or null if unchanged).
     */
    fun renameByScript(uri: Uri, script: String, libraryFolder: String): Pair<String, Uri?> {
        val (name, _) = nameAndPath(uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        val t = read(uri).tags
        val (dirPath, newName) = plan(script, t, rootName(libraryFolder), ext)
        val newDir = dirPath.removePrefix(rootName(libraryFolder)).trim('/')
        val m = move(uri, libraryFolder, newDir, newName)
        m?.let { written += it.toString() }
        return "$dirPath$newName" to m
    }

    /** The cover inside a file, or null. */
    fun cover(uri: Uri): ByteArray? = android.media.MediaMetadataRetriever().let { r -> try { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { r.setDataSource(it.fileDescriptor); r.embeddedPicture } } finally { r.release() } }

    /** Whether the file is in the folder the naming script would put it in (so others of its album belong there too). */
    fun filed(uri: Uri, script: String, libraryFolder: String): Boolean =
        libraryFolder.isNotBlank() && scriptTarget(uri, script, libraryFolder).substringBeforeLast('/', "") == nameAndPath(uri).second.trimEnd('/')

    /** Where [renameByScript] would put the file, without doing it. */
    fun scriptTarget(uri: Uri, script: String, libraryFolder: String): String {
        val name = nameAndPath(uri).first
        val (dirPath, newName) = plan(script, read(uri).tags, rootName(libraryFolder), name.substringAfterLast('.', "").lowercase())
        return "$dirPath$newName"
    }

    /**
     * Writes [t] (and [cover], if given) into the file. If [script] is not null, the file is then
     * renamed by that Picard naming script and moved under [libraryFolder] (a chosen folder's tree URI,
     * path such as "Music/"). Safe to call for several files at once.
     */
    fun write(uri: Uri, t: TagSet, cover: ByteArray?, script: String?, libraryFolder: String): Written {
        val (name, rel) = nameAndPath(uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in taggable) {
            val tmp = copyToCache(uri, ext)
            try {
                val af = AudioFileIO.read(tmp)
                val tag = af.tagOrCreateAndSetDefault
                fun set(k: FieldKey, v: String?) { if (!v.isNullOrBlank()) runCatching { tag.setField(k, v) } }
                set(FieldKey.TITLE, t.title); set(FieldKey.ARTIST, t.artist); set(FieldKey.ALBUM, t.album)
                set(FieldKey.ALBUM_ARTIST, t.albumArtist); set(FieldKey.YEAR, t.date); set(FieldKey.GENRE, t.genre)
                set(FieldKey.TRACK, t.track?.toString()); set(FieldKey.TRACK_TOTAL, t.trackTotal?.toString())
                set(FieldKey.DISC_NO, t.disc?.toString()); set(FieldKey.DISC_TOTAL, t.discTotal?.toString())
                set(FieldKey.MUSICBRAINZ_TRACK_ID, t.mbRecordingId); set(FieldKey.MUSICBRAINZ_RELEASEID, t.mbReleaseId)
                set(FieldKey.MUSICBRAINZ_RELEASE_GROUP_ID, t.mbReleaseGroupId); set(FieldKey.MUSICBRAINZ_ARTISTID, t.mbArtistId)
                set(FieldKey.MUSICBRAINZ_RELEASEARTISTID, t.mbAlbumArtistId)
                if (cover != null) putCover(tag, cover)
                af.commit()
                putBack(uri, tmp)
            } finally { tmp.delete() }
        } else if (script == null) error(".$ext files can't hold tags")

        written += uri.toString()
        if (script == null) return Written("$rel$name", null)
        val (dirPath, newName) = plan(script, t, rootName(libraryFolder), ext)
        val newDir = dirPath.removePrefix(rootName(libraryFolder)).trim('/')
        val moved = move(uri, libraryFolder, newDir, newName)
        moved?.let { written += it.toString(); movedFrom[it.toString()] = uri.toString() }
        return Written("$dirPath$newName", moved)
    }

    /** Where a file is after [write]: its path as shown, and its new address if it was renamed or moved. */
    data class Written(val path: String, val moved: Uri?)

    /**
     * Writes the tagged copy [tmp] back over [uri]. Tags usually fit in the space a file keeps for
     * them, and then only the changed parts are written: a few kilobytes of a 40 MB FLAC.
     */
    private fun putBack(uri: Uri, tmp0: File) = rescue.keeping(uri.toString(), tmp0) { copy -> overwrite(uri, copy) }

    /** The whole tagged song is kept in Playa's own storage until it's safely in place (see [Rescue]). */
    private val rescue = Rescue(File(ctx.filesDir, "rescue"))

    /**
     * Finishes saves that were cut short (Playa was killed, the phone was full) from the copies kept.
     * Returns how many songs were put right. Called once, at launch.
     */
    fun recover(): Int = rescue.recover { address, copy ->
        val uri = Uri.parse(address)
        val now = ctx.contentResolver.query(uri, arrayOf(Document.COLUMN_SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else null }
        // Gone, or longer than what was being written: someone else has dealt with it since.
        if (now == null || now > copy.length()) false else { overwrite(uri, copy); true }
    }

    private fun overwrite(uri: Uri, tmp: File) {
        val done = runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).channel.use { old -> java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> tmp.inputStream().channel.use { new ->
                    if (old.size() != new.size()) return@runCatching false
                    val size = new.size()
                    val a = java.nio.ByteBuffer.allocate(PART); val b = java.nio.ByteBuffer.allocate(PART)
                    fun fill(c: java.nio.channels.FileChannel, buf: java.nio.ByteBuffer, at: Long) {
                        buf.clear().limit(minOf(PART.toLong(), size - at).toInt())
                        while (buf.hasRemaining()) if (c.read(buf, at + buf.position()) < 0) break
                        buf.flip()
                    }
                    var at = 0L
                    while (at < size) {
                        fill(old, a, at); fill(new, b, at)
                        if (a != b) { val w = b.duplicate(); while (w.hasRemaining()) out.write(w, at + w.position()) }
                        at += PART
                    }
                    out.force(false)
                    true
                } } }
            }
        }.getOrDefault(false)
        if (done) return
        // From here until the last byte is written, the copy is the only whole one: on disk first.
        java.io.RandomAccessFile(tmp, "rw").use { it.fd.sync() }
        (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("Can't write to this file")).use { out ->
            tmp.inputStream().use { it.copyTo(out, PART) }
            out.flush(); (out as? java.io.FileOutputStream)?.let { runCatching { it.fd.sync() } }
        }
    }

    /**
     * Embeds [cover] as the front cover. On Android, jaudiotagger's general artwork path tries to
     * read the picture with desktop Java's image tools and fails for FLAC and Ogg, so those formats
     * get their picture block built directly (size read with Android's decoder).
     */
    private fun putCover(tag: org.jaudiotagger.tag.Tag, cover: ByteArray) {
        val png = cover.size > 3 && cover[0] == 0x89.toByte() && cover[1] == 'P'.code.toByte()
        val mime = if (png) "image/png" else "image/jpeg"
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(cover, 0, cover.size, o)
        when (tag) {
            is org.jaudiotagger.tag.flac.FlacTag -> {
                tag.deleteArtworkField()
                tag.setField(tag.createArtworkField(cover, 3, mime, "", o.outWidth.coerceAtLeast(0), o.outHeight.coerceAtLeast(0), 24, 0))
            }
            is org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag -> { tag.deleteArtworkField(); tag.setArtworkField(cover, mime) }
            else -> {
                val art = ArtworkFactory.getNew().apply { binaryData = cover; mimeType = mime; pictureType = 3; description = ""; width = o.outWidth; height = o.outHeight }
                tag.deleteArtworkField(); tag.setField(art)
            }
        }
    }

    /** Files Playa has tagged while running (their new addresses), which auto-tagging leaves alone. */
    val written: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** Display name of a chosen folder: "Music" for primary:Music. */
    fun rootName(tree: String): String =
        if (tree.isBlank()) "" else DocumentsContract.getTreeDocumentId(Uri.parse(tree)).substringAfter(':').ifBlank { "Phone" }

    /**
     * Moves the document into [dir] (created as needed) under the chosen library folder [tree] and
     * renames it. If no library folder is set, or the file lives under a different chosen folder
     * that can't be moved across, it's renamed where it is.
     */
    @Synchronized private fun move(doc: Uri, tree: String, dir: String, newName: String): Uri? {
        val cr = ctx.contentResolver
        var current = doc
        if (tree.isNotBlank()) runCatching {
            val treeUri = Uri.parse(tree)
            var parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            for (part in dir.split('/').filter { it.isNotBlank() }) parent = child(treeUri, parent, part) ?: DocumentsContract.createDocument(cr, parent, Document.MIME_TYPE_DIR, part)!!
            val docId = DocumentsContract.getDocumentId(doc)
            val srcParent = DocumentsContract.buildDocumentUriUsingTree(doc, docId.substringBeforeLast('/'))
            if (DocumentsContract.getDocumentId(parent) != docId.substringBeforeLast('/'))
                current = DocumentsContract.moveDocument(cr, doc, srcParent, parent) ?: doc
        }
        val name = nameAndPath(current).first
        // Only the capitals differ: the phone's storage takes that for the same name, already in use,
        // and would add " (1)". So it goes by way of another name.
        if (name != newName && name.equals(newName, ignoreCase = true))
            current = rename(current, "playa-$newName")
        if (name != newName) current = rename(current, newName)
        return current.takeIf { it != doc }
    }

    /** Renames, or leaves the name if that fails: by now the file may have moved, and its new address must reach the caller. */
    private fun rename(doc: Uri, name: String): Uri =
        runCatching { DocumentsContract.renameDocument(ctx.contentResolver, doc, name) }
            .onFailure { android.util.Log.w("Playa", "rename failed", it) }.getOrNull() ?: doc

    private fun child(tree: Uri, parent: Uri, name: String): Uri? {
        // On the phone's own storage a folder's id is its path, so it's asked for directly:
        // listing a folder of a few hundred artists for every file takes longer than tagging it.
        if (tree.authority == PHONE) {
            val id = DocumentsContract.getDocumentId(parent).let { if (it.endsWith(':')) it + name else "$it/$name" }
            val there = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            return runCatching {
                ctx.contentResolver.query(there, arrayOf(Document.COLUMN_MIME_TYPE), null, null, null)?.use { c -> there.takeIf { c.moveToFirst() && c.getString(0) == Document.MIME_TYPE_DIR } }
            }.getOrNull()
        }
        return ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent)),
            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name && c.getString(2) == Document.MIME_TYPE_DIR) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            null
        }
    }

    /** Permanently deletes the file (folders chosen with the picker have no trash). */
    fun delete(uri: Uri) = DocumentsContract.deleteDocument(ctx.contentResolver, uri)

    /** Lyrics stored in the file's tags (USLT, LYRICS, ©lyr), or null. */
    fun readLyrics(uri: Uri): String? {
        val (name, _) = nameAndPath(uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in taggable) return null
        direct(uri, ext)?.let { tag -> return runCatching { tag.getFirst(FieldKey.LYRICS) }.getOrNull()?.takeIf { it.isNotBlank() } }
        val tmp = copyToCache(uri, ext)
        return try { runCatching { AudioFileIO.read(tmp).tag?.getFirst(FieldKey.LYRICS) }.getOrNull()?.takeIf { it.isNotBlank() } }
        finally { tmp.delete() }
    }

    /** Writes [text] as the file's lyrics tag. The UI asks the user (and Android) first. */
    fun writeLyrics(uri: Uri, text: String) {
        val (name, _) = nameAndPath(uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in taggable) error(".$ext files can't hold lyrics")
        val tmp = copyToCache(uri, ext)
        try {
            val af = AudioFileIO.read(tmp)
            af.tagOrCreateAndSetDefault.setField(FieldKey.LYRICS, text)
            af.commit()
            putBack(uri, tmp)
        } finally { tmp.delete() }
    }

    /** (file name, folder path ending in "/") of a document. */
    private fun nameAndPath(uri: Uri): Pair<String, String> {
        ctx.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) {
                val path = runCatching { DocumentsContract.getDocumentId(uri).substringAfter(':').substringBeforeLast('/', "") }.getOrDefault("")
                return (it.getString(0) ?: "track") to (if (path.isEmpty()) "" else "$path/")
            }
        }
        error("The file isn't there any more: moved or deleted")
    }

    private fun copyToCache(uri: Uri, ext: String): File {
        val f = File.createTempFile("tag", ".$ext", ctx.cacheDir)
        try { (ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Can't read this file")).use { i -> f.outputStream().use { i.copyTo(it, PART) } } }
        catch (e: Throwable) { f.delete(); throw e }
        return f
    }

    companion object {
        private const val PART = 256 * 1024
        const val PHONE = "com.android.externalstorage.documents"
        private val MBID = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        /** New address → old address of every file Playa has moved, so the library knows it isn't new music. */
        val movedFrom = java.util.concurrent.ConcurrentHashMap<String, String>()
        /** Where [script] puts a file under the folder named [rootName]: (folder path ending in "/", file name with extension). */
        fun plan(script: String, t: TagSet, rootName: String, ext: String): Pair<String, String> {
            val path = PicardScript.render(script, t).ifBlank { PicardScript.fit(t.title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()).ifBlank { "track" } }
            val dir = path.substringBeforeLast('/', "")
            val root = if (rootName.isBlank()) "" else rootName.trimEnd('/') + "/"
            return (if (dir.isEmpty()) root else "$root$dir/") to "${path.substringAfterLast('/')}.$ext"
        }
    }
}
