package app.playa.data

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File

data class Album(val id: Long, val name: String, val artist: String, val artUri: String, val tracks: List<Track>, val year: Int = 0, val addedAt: Long = 0) {
    val durationMs get() = tracks.sumOf { it.durationMs }
    /**
     * Only some of the album is on the phone: track numbers have gaps (you have 1, 3 and 7), or
     * there are just one or two tracks. Files don't reliably say how many tracks an album has,
     * so an album missing only its last tracks can't be told apart from a complete one.
     */
    val partial: Boolean get() {
        val nos = tracks.filter { it.discNo <= 1 }.map { it.trackNo }.filter { it > 0 }
        return tracks.size <= 2 || (nos.isNotEmpty() && nos.max() > nos.distinct().size)
    }
}

data class Library(
    val songs: List<Track> = emptyList(),
    val albums: List<Album> = emptyList(),
    val loaded: Boolean = false,
    /** Set while a scan is reading new files: (done, total). */
    val scanning: Pair<Int, Int>? = null,
    /** No folder has been chosen yet. */
    val noFolders: Boolean = false,
)

/**
 * The music in the folders the user chose (Android's folder picker), and nothing else on the
 * phone. Each file's tags are read once and kept in a small cache, so later scans only read
 * files that are new or changed.
 */
class LocalLibrary(private val ctx: Context, private val scope: CoroutineScope, private val folders: () -> Set<String>) {
    private val _lib = MutableStateFlow(Library())
    val library: StateFlow<Library> = _lib
    private var job: Job? = null
    private val cacheFile = File(ctx.filesDir, "scan-cache.json")
    private val audio = setOf("mp3", "m4a", "mp4", "aac", "flac", "ogg", "oga", "opus", "wav", "aif", "aiff", "wma", "alac", "ape", "wv", "mka", "webm", "dsf")

    /** Called after every scan (for the library's status line). */
    var onScanned: (suspend () -> Unit)? = null

    /** Called after a scan that found files never seen before (for auto-tagging). */
    var onFresh: (suspend (List<Track>) -> Unit)? = null

    /** Called with each file whose address changed (old key, new key), to re-link playlists and history. */
    var onRekey: (suspend (List<Pair<String, String>>) -> Unit)? = null

    @Synchronized fun refresh() { job?.cancel(); job = scope.launch(Dispatchers.IO) { guard("scan") { scan() } } }

    /** A file that's just been deleted is gone from the library before the next scan says so. */
    @Synchronized fun forget(key: String) {
        val l = _lib.value
        if (l.songs.none { it.key == key }) return
        val songs = l.songs.filterNot { it.key == key }
        byTitle = Owned.index(songs); ownedCache.clear()
        _lib.value = l.copy(songs = songs, albums = l.albums.mapNotNull { al -> if (al.tracks.none { it.key == key }) al else al.copy(tracks = al.tracks.filterNot { it.key == key }).takeIf { it.tracks.isNotEmpty() } })
    }

    /** Rescans now and returns how many files were new. */
    suspend fun rescan(): Int = withContext(Dispatchers.IO) { job?.cancelAndJoin(); scan() }

    /** Keeps access to a folder the user picked, across restarts. */
    fun keep(tree: Uri) = ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)

    /** True if [u] is a document inside one of the folders the user gave Playa (and still has access to). */
    fun allowed(u: Uri): Boolean {
        if (u.scheme != "content" || u.authority.isNullOrBlank()) return false
        val tree = runCatching { DocumentsContract.getTreeDocumentId(u) }.getOrNull() ?: return false
        if (runCatching { DocumentsContract.getDocumentId(u) }.getOrNull() == null) return false
        return ctx.contentResolver.persistedUriPermissions.any { p ->
            p.isReadPermission && p.uri.authority == u.authority && runCatching { DocumentsContract.getTreeDocumentId(p.uri) }.getOrNull() == tree
        }
    }

    fun release(tree: Uri) = runCatching {
        ctx.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    private companion object {
        /** Formats whose tags Android's MediaMetadataRetriever doesn't read. */
        val OWN_READER = setOf("wav", "aif", "aiff", "dsf", "wma")
    }

    private data class Entry(val uri: String, val name: String, val modified: Long, val size: Long, val folder: String)

    private data class Meta(
        val modified: Long, val size: Long, val title: String?, val artist: String?, val album: String?, val albumArtist: String?,
        val durationMs: Long, val year: Int, val trackNo: Int, val discNo: Int,
    )

    /** The scan and [touched] take turns. */
    private val turn = kotlinx.coroutines.sync.Mutex()
    /** What the last scan (or the cache, before it) found. */
    private var known: List<Entry> = emptyList()
    private var metas: Map<String, Meta> = emptyMap()

    private suspend fun scan(): Int {
        val n = turn.withLock { scanNow() }
        // What follows can take minutes (tagging new files), so it doesn't hold up [touched]. It reads
        // and moves files that can vanish meanwhile (a download finishing in another app): a failure
        // is logged, never the end of the app. It isn't part of the scan's job either: files count as
        // new only once, so if the next scan stopped the tagging, the rest would never be tagged.
        val new = fresh
        if (new.isNotEmpty()) scope.launch(Dispatchers.IO) { tagging.withLock { guard("auto-tag") { onFresh?.invoke(new) } } }
        settle()
        return n
    }

    /** One batch of new files at a time. */
    private val tagging = kotlinx.coroutines.sync.Mutex()
    private var settling: Job? = null
    /** The checks after a scan; a later scan's replace an earlier one's. */
    @Synchronized private fun settle() {
        settling?.cancel()
        settling = scope.launch(Dispatchers.IO) { guard("relink old") { relinkOld() }; guard("after scan") { onScanned?.invoke() } }
    }

    /**
     * Files Playa has just changed itself (old address to new): only they are read again, so a tag
     * shows in the library at once instead of after a walk through every folder.
     */
    suspend fun touched(changes: List<Pair<String, String>>) = withContext(Dispatchers.IO) {
        if (changes.isEmpty()) return@withContext
        val done = turn.withLock {
            runCatching {
                if (known.isEmpty()) return@runCatching false
                val old = changes.mapTo(HashSet()) { it.first }
                val fresh = changes.map { (_, n) -> entryOf(Uri.parse(n)) ?: return@runCatching false }
                val cache = metas.toMutableMap()
                val seen = loadSeen()
                changes.forEach { (o, n) -> if (o != n) { cache.remove(o); seen[n] = seen.remove(o) ?: 0L } }
                fresh.forEach { f -> read(f)?.let { cache[f.uri] = it } }
                firstSeen = seen.toMap()
                val now = fresh.mapTo(HashSet()) { it.uri }
                publish(known.filterNot { it.uri in old || it.uri in now } + fresh, cache, null)
                saveSeen(seen); saveCache(cache)
                true
            }.getOrDefault(false)
        }
        if (done) settle() else refresh()
    }

    /** A file as a scan would list it; null if it's not in plain storage, or can't be read. */
    private fun entryOf(u: Uri): Entry? {
        if (u.authority != app.playa.tagger.TagWriter.PHONE) return null
        val folder = folderOf(u) ?: return null
        return ctx.contentResolver.query(u, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) Entry(u.toString(), c.getString(0), c.getLong(1), c.getLong(2), folder) else null
        }
    }

    /** The folder path shown for a file, from its address (the phone's own storage only, where ids are paths). */
    private fun folderOf(u: Uri): String? {
        val root = DocumentsContract.getTreeDocumentId(u); val id = DocumentsContract.getDocumentId(u)
        if (!id.startsWith(root)) return null
        val inside = id.removePrefix(root).trim('/').substringBeforeLast('/', "")
        return root.substringAfter(':').ifBlank { root } + if (inside.isEmpty()) "" else "/$inside"
    }

    /** The library as the last scan left it, shown while the folders are walked. */
    private fun fromCache(trees: List<Uri>, cache: Map<String, Meta>) = runCatching {
        val given = trees.mapTo(HashSet()) { it.authority to DocumentsContract.getTreeDocumentId(it) }
        val files = cache.entries.mapNotNull { (k, m) ->
            val u = Uri.parse(k)
            if (u.authority != app.playa.tagger.TagWriter.PHONE || (u.authority to DocumentsContract.getTreeDocumentId(u)) !in given) return@mapNotNull null
            Entry(k, DocumentsContract.getDocumentId(u).substringAfterLast('/').substringAfter(':'), m.modified, m.size, folderOf(u) ?: return@mapNotNull null)
        }
        if (files.isNotEmpty()) { firstSeen = loadSeen().toMap(); publish(files, cache, null) }
    }

    private suspend fun scanNow(): Int {
        val trees = folders().map(Uri::parse).filter { t -> ctx.contentResolver.persistedUriPermissions.any { it.uri == t && it.isReadPermission } }
        if (trees.isEmpty()) { _lib.value = Library(loaded = true, noFolders = true); fresh = emptyList(); return 0 }
        val cache = loadCache()
        if (!_lib.value.loaded) fromCache(trees, cache)
        // False if a folder couldn't be read (the card was out, the storage service was busy). What's missing
        // then may well still be there: nothing is forgotten, and nothing counts as moved.
        var whole = true
        val files = trees.flatMap { tree -> list(tree) { whole = false } }.distinctBy { it.uri }.sortedBy { it.uri }
        // Files moved or renamed (in Playa's file manager, or elsewhere) keep their size and time:
        // their tags carry over without reading, and playlists, history and stars follow them.
        val present = files.mapTo(HashSet()) { it.uri }
        val gone = (if (whole) cache.filterKeys { it !in present } else emptyMap()).entries.groupBy { it.value.size to it.value.modified }
        val moves = mutableListOf<Pair<String, String>>()
        for (f in files) if (f.uri !in cache) {
            val old = gone[f.size to f.modified]?.singleOrNull() ?: continue
            cache[f.uri] = old.value; moves += "local:${old.key}" to "local:${f.uri}"
        }
        // When each file first turned up, for "new this week": tagging and moving change a file's
        // own modified time, so that can't be used.
        val seen = loadSeen()
        val upgrade = !seenFile.exists() && cache.isNotEmpty()
        val now = System.currentTimeMillis()
        for ((o, n) in moves) seen[n.removePrefix("local:")] = seen.remove(o.removePrefix("local:")) ?: 0L
        for (f in files) if (f.uri !in seen) {
            val from = app.playa.tagger.TagWriter.movedFrom[f.uri]
            seen[f.uri] = when {
                from != null -> seen[from] ?: 0L
                upgrade -> 0L                    // already here before Playa kept track: not new
                cache.isEmpty() -> f.modified    // the very first scan: the best guess there is
                else -> now
            }
        }
        if (whole) seen.keys.retainAll(present)
        firstSeen = seen.toMap()
        val stale = files.filter { f -> cache[f.uri]?.let { it.modified != f.modified || it.size != f.size } ?: true }
        // Files never seen before (not just changed). None count on the very first scan.
        val firstScan = cache.isEmpty()
        val newUris = if (firstScan) emptySet() else stale.filter { it.uri !in cache }.map { it.uri }.toSet()
        publish(files, cache, if (stale.isEmpty()) null else 0 to stale.size)
        // Before the new addresses are saved: once they are, no later scan would see these files as moved.
        if (moves.isNotEmpty()) withContext(NonCancellable) { guard("relink") { onRekey?.invoke(moves) } }
        saveSeen(seen)
        fun kept() = if (whole) cache.filterKeys { it in present } else cache

        // Read tags of new or changed files, a few at a time, showing progress as they come in.
        if (stale.isNotEmpty()) {
            val gate = Semaphore(4)
            var done = 0
            coroutineScope {
                stale.chunked(40).forEach { chunk ->
                    chunk.map { f -> async { gate.withPermit { f.uri to read(f) } } }.awaitAll().forEach { (u, m) -> if (m != null) cache[u] = m }
                    done += chunk.size
                    publish(files, cache, done to stale.size)
                }
            }
            saveCache(kept())
        }
        publish(files, cache, null)
        fresh = _lib.value.songs.filter { it.uri in newUris }
        if (moves.isNotEmpty()) saveCache(kept())
        return stale.size
    }

    private suspend fun guard(what: String, f: suspend () -> Unit) {
        try { f() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { android.util.Log.w("Playa", "$what failed", e) }
    }

    /** Every audio file under [tree], with the folder path shown to the user. */
    private suspend fun list(tree: Uri, unread: () -> Unit): List<Entry> {
        val out = java.util.Collections.synchronizedList(mutableListOf<Entry>())
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        // Folders still to walk, (document id, folder path), a level at a time and several at once.
        var level = listOf(rootId to rootId.substringAfter(':').ifBlank { rootId })
        val gate = Semaphore(6)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
        while (level.isNotEmpty()) {
            val todo = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            coroutineScope { level.forEach { (id, path) -> launch(Dispatchers.IO) { gate.withPermit { runCatching {
                ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), cols, null, null, null).let { it ?: throw java.io.IOException("no answer") }.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0); val name = c.getString(1) ?: continue; val mime = c.getString(2) ?: ""
                        if (name.startsWith(".")) continue
                        // Soulseek's unfinished downloads: partial files that come and go.
                        if (mime == Document.MIME_TYPE_DIR) { if (!name.equals("Soulseek Incomplete", true)) todo += docId to "$path/$name" }
                        else if (mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in audio)
                            out += Entry(DocumentsContract.buildDocumentUriUsingTree(tree, docId).toString(), name, c.getLong(3), c.getLong(4), path)
                    }
                }
            }.onFailure { android.util.Log.w("Playa", "couldn't list a folder", it); unread() } } } } }
            level = todo.toList()
        }
        return out
    }

    private val tagReader by lazy { app.playa.tagger.TagWriter(ctx) }

    private fun read(f: Entry): Meta? = readAndroid(f)?.let { m ->
        // Android's reader sees no tags in these formats; read them the way the tagger does.
        if (f.name.substringAfterLast('.', "").lowercase() !in OWN_READER) return@let m
        val t = runCatching { tagReader.peek(Uri.parse(f.uri))?.first }.getOrNull() ?: return@let m
        val fileTitle = f.name.substringBeforeLast('.')
        m.copy(
            title = t.title.takeIf { it.isNotBlank() && it != fileTitle } ?: m.title,
            artist = t.artist.ifBlank { null } ?: m.artist, album = t.album.ifBlank { null } ?: m.album,
            albumArtist = t.albumArtist.ifBlank { null } ?: m.albumArtist,
            year = t.date.take(4).toIntOrNull() ?: m.year, trackNo = t.track ?: m.trackNo, discNo = t.disc ?: m.discNo,
        )
    }

    private fun readAndroid(f: Entry): Meta? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, Uri.parse(f.uri))
            fun s(k: Int) = r.extractMetadata(k)?.trim()?.takeIf { it.isNotEmpty() }
            fun n(k: Int) = s(k)?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0
            Meta(
                f.modified, f.size, s(MediaMetadataRetriever.METADATA_KEY_TITLE), s(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                s(MediaMetadataRetriever.METADATA_KEY_ALBUM), s(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                s(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                s(MediaMetadataRetriever.METADATA_KEY_YEAR)?.take(4)?.toIntOrNull() ?: s(MediaMetadataRetriever.METADATA_KEY_DATE)?.take(4)?.toIntOrNull() ?: 0,
                n(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER), n(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
            )
        } finally { r.release() }
    }.getOrNull()

    private fun publish(files: List<Entry>, cache: Map<String, Meta>, scanning: Pair<Int, Int>?) {
        known = files; metas = cache.toMap()
        val albumArtists = HashMap<Long, String>()
        val songs = files.map { f ->
            val m = cache[f.uri]
            var title = m?.title ?: f.name.substringBeforeLast('.')
            var artist = m?.artist ?: ""
            var trackNo = m?.trackNo ?: 0
            // Untagged files: the file's name read as well as it can be ("Artist - Album - 02 - Title").
            if (m?.title == null) Names.fromFileName(f.name).let { (a, t, n) -> title = t; if (artist.isBlank() && a != null) artist = a; if (trackNo == 0) trackNo = n }
            val album = m?.album?.takeUnless { it.isBlank() || it == f.folder.substringAfterLast('/') }
            val albumArtist = m?.albumArtist ?: artist
            if (album != null) albumArtists.putIfAbsent("$albumArtist|$album".lowercase().hashCode().toLong() and 0xffffffffL, albumArtist.ifBlank { "Unknown artist" })
            Track(
                key = "local:${f.uri}", uri = f.uri, title = title, artist = artist.ifBlank { "Unknown artist" },
                album = album, durationMs = m?.durationMs ?: 0, artUri = f.uri, folder = f.folder,
                albumId = if (album == null) -(f.uri.hashCode().toLong() and 0xffffffffL) - 1 else "$albumArtist|$album".lowercase().hashCode().toLong() and 0xffffffffL,
                year = m?.year ?: 0, addedAt = firstSeen[f.uri] ?: f.modified, trackNo = trackNo, discNo = m?.discNo ?: 0,
            )
        }
        val albums = songs.filter { it.album != null }.groupBy { it.albumId }.map { (id, t0) ->
            val t = t0.sortedWith(compareBy({ it.discNo }, { if (it.trackNo == 0) 9999 else it.trackNo }, { it.title.lowercase() }))
            Album(id, t.first().album!!, albumArtists[id] ?: t.groupingBy { it.artist }.eachCount().maxBy { it.value }.key, t.first().artUri!!, t,
                year = t.maxOf { it.year }, addedAt = t.minOf { it.addedAt })
        }.sortedBy { it.name.lowercase() }
        byTitle = Owned.index(songs)
        ownedCache.clear()
        _lib.value = Library(songs.sortedBy { it.title.lowercase() }, albums, loaded = true, scanning = scanning)
    }

    @Volatile private var byTitle: Map<String, List<Track>> = emptyMap()
    private val ownedCache = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** The file on the phone that is the same song as online track [t], or null if there's none. */
    fun owned(t: Track): Track? {
        if (!t.isOnline) return null
        val hit = ownedCache.getOrPut(t.key) { Owned.match(t, byTitle) ?: Unit }
        return hit as? Track
    }

    /** Files these keys were first seen as, for auto-tagging: keys new since the last scan. */
    @Volatile var fresh: List<Track> = emptyList(); private set

    /**
     * Playlists and history made before folder access pointed at Android's old media addresses.
     * Each such track is matched to a file in the chosen folders by title, artist and length.
     */
    private suspend fun relinkOld() {
        val fix = onRekey ?: return
        val songs = _lib.value.songs
        val byTitle = songs.groupBy { it.title.lowercase() }
        val pairs = (oldTracks?.invoke() ?: emptyList()).mapNotNull { old ->
            byTitle[old.title.lowercase()]?.firstOrNull { n ->
                (old.artist.equals(n.artist, true) || old.artist == "Unknown artist") &&
                    (old.durationMs == 0L || n.durationMs == 0L || kotlin.math.abs(old.durationMs - n.durationMs) < 2500)
            }?.let { old.key to it.key }
        }
        if (pairs.isNotEmpty()) fix(pairs)
    }

    /** Supplies tracks still filed under old media addresses (set by the app). */
    var oldTracks: (suspend () -> List<Track>)? = null

    private val seenFile = File(ctx.filesDir, "first-seen.json")
    @Volatile private var firstSeen: Map<String, Long> = emptyMap()
    private fun loadSeen(): MutableMap<String, Long> = runCatching {
        val o = JSONObject(seenFile.readText()); o.keys().asSequence().associateWith { o.getLong(it) }.toMutableMap()
    }.getOrElse { mutableMapOf() }
    private fun saveSeen(m: Map<String, Long>) = runCatching {
        val o = JSONObject(); m.forEach { (k, v) -> o.put(k, v) }
        val tmp = File(seenFile.path + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(seenFile)
    }

    private fun loadCache(): MutableMap<String, Meta> = runCatching {
        val o = JSONObject(cacheFile.readText())
        o.keys().asSequence().associateWith { k ->
            val j = o.getJSONObject(k)
            // Entries from before Playa read these formats itself: read them again.
            if (j.optInt("v") < 3 && Uri.decode(k).substringAfterLast('.').lowercase() in OWN_READER) return@associateWith null
            Meta(j.optLong("m"), j.optLong("s"), j.optString("t").ifEmpty { null }, j.optString("a").ifEmpty { null }, j.optString("al").ifEmpty { null },
                j.optString("aa").ifEmpty { null }, j.optLong("d"), j.optInt("y"), j.optInt("tn"), j.optInt("dn"))
        }.filterValues { it != null }.mapValues { it.value!! }.toMutableMap()
    }.getOrElse { mutableMapOf() }

    private fun saveCache(c: Map<String, Meta>) = runCatching {
        val o = JSONObject()
        c.forEach { (k, m) ->
            o.put(k, JSONObject().put("m", m.modified).put("s", m.size).put("t", m.title ?: "").put("a", m.artist ?: "").put("al", m.album ?: "")
                .put("aa", m.albumArtist ?: "").put("d", m.durationMs).put("y", m.year).put("tn", m.trackNo).put("dn", m.discNo).put("v", 3))
        }
        val tmp = File(cacheFile.path + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(cacheFile)
    }

    fun find(key: String): Track? = _lib.value.songs.firstOrNull { it.key == key }
}

/** Spots a file on the phone that's the same song as something online, in whatever writing either has it. */
object Owned {
    private val feat = Regex("""\s(feat|ft|featuring)\.?\s.*$""")
    private val junk = Regex("""[^\p{L}\p{N}\p{M}]+""")
    private val TOPIC = Regex("(?i)\\s*-\\s*topic$")
    private val VEVO = Regex("(?i)vevo$")

    private fun bare(folded: String) = Script.close(folded.replace(feat, "").replace(junk, " ").trim())

    /** "Song (Official Video) [HD] feat. X" → "song"; "「さくら」" keeps its name. */
    fun norm(s: String): String {
        val f = Script.fold(s)
        val out = bare(f.replace(Script.BRACKETS, " "))
        // All of it in brackets, 「さくら」: that's the name (but "(Intro)" never was one).
        return out.ifEmpty { if (Script.latin(f)) "" else bare(f) }
    }
    private val QUOTED = Regex("""[「『《]([^」』》]+)[」』》]""")
    private val DECOR = Regex("""(official|music|video|audio|lyrics?|mv|m v|full|hd|hq|4k|ver|teaser| )+""")

    /** Every name a title gives: "夜に駆ける (Racing into the Night)" and "Racing into the Night / 夜に駆ける" have two. */
    fun names(title: String): List<String> {
        val main = norm(title)
        if (title.all { it.code < 128 }) return listOf(main).filter { it.isNotEmpty() }
        val f = Script.fold(title)
        val inside = Regex("""[(\[【]([^)\]】]+)[)\]】]""").findAll(f).map { bare(it.groupValues[1]) }
        // "エレクトラム - ELECTRUM", "Racing into the Night / 夜に駆ける": the same name twice, in two writings.
        val halves = f.replace(Script.BRACKETS, " ").split(" - ", " / ", "/", "|", limit = 2).map(::bare).takeIf { it.size == 2 && !Script.comparable(it[0], it[1]) }.orEmpty()
        // YOASOBI「夜に駆ける」 Official Music Video: what's quoted is the song.
        val quoted = QUOTED.findAll(f).map { bare(it.groupValues[1]) }
        // Only a name in another writing: "(ライブ)" or "(Live)" beside it is not a name.
        val others = inside.filter { !Script.comparable(it, main) } + halves
        return (listOf(main) + others.filter { it.length > 1 && version(it).isEmpty() && !DECOR.matches(it) } + quoted).filter { it.isNotEmpty() }.distinct()
    }

    private fun artist(s: String) = norm(s.replace(TOPIC, "").replace(VEVO, ""))
    private fun artists(s: String) = names(s.replace(TOPIC, "").replace(VEVO, ""))

    /** What kind of recording a title says it is: live, remix, edit, demo… (empty for the plain studio one). */
    fun version(title: String): Set<String> {
        val s = Script.fold(title).replace(ORIGINAL, " ")
        val out = VERSION.findAll(s).map { m -> m.value.let { SAME[it] ?: it } }.toMutableSet()
        for ((words, kind) in ELSEWHERE) if (words.containsMatchIn(s)) out += kind
        return out
    }
    private val ORIGINAL = Regex("""original (mix|version)|album version|lp version|single version|オリジナル・?(ミックス|バージョン)""")
    private val VERSION = Regex("""\b(live|remix|rmx|mix|mixed|edit|version|acoustic|unplugged|demo|instrumental|cover|karaoke|session|rework|bootleg|dub|reprise|extended|sped up|slowed|nightcore|rehearsal|take)\b""")
    private val SAME = mapOf("rmx" to "remix", "mixed" to "mix")
    /** The same words in other languages, as [Script.fold] leaves them. */
    private val ELSEWHERE = listOf(
        """ライ[ブヴ](?!ラリ)|生演奏|現場|现场|演唱會|演唱会|라이브|\b(en vivo|en directo|ao vivo|dal vivo|en concert|en public|canli|концерт[а-я]*|live-?aufnahme)\b|บันทึกการแสดงสด""" to "live",
        """リミックス|混音|리믹스|\b(remezcla|ремикс)\b""" to "remix",
        """アコースティック|不插電|不插电|어쿠스틱|\b(acustico|acustica|acoustique|акустика|akustik)\b""" to "acoustic",
        """インスト|伴奏|純音樂|纯音乐|반주|\b(instrumentale?|инструментал)\b""" to "instrumental",
        """カラオケ|オフボーカル|노래방|卡拉ok|\b(караоке)\b""" to "karaoke",
        """カバー|歌ってみた|翻唱|커버|\b(кавер|reprise de)\b""" to "cover",
        """デモ(?!ン)|데모|\b(демо)\b""" to "demo",
    ).map { (p, k) -> Regex(p) to k }

    /** [songs] by every name they go by, and by how it sounds, for [match]. */
    fun index(songs: List<Track>): Map<String, List<Track>> {
        val out = HashMap<String, MutableList<Track>>()
        for (t in songs) for (k in names(t.title).flatMap { listOf(it, "~" + Script.sound(it)) }.distinct()) out.getOrPut(k) { ArrayList(1) } += t
        return out
    }

    private fun sameArtist(a: String, b: String) = a == b || (Script.telling(a) && a in b) || (Script.telling(b) && b in a)

    /**
     * The file on the phone that is the same recording as online track [t], or null. Same title and
     * artist, same version (a live take or a remix is not the studio track, and the other way round),
     * and both lengths known and within ten seconds: a live stream, whose length isn't known, is
     * never taken for a file. A name written another way ("Кино", "Kino") counts if it sounds the same.
     * [byTitle] is an [index]. With [searched], [t] came up in a search for the song and its artist: then an
     * artist that can't be compared ("Kenshi Yonezu", "米津玄師") doesn't rule it out if the length is right.
     */
    fun match(t: Track, byTitle: Map<String, List<Track>>, searched: Boolean = false): Track? {
        if (t.durationMs <= 0) return null
        // YouTube titles are often "Artist - Song".
        val split = t.title.split(" - ", " – ", " — ", limit = 2).takeIf { it.size == 2 }
        val titles = (names(t.title) + split?.get(1)?.let(::names).orEmpty()).distinct()
        val by = (artists(t.artist) + split?.get(0)?.let(::artists).orEmpty()).filter { it.isNotEmpty() }
        val version = version(t.title)
        fun fits(l: Track, exact: Boolean): Boolean {
            val off = kotlin.math.abs(t.durationMs - l.durationMs)
            if (l.durationMs <= 0 || off >= (if (exact) 10_000 else 4_000) || version != version(l.title)) return false
            val las = artists(l.artist)
            if (las.any { la -> by.any { sameArtist(it, la) } }) return true
            // The same name in other letters.
            val far = las.any { la -> by.any { !Script.comparable(it, la) } }
            if (far && las.any { la -> by.any { b -> !Script.comparable(b, la) && Script.sound(b).let { x -> val y = Script.sound(la); x.length > 2 && y.length > 2 && (x in y || y in x) } } }) return true
            return far && searched && off <= 3_000 && las.none { la -> by.any { Script.comparable(it, la) } }
        }
        for (k in titles) byTitle[k]?.firstOrNull { fits(it, exact = true) }?.let { return it }
        for (k in titles) { val s = Script.sound(k); if (s.length < 3) continue
            byTitle["~$s"]?.firstOrNull { l -> names(l.title).none { Script.comparable(it, k) } && fits(l, exact = false) }?.let { return it } }
        return null
    }
}
