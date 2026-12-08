package app.playa.importer

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import app.playa.data.Limits
import app.playa.data.LocalLibrary
import app.playa.data.MusicDao
import app.playa.data.Owned
import app.playa.data.Secrets
import app.playa.data.SharedList
import app.playa.data.SharedMatch
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import app.playa.online.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Shared playlists: playlists that live on Spotify, Apple Music or YouTube (Music), mirrored in
 * Playa and checked again when they're looked at. The copy follows the site exactly (songs come,
 * go and move with it). Spotify and Apple Music songs are matched to a file on the phone first,
 * otherwise found on YouTube Music; what was found is remembered, so a check only searches for
 * songs that are new. Without the user's own key, Spotify and Apple Music show the first 100
 * songs of a playlist (their public pages list no more).
 */
class SharedSync(
    private val ctx: Context,
    private val dao: MusicDao,
    private val library: LocalLibrary,
    secrets: Secrets,
    private val scope: CoroutineScope,
) {
    
    /** What a check changed. */
    data class Change(val added: Int, val removed: Int, val note: String? = null)

    private val sites = SharedSites { secrets.get(it) }

    private val _busy = MutableStateFlow<Set<Long>>(emptySet())
    /** Lists being checked right now. */
    val busy: StateFlow<Set<Long>> = _busy
    private val locks = ConcurrentHashMap<Long, Mutex>()

    fun artFile(id: Long) = File(ctx.filesDir, "shared/$id.png")

    /**
     * Adds the playlist at [link] (or finds it, if it's already here) and starts its first check.
     * Returns its id at once; the songs arrive when the check is done.
     */
    suspend fun add(link: String): Long {
        val (service, url) = tidy(link) ?: error("That isn't a Spotify, Apple Music or YouTube playlist link")
        dao.sharedListsOnce().firstOrNull { it.url == url }?.let { return it.id }
        val id = dao.insertShared(SharedList(url = url, service = service, name = serviceName(service) + " playlist"))
        scope.launch { runCatching { sync(id) } }
        return id
    }

    /**
     * Imports a Spotify playlist as one of your own playlists, once (it doesn't follow the site).
     * Without a key, only the first 100 songs; [named] applies the playlist prefix.
     */
    suspend fun importPlaylist(link: String, name: String, named: (String) -> String, progress: (Int, Int) -> Unit): ImportResult {
        if (NetGate.offline) error("Offline only is on")
        val (service, url) = tidy(link) ?: error("That isn't a playlist link")
        val remote = withContext(Dispatchers.IO) { sites.read(service, url) }
        val songs = remote.songs.orEmpty()
        if (songs.isEmpty()) error("That playlist lists no songs. Is it public?")
        val f = find(service, songs, retryMisses = true, progress = progress)
        if (f.tracks.isNotEmpty()) dao.createWith(named(name.ifBlank { remote.name }), f.tracks)
        val note = if (remote.total > songs.size) "First ${songs.size} of ${remote.total} songs" else null
        return ImportResult(if (f.tracks.isEmpty()) 0 else 1, f.tracks.size, f.missing, note)
    }

    suspend fun remove(id: Long) {
        dao.deleteShared(id)
        withContext(Dispatchers.IO) { artFile(id).delete() }
    }

    /** Checks every list not checked in the last [olderThanMs], one at a time. */
    fun refreshStale(olderThanMs: Long) = scope.launch {
        if (NetGate.offline) return@launch
        val now = System.currentTimeMillis()
        dao.sharedListsOnce().filter { now - it.checkedAt > olderThanMs }.forEach { runCatching { sync(it.id) } }
    }

    /**
     * Reads the playlist from its site and makes Playa's copy the same. Throws if the site can't be
     * read (the list keeps what it had, and says why). Null if offline or the list is gone.
     * [retryMisses] searches again for songs that weren't found before (a check the user asked for).
     */
    suspend fun sync(id: Long, retryMisses: Boolean = false): Change? {
        if (NetGate.offline) return null
        val lock = locks.getOrPut(id) { Mutex() }
        // Already being checked: wait for that check instead of starting another.
        if (lock.isLocked) { lock.withLock { }; return null }
        return lock.withLock {
            _busy.update { it + id }
            try {
                val list = dao.sharedList(id) ?: return@withLock null
                try {
                    val remote = withContext(Dispatchers.IO) { sites.read(list.service, list.url) }
                    val (tracks, labels, missing, failed) = if (remote.tracks != null) Found(remote.tracks.map { library.owned(it) ?: it }, null, emptyList(), 0)
                        else find(list.service, remote.songs.orEmpty(), retryMisses)
                    val note = listOfNotNull(remote.note, failed.takeIf { it > 0 }?.let {
                        "YouTube Music didn't answer for $it ${if (it == 1) "song" else "songs"}; ${if (it == 1) "it's" else "they're"} tried again at the next check."
                    }).joinToString(" ").ifEmpty { null }
                    val before = dao.sharedKeys(id).toSet()
                    val now = tracks.map { it.key }.toSet()
                    // New on the site, not songs that were there before and have only now been found.
                    val wasMissing = list.missing.lines().toSet()
                    val added = if (list.checkedAt == 0L) 0
                        else tracks.indices.filter { tracks[it].key !in before && (labels == null || labels[it] !in wasMissing) }.distinctBy { tracks[it].key }.size
                    val removed = if (list.checkedAt == 0L) 0 else (before - now).size
                    val art = remote.art ?: tracks.firstNotNullOfOrNull { it.artUri?.takeIf { a -> a.startsWith("http") } }
                    if (art != null && (art != list.art || !artFile(id).exists())) withContext(Dispatchers.IO) { runCatching { drawArt(id, art) } }
                    // The list may have been removed while it was being read.
                    if (dao.sharedList(id) == null) return@withLock null
                    dao.mirror(list.copy(
                        name = remote.name.ifBlank { list.name }, art = art, total = remote.total, listed = remote.songs?.size ?: tracks.size,
                        missing = missing.joinToString("\n"), checkedAt = System.currentTimeMillis(), fresh = list.fresh + added,
                        error = note, keyed = remote.keyed,
                    ), tracks)
                    Change(added, removed, note)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) {
                    dao.sharedList(id)?.let { dao.updateShared(it.copy(error = Online.explain(e))) }
                    throw e
                }
            } finally { _busy.update { it - id } }
        }
    }

    // ---------- Finding songs ----------

    /**
     * Each song as a file on the phone, or what it was found as before, or a YouTube Music search.
     * Searches that fail aren't remembered as not found, so the next check tries them again.
     */
    private suspend fun find(service: String, songs: List<Song>, retryMisses: Boolean, progress: ((Int, Int) -> Unit)? = null): Found = coroutineScope {
        val known = HashMap<String, SharedMatch>()
        songs.map { it.id }.distinct().chunked(500).forEach { ids -> dao.sharedMatches(service, ids).forEach { known[it.songId] = it } }
        val gate = Semaphore(4)
        val now = System.currentTimeMillis()
        val learned = java.util.Collections.synchronizedList(mutableListOf<SharedMatch>())
        val failed = java.util.concurrent.atomic.AtomicInteger()
        val done = java.util.concurrent.atomic.AtomicInteger()
        suspend fun one(s: Song): Track? {
            library.owned(probe(s))?.let { return it }
            val m = known[s.id]
            if (m != null) {
                if (m.trackKey != null) dao.track(m.trackKey)?.let { return it }
                // Not found a few days ago: don't search again yet.
                else if (!retryMisses && now - m.at < RETRY_MS) return null
            }
            val t = try { gate.withPermit { search(s) } } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                if (failed.getAndIncrement() == 0) android.util.Log.w("Playa", "Shared playlist search failed", e)
                return null
            }
            learned += SharedMatch(service, s.id, t?.key, now)
            return t
        }
        val found = songs.map { s ->
            async(Dispatchers.IO) { one(s).also { progress?.invoke(done.incrementAndGet(), songs.size) } }
        }.awaitAll()
        if (learned.isNotEmpty()) dao.putSharedMatches(learned.toList())
        val hit = songs.indices.filter { found[it] != null }
        Found(hit.map { found[it]!! }, hit.map { label(songs[it]) }, songs.indices.filter { found[it] == null }.map { label(songs[it]) }, failed.get())
    }

    private fun label(s: Song) = "${s.artist} – ${s.title}"

    /** What a check found: the tracks, the song each came from (as listed in "missing"), the songs not found, failed searches. */
    private data class Found(val tracks: List<Track>, val labels: List<String>?, val missing: List<String>, val failed: Int)

    private fun probe(s: Song) = Track("web:probe:${s.id}", "", s.title, s.artist, s.album, s.durationMs)

    /**
     * The best YouTube Music result that fits: same song by title and artist, or the top hit if its
     * length is right. Searches with every artist first, then with the first one alone (a search for
     * "Drake, Wizkid, Kyla One Dance" finds other songs). Null if nothing fits; throws if YouTube
     * Music can't be reached.
     */
    private fun search(s: Song): Track? {
        val want = mapOf(Owned.norm(s.title) to listOf(probe(s)))
        val lead = s.artist.split(LEAD).first().trim()
        var top: Track? = null
        for (q in listOf("${s.artist} ${s.title}", "$lead ${s.title}").distinct()) {
            val results = lookup(q).take(6)
            results.firstOrNull { Owned.match(it, want) != null }?.let { return it.copy(album = it.album ?: s.album) }
            if (top == null) top = results.firstOrNull()
        }
        return top?.takeIf { s.durationMs > 0 && it.durationMs > 0 && abs(it.durationMs - s.durationMs) <= 4000 }
    }

    /** A YouTube Music search, tried twice: it fails now and then when many run at once. */
    private fun lookup(q: String): List<Track> =
        try { Online.search(q, Source.YT_MUSIC) } catch (e: Exception) { Thread.sleep(1500); Online.search(q, Source.YT_MUSIC) }

    /** Fetches [url] and keeps it as the list's picture: its own colours, dithered. */
    private fun drawArt(id: Long, url: String) {
        val bytes = NetGate.client.newCall(Request.Builder().url(url).header("User-Agent", NetGate.USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) return
            val out = java.io.ByteArrayOutputStream()
            Limits.copy(r.body.byteStream(), out, 8L shl 20, "The cover")
            out.toByteArray()
        }
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        val pic = app.playa.ui.PaletteDither.picture(src)
        val f = artFile(id); f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { pic.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }

    companion object {
        private const val RETRY_MS = 3L * 24 * 3600_000
        private val LEAD = Regex(""",\s*| & | x | feat\.? | with """)
        internal val SPOTIFY = Regex("""(?:open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?(?:embed/)?playlist/|spotify:playlist:)([A-Za-z0-9]{22})""")
        private val YOUTUBE = Regex("""https?://(?:www\.|m\.|music\.)?youtube\.com/[^\s"'<>]*?[?&]list=([A-Za-z0-9_-]+)""")

        fun serviceName(s: String) = when (s) { "spotify" -> "Spotify"; "apple" -> "Apple Music"; else -> "YouTube" }

        /** The service and tidy address of the first playlist link in [text], or null. */
        fun tidy(text: String): Pair<String, String>? {
            SPOTIFY.find(text)?.let { return "spotify" to "https://open.spotify.com/playlist/${it.groupValues[1]}" }
            AppleMusicImport.linkIn(text)?.let { return "apple" to it.substringBefore('#') }
            YOUTUBE.find(text)?.let { m ->
                val music = "music.youtube.com" in m.value
                return "youtube" to (if (music) "https://music.youtube.com/playlist?list=" else "https://www.youtube.com/playlist?list=") + m.groupValues[1]
            }
            return null
        }
    }
}
