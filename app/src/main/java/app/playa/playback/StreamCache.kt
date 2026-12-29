package app.playa.playback

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.media3.common.util.UnstableApi
import app.playa.PlayaApp
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/** What the cache is made of, apart from Android so it can be tested. */
object CachePlan {
    /** The songs always wanted, by kind: how many of each (what's playing comes before all of them). */
    const val QUEUED = 15; const val LATEST_PLAYED = 10; const val STARRED = 25; const val MOST_PLAYED = 25; const val ADDED = 25

    data class Entry(val name: String, val size: Long, val used: Long)

    /**
     * Which cached songs go so that [room] more bytes fit under [limit]. Songs no longer wanted go
     * first, the longest unused before the rest; then wanted ones from the bottom of the list up,
     * but never one ranked above [rank] (the song the room is for). Null if it can't fit.
     */
    fun evict(have: List<Entry>, wanted: List<String>, limit: Long, room: Long = 0, rank: Int = -1): List<String>? {
        val at = wanted.withIndex().associate { it.value to it.index }
        var over = have.sumOf { it.size } + room - limit
        if (over <= 0) return emptyList()
        val order = have.filter { it.name !in at }.sortedBy { it.used } + have.filter { it.name in at }.sortedByDescending { at.getValue(it.name) }
        val out = mutableListOf<String>()
        for (e in order) {
            if (over <= 0) break
            if ((at[e.name] ?: Int.MAX_VALUE) <= rank) break
            out += e.name; over -= e.size
        }
        return if (over <= 0) out else null
    }

    /** Which bytes of a file have come, as they arrive in any order. */
    class Ranges {
        private val parts = java.util.TreeMap<Long, Long>()   // from → to (exclusive)
        fun add(from: Long, to: Long) {
            if (to <= from) return
            var a = from; var b = to
            parts.floorEntry(a)?.let { if (it.value >= a) { a = it.key; b = maxOf(b, it.value) } }
            while (true) { val e = parts.ceilingEntry(a) ?: break; if (e.key > b) break; b = maxOf(b, e.value); parts.remove(e.key) }
            parts[a] = b
        }
        fun covers(total: Long) = total > 0 && parts.size == 1 && parts.firstEntry().let { it.key == 0L && it.value >= total }
    }
}

/**
 * Streams kept on the phone, so they start at once, don't use data again and play without a
 * connection. What's played is kept as it plays; on Wi-Fi the songs most likely to be wanted next
 * are fetched ahead: what's coming in the queue, the last played, the last starred, the most
 * played and the last added to playlists. Never more than the size set in Settings. Files are in
 * Android's cache folder, which Android may empty when the phone is short of space.
 */
@UnstableApi
class StreamCache(private val app: PlayaApp, private val scope: CoroutineScope) {
    private val dir = File(app.cacheDir, "streams").apply { mkdirs() }
    private val limit get() = app.settings.cacheMb.value * 1024L * 1024L

    /** Names of the cached songs, and their size together. */
    data class State(val names: Set<String> = emptySet(), val bytes: Long = 0)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private fun name(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    private fun file(key: String) = File(dir, name(key))
    private fun entries() = dir.listFiles().orEmpty().filter { !it.name.endsWith(PART) }.map { CachePlan.Entry(it.name, it.length(), it.lastModified()) }
    private fun recount() { val e = entries(); _state.value = State(e.mapTo(HashSet()) { it.name }, e.sumOf { it.size }) }

    fun has(t: Track) = t.isOnline && name(t.key) in _state.value.names

    /** Whether [t] can play with nothing from the network: a file, a stream that's on the phone as one, or a cached stream. */
    fun offline(t: Track) = !t.isOnline || app.library.owned(t) != null || has(t)

    /** The cached file for [t], open for reading; null if it isn't cached. */
    fun open(t: Track): ParcelFileDescriptor? {
        if (!t.isOnline || limit == 0L) return null
        val f = file(t.key)
        return try { ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).also { f.setLastModified(System.currentTimeMillis()) } } catch (e: IOException) { null }
    }

    /** A cached file libVLC couldn't play is no use: it goes, and the song streams. */
    fun drop(t: Track) { if (file(t.key).delete()) recount() }

    // ---- Kept as it plays ----

    /** Takes the parts of a playing stream as they pass through [StreamRelay]; whole, it becomes a cached song. */
    inner class Tee(private val key: String) {
        private val part = File.createTempFile("tee", PART, dir)
        private var out: RandomAccessFile? = null
        private val got = CachePlan.Ranges()
        private var over = false

        @Synchronized fun write(at: Long, b: ByteArray, n: Int, total: Long) {
            if (over || total <= 0) return
            try {
                if (total > limit) return close()
                val f = out ?: RandomAccessFile(part, "rw").also { out = it }
                f.seek(at); f.write(b, 0, n); got.add(at, at + n)
                if (got.covers(total)) { f.setLength(total); f.close(); out = null; over = true; keep(key, part) }
            } catch (e: IOException) { close() }
        }
        /** The song was left before all of it came (or it's too big): what there is goes. */
        @Synchronized fun close() { over = true; runCatching { out?.close() }; out = null; part.delete() }
    }

    /** A tee for [t], or null if it's cached already or the cache is off. */
    fun tee(t: Track): Tee? = if (limit == 0L || file(t.key).exists()) null else runCatching { Tee(t.key) }.getOrNull()

    /** [part] is a whole song: makes room and files it. The song playing outranks everything else. */
    @Synchronized private fun keep(key: String, part: File, rank: Int = -1): Boolean {
        val n = name(key)
        val go = CachePlan.evict(entries().filter { it.name != n }, wanted, limit, part.length(), rank)
        if (go == null || limit == 0L) { part.delete(); return false }
        go.forEach { File(dir, it).delete() }
        val ok = part.renameTo(File(dir, n)); if (!ok) part.delete()
        recount(); return ok
    }

    // ---- Fetched ahead ----

    /** Names of the wanted songs, the most wanted first. */
    @Volatile private var wanted: List<String> = emptyList()
    /** Songs that couldn't be cached (removed, paid for, only in small pieces, too big), not tried again until Playa restarts. */
    private val no = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun plan(): List<Track> {
        val dao = app.db.dao()
        val (now, next) = withContext(Dispatchers.Main) {
            val q = app.player.queueTracks; val i = app.player.currentMediaItemIndex.coerceAtLeast(0)
            q.getOrNull(i) to q.drop(i + 1).filter { it.isOnline }.take(CachePlan.QUEUED)
        }
        // A song that's on the phone as a file needs no copy.
        fun List<Track>.first(n: Int) = asSequence().filter { app.library.owned(it) == null }.take(n).toList()
        return withContext(Dispatchers.IO) {
            (listOfNotNull(now?.takeIf { it.isOnline }) + next +
                dao.latestPlayedStreams(CachePlan.LATEST_PLAYED * 4).first(CachePlan.LATEST_PLAYED) +
                dao.latestStarredStreams(CachePlan.STARRED * 4).first(CachePlan.STARRED) +
                dao.mostPlayedStreams(CachePlan.MOST_PLAYED * 4).first(CachePlan.MOST_PLAYED) +
                dao.latestAddedStreams(CachePlan.ADDED * 4).first(CachePlan.ADDED)).distinctBy { it.key }
        }
    }

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch(Dispatchers.IO) {
            // Parts left from last time.
            dir.listFiles()?.filter { it.name.endsWith(PART) }?.forEach { it.delete() }
            recount()
            val dao = app.db.dao()
            combine(app.settings.cacheMb, app.network.unmetered, app.settings.offlineOnly, dao.starKeys(), combine(dao.playlists(), queue) { _, _ -> }) { mb, _, _, _, _ -> mb }
                // A few seconds after things settle, so skipping through a queue doesn't start it over and over.
                .debounce(8000)
                .collectLatest { mb -> if (mb == 0) clear() else runCatching { fill() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; android.util.Log.w("Playa", "cache", it) } }
        }
    }
    private val queue = MutableStateFlow(0)
    /** The queue, or what's playing, changed. */
    fun queueChanged() { queue.value++ }

    private suspend fun fill() {
        val list = plan()
        wanted = list.map { name(it.key) }
        // A smaller size set, or songs that grew the cache past it.
        synchronized(this) { CachePlan.evict(entries(), wanted, limit)?.let { go -> if (go.isNotEmpty()) { go.forEach { File(dir, it).delete() }; recount() } } }
        if (NetGate.offline || !app.network.unmetered.value) return
        if (System.currentTimeMillis() < restUntil) return
        list.forEachIndexed { rank, t ->
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // What's playing is kept by the playing itself.
            if (rank == 0 && withContext(Dispatchers.Main) { app.player.currentTrack?.key } == t.key) return@forEachIndexed
            if (t.key in no || file(t.key).exists()) return@forEachIndexed
            if (dir.usableSpace < SPARE) return
            // Slowly, so the site doesn't mind; what's about to play sooner than the rest.
            delay(if (rank <= SOON) GAP_SOON else GAP)
            // The song playing goes first: not while it's looked up or loading.
            while (withContext(Dispatchers.Main) { app.player.playWhenReady && app.player.playbackState == androidx.media3.common.Player.STATE_BUFFERING }) delay(1000)
            try {
                // A refusal is often only about that one address: once more with a new one.
                val ok = try { fetch(t, rank) } catch (e: RefusedException) { delay(GAP_SOON); fetch(t, rank) }
                if (!ok) no += t.key
                refused = 0
            } catch (e: RefusedException) {
                // This song not again for now; several in a row, and the site wants a rest from all of it.
                android.util.Log.w("Playa", "cache: the site answered ${e.code}"); no += t.key
                if (++refused >= 3) { refused = 0; restUntil = System.currentTimeMillis() + REST; return }
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                // No connection, or the site wants fewer requests: later. Anything else is about this song.
                if (e is IOException || e is org.schabi.newpipe.extractor.exceptions.ReCaptchaException) return
                no += t.key
            }
        }
    }

    /** The site won't serve more just now (YouTube, after many songs in a row). */
    private class RefusedException(val code: Int) : Exception()
    @Volatile private var restUntil = 0L
    /** Songs in a row the site refused. */
    private var refused = 0

    /** Downloads all of [t], a megabyte at a time (YouTube slows one long request down). False if it can't be kept. */
    private suspend fun fetch(t: Track, rank: Int): Boolean {
        val pick = withContext(Dispatchers.IO) { Online.resolveAudio(t.uri) }
        if (!pick.progressive) return false
        val part = File.createTempFile("get", PART, dir)
        try {
            var total = -1L; var pos = 0L
            RandomAccessFile(part, "rw").use { out ->
                while (total < 0 || pos < total) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // Off Wi-Fi part-way: this can wait.
                    if (!app.network.unmetered.value) throw IOException("not on Wi-Fi")
                    val req = Request.Builder().url(pick.url).header("User-Agent", NetGate.USER_AGENT).header("Range", "bytes=$pos-${pos + CHUNK - 1}").build()
                    NetGate.client.newCall(req).execute().use { r ->
                        if (r.code in REFUSALS) throw RefusedException(r.code)
                        if (r.code != 206) return false
                        val size = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: return false
                        if (total < 0) {
                            total = size
                            // One long mix shouldn't push out the songs it's ranked under, or fill the cache alone.
                            if (size > limit / 4 || CachePlan.evict(entries(), wanted, limit, size, rank) == null) return false
                        } else if (size != total) return false
                        val buf = ByteArray(64 * 1024)
                        val before = pos
                        r.body.byteStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; if (pos + n > total) return false; out.write(buf, 0, n); pos += n } }
                        // An answer with nothing in it would be asked for again for ever.
                        if (pos == before && pos < total) return false
                    }
                }
            }
            return keep(t.key, part, rank)
        } finally { part.delete() }
    }

    /** Empties the cache. */
    @Synchronized fun clear() { dir.listFiles()?.filter { !it.name.endsWith(PART) }?.forEach { it.delete() }; no.clear(); recount() }

    private companion object {
        const val PART = ".part"
        val REFUSALS = setOf(403, 429, 503)
        /** Pauses between songs fetched ahead (the first [SOON] in the queue, and the rest), and after a refusal. */
        const val SOON = 3; const val GAP_SOON = 1500L; const val GAP = 12_000L; const val REST = 15 * 60_000L
        const val CHUNK = 1L shl 20
        /** Fetching ahead stops when the phone has less than this left. */
        const val SPARE = 500L shl 20
    }
}
