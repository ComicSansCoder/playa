package app.playa.tagger

import app.playa.online.NetGate
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resumeWithException

/** The tags Playa writes. Null fields are left as they are in the file. */
data class TagSet(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    /** Full date as MusicBrainz gives it (YYYY, YYYY-MM or YYYY-MM-DD). */
    val date: String = "",
    val track: Int? = null,
    val trackTotal: Int? = null,
    val disc: Int? = null,
    val discTotal: Int? = null,
    val genre: String = "",
    val mbRecordingId: String? = null,
    val mbReleaseId: String? = null,
    val mbReleaseGroupId: String? = null,
    val mbArtistId: String? = null,
    val mbAlbumArtistId: String? = null,
    val coverUrl: String? = null,
    /** Picard's %_multiartist%: the release has tracks by different artists. */
    val multiArtist: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("ti", title).put("ar", artist).put("al", album).put("aa", albumArtist).put("da", date).put("tn", track).put("tt", trackTotal).put("dn", disc).put("dt", discTotal)
        .put("ge", genre).put("mr", mbRecordingId).put("ml", mbReleaseId).put("mg", mbReleaseGroupId).put("ma", mbArtistId).put("mb", mbAlbumArtistId).put("va", multiArtist)
    companion object {
        fun from(o: JSONObject): TagSet {
            fun s(k: String): String? = o.optString(k).ifEmpty { null }
            fun n(k: String): Int? = o.optInt(k).takeIf { it > 0 }
            return TagSet(o.optString("ti"), o.optString("ar"), o.optString("al"), o.optString("aa"), o.optString("da"), n("tn"), n("tt"), n("dn"), n("dt"), o.optString("ge"), s("mr"), s("ml"), s("mg"), s("ma"), s("mb"), multiArtist = o.optBoolean("va"))
        }
    }
}

/** A MusicBrainz match for one recording, already shaped as tags. */
data class RecordingMatch(val score: Int, val tags: TagSet, val lengthMs: Long, val releaseInfo: String)

/** A release (album) candidate. */
data class ReleaseMatch(
    val id: String, val title: String, val artist: String, val date: String, val country: String,
    val trackCount: Int, val format: String, val score: Int, val releaseGroupId: String?,
)

data class ReleaseTrack(val tags: TagSet, val lengthMs: Long)

/**
 * Minimal MusicBrainz web service client (https://musicbrainz.org/doc/MusicBrainz_API).
 * Keeps to their limit of one request started per second, but doesn't wait for one answer before
 * asking the next. Anything the user is waiting for goes ahead of work in the [Background], a
 * "busy" answer is asked again a second later, and answers are kept on the phone, so looking at
 * the same thing twice costs nothing.
 */
class MusicBrainz(private val dir: File? = null, private val contact: () -> String) {
    /** Put in a coroutine's context, its requests give way to any the user is waiting for. */
    object Background : AbstractCoroutineContextElement(Key)
    private object Key : CoroutineContext.Key<Background>

    private val lock = Mutex()
    private var next = 0L
    private val urgent = AtomicInteger()

    /** Waits for a turn: one request may start each second. */
    private suspend fun turn() {
        val background = currentCoroutineContext()[Key] != null
        if (!background) urgent.incrementAndGet()
        try {
            while (true) {
                if (background && urgent.get() > 0) { delay(150); continue }
                val wait = lock.withLock {
                    val now = System.nanoTime() / 1_000_000
                    if (now >= next) { next = now + 1000; 0L } else next - now
                }
                if (wait <= 0) return
                delay(wait)
            }
        } finally { if (!background) urgent.decrementAndGet() }
    }

    // The last few only: a release with many tracks takes megabytes once read. The rest are on disk.
    private val memory = object : LinkedHashMap<String, JSONObject>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, JSONObject>) = size > 5
    }
    private fun file(path: String) = dir?.let { File(it, path.hashCode().toUInt().toString(16) + "-" + path.length + ".json") }

    /** A kept answer: searches for a day, lookups by id for two weeks. */
    private fun kept(path: String): JSONObject? {
        synchronized(memory) { memory[path] }?.let { return it }
        val f = file(path)?.takeIf { it.exists() } ?: return null
        if (System.currentTimeMillis() - f.lastModified() > if ("query=" in path) DAY else 14 * DAY) return null
        return runCatching {
            val o = JSONObject(f.readText())
            // Two addresses can share a file name: the file says which one it is for.
            if (o.optString("_for") != path) null else o
        }.getOrNull()?.also { synchronized(memory) { memory[path] = it } }
    }

    private fun keep(path: String, o: JSONObject) {
        synchronized(memory) { memory[path] = o }
        val d = dir ?: return
        runCatching {
            d.mkdirs()
            val f = file(path)!!; val tmp = File(f.path + ".tmp" + Thread.currentThread().id)
            tmp.writeText(o.put("_for", path).toString()); tmp.renameTo(f)
            d.listFiles()?.takeIf { it.size > 400 }?.sortedBy { it.lastModified() }?.take(100)?.forEach { it.delete() }
        }
    }

    private suspend fun get(path: String, keep: Boolean = true): JSONObject = withContext(Dispatchers.IO) {
        if (keep) kept(path)?.let { return@withContext it }
        val ua = "Playa/1.4" + contact().let { if (it.isBlank()) "" else " ( $it )" }
        val req = okhttp3.Request.Builder().url("https://musicbrainz.org/ws/2/$path")
            .header("User-Agent", ua).header("Accept", "application/json").build()
        // 503 means "busy": quite common, and usually over by the next turn.
        for (attempt in 0..7) {
            NetGate.check()
            turn()
            val res = NetGate.client.newCall(req).answer().use { r ->
                when {
                    r.code == 503 && attempt < 7 -> null
                    r.code == 503 -> error("MusicBrainz is busy, try again in a minute")
                    !r.isSuccessful -> error("MusicBrainz said ${r.code}")
                    else -> JSONObject(r.body.string())
                }
            }
            if (app.playa.BuildConfig.DEBUG) android.util.Log.i("PlayaTime", "MusicBrainz ${if (res != null) "answered" else "busy"}: ${path.take(60)}")
            if (res != null) { if (keep) keep(path, res); return@withContext res }
        }
        error("MusicBrainz is busy, try again in a minute")
    }

    /** Any web-service path ("release-group?…&fmt=json"), within the one-a-second limit. [keep]: an answer already on the phone will do. */
    suspend fun json(path: String, keep: Boolean = true): JSONObject = get(path, keep)

    private fun q(field: String, v: String) =
        if (v.isBlank()) null else "$field:\"${v.replace("\\", "").replace("\"", "")}\""

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun credit(a: JSONArray?): String {
        if (a == null) return ""
        return buildString {
            for (i in 0 until a.length()) {
                val c = a.getJSONObject(i)
                append(c.optString("name").ifBlank { c.optJSONObject("artist")?.optString("name") ?: "" })
                append(c.optString("joinphrase"))
            }
        }
    }

    private fun firstArtistId(a: JSONArray?) = a?.optJSONObject(0)?.optJSONObject("artist")?.optString("id")?.ifBlank { null }

    suspend fun searchRecordings(title: String, artist: String, album: String): List<RecordingMatch> {
        val query = listOfNotNull(q("recording", title), q("artist", artist), q("release", album)).joinToString(" AND ")
        if (query.isBlank()) return emptyList()
        val json = get("recording?query=${enc(query)}&limit=15&fmt=json")
        val out = mutableListOf<RecordingMatch>()
        val recs = json.optJSONArray("recordings") ?: return out
        for (i in 0 until recs.length()) {
            val r = recs.getJSONObject(i)
            val artistCredit = r.optJSONArray("artist-credit")
            val releases = r.optJSONArray("releases")
            // One row per release the recording appears on (up to 30), as Picard does.
            val n = releases?.length()?.coerceAtMost(30) ?: 0
            for (j in 0 until n.coerceAtLeast(1)) {
                val rel = releases?.optJSONObject(j)
                val medium = rel?.optJSONArray("media")?.optJSONObject(0)
                val trackNo = medium?.optJSONArray("track")?.optJSONObject(0)?.optString("number")?.toIntOrNull()
                    ?: medium?.optInt("track-offset", -1)?.takeIf { it >= 0 }?.plus(1)
                val relCredit = rel?.optJSONArray("artist-credit")
                val rg = rel?.optJSONObject("release-group")
                val tags = TagSet(
                    title = r.optString("title"),
                    artist = credit(artistCredit),
                    album = rel?.optString("title") ?: "",
                    albumArtist = credit(relCredit).ifBlank { credit(artistCredit) },
                    date = rel?.optString("date")?.ifBlank { null } ?: r.optString("first-release-date"),
                    track = trackNo,
                    trackTotal = medium?.optInt("track-count")?.takeIf { it > 0 },
                    disc = medium?.optInt("position")?.takeIf { it > 0 },
                    mbRecordingId = r.optString("id"),
                    mbReleaseId = rel?.optString("id"),
                    mbReleaseGroupId = rg?.optString("id"),
                    mbArtistId = firstArtistId(artistCredit),
                    mbAlbumArtistId = firstArtistId(relCredit) ?: firstArtistId(artistCredit),
                    coverUrl = rel?.optString("id")?.let { "https://coverartarchive.org/release/$it/front-500" },
                    multiArtist = credit(relCredit).let { it.isNotBlank() && it != credit(artistCredit) },
                )
                val info = listOfNotNull(
                    rel?.optString("title"), rg?.optString("primary-type")?.ifBlank { null },
                    rel?.optString("date")?.ifBlank { null }, rel?.optString("country")?.ifBlank { null },
                ).joinToString(" · ")
                out += RecordingMatch(r.optInt("score"), tags, r.optLong("length"), info)
            }
        }
        return out
    }

    suspend fun searchReleases(album: String, artist: String, trackCount: Int?): List<ReleaseMatch> {
        val query = listOfNotNull(q("release", album), q("artist", artist)).joinToString(" AND ")
        if (query.isBlank()) return emptyList()
        val json = get("release?query=${enc(query)}&limit=20&fmt=json")
        val rels = json.optJSONArray("releases") ?: return emptyList()
        return (0 until rels.length()).map { i ->
            val r = rels.getJSONObject(i)
            val media = r.optJSONArray("media")
            val formats = (0 until (media?.length() ?: 0)).mapNotNull { media!!.optJSONObject(it)?.optString("format")?.ifBlank { null } }
            ReleaseMatch(
                id = r.optString("id"), title = r.optString("title"), artist = credit(r.optJSONArray("artist-credit")),
                date = r.optString("date"), country = r.optString("country"), trackCount = r.optInt("track-count"),
                format = formats.groupingBy { it }.eachCount().entries.joinToString(" + ") { (f, c) -> if (c > 1) "$c×$f" else f },
                score = r.optInt("score"), releaseGroupId = r.optJSONObject("release-group")?.optString("id"),
            )
        }.sortedByDescending { it.score + if (trackCount != null && it.trackCount == trackCount) 15 else 0 }
    }

    suspend fun releaseTracks(releaseId: String): List<ReleaseTrack> {
        val r = get("release/$releaseId?inc=recordings+artist-credits+release-groups+genres&fmt=json")
        val relCredit = r.optJSONArray("artist-credit")
        val rg = r.optJSONObject("release-group")
        val genre = (r.optJSONArray("genres") ?: rg?.optJSONArray("genres"))?.optJSONObject(0)?.optString("name") ?: ""
        val media = r.optJSONArray("media") ?: return emptyList()
        val out = mutableListOf<ReleaseTrack>()
        for (m in 0 until media.length()) {
            val medium = media.getJSONObject(m)
            val tracks = medium.optJSONArray("tracks") ?: continue
            for (t in 0 until tracks.length()) {
                val tr = tracks.getJSONObject(t)
                val rec = tr.optJSONObject("recording")
                val credit = tr.optJSONArray("artist-credit") ?: rec?.optJSONArray("artist-credit")
                out += ReleaseTrack(TagSet(
                    title = tr.optString("title"),
                    artist = credit(credit),
                    album = r.optString("title"),
                    albumArtist = credit(relCredit),
                    date = r.optString("date"),
                    track = tr.optString("number").toIntOrNull() ?: tr.optInt("position"), // vinyl sides ("A1") fall back to position
                    trackTotal = medium.optInt("track-count"),
                    disc = medium.optInt("position"),
                    discTotal = media.length(),
                    genre = genre.replaceFirstChar { it.uppercase() },
                    mbRecordingId = rec?.optString("id"),
                    mbReleaseId = releaseId,
                    mbReleaseGroupId = rg?.optString("id"),
                    mbArtistId = firstArtistId(credit),
                    mbAlbumArtistId = firstArtistId(relCredit),
                    coverUrl = "https://coverartarchive.org/release/$releaseId/front-500",
                ), tr.optLong("length", rec?.optLong("length") ?: 0))
            }
        }
        // Picard's _multiartist: any track credited differently from the release.
        val multi = out.any { it.tags.artist != out.first().tags.albumArtist }
        return if (multi) out.map { it.copy(tags = it.tags.copy(multiArtist = true)) } else out
    }

    /** Covers by release, as they're fetched: the preview, a second tap and the save all share one download. */
    private val covers = ConcurrentHashMap<String, Deferred<ByteArray?>>()
    private val fetching = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The front cover from the Cover Art Archive, falling back to the release group's. Null if there is none or it can't be had. */
    suspend fun cover(tags: TagSet): ByteArray? {
        val key = tags.mbReleaseId ?: tags.coverUrl ?: return null
        val got = covers.getOrPut(key) { fetching.async { fetchCover(tags) } }
        return try { got.await() } catch (e: CancellationException) { throw e } catch (e: Exception) { covers.remove(key, got); null }
    }

    /** Starts fetching the cover, so it's there by the time it's wanted. */
    fun prepareCover(tags: TagSet) { fetching.launch { cover(tags) } }

    private suspend fun fetchCover(tags: TagSet): ByteArray? {
        // Only a few are held: they're half a megabyte at most, and used within minutes.
        if (covers.size > 12) covers.keys.take(8).forEach { k -> if (covers[k]?.isCompleted == true) covers.remove(k) }
        val urls = listOfNotNull(tags.coverUrl, tags.mbReleaseGroupId?.let { "https://coverartarchive.org/release-group/$it/front-500" })
        var failed: Exception? = null
        for (u in urls) {
            try {
                val req = okhttp3.Request.Builder().url(u).header("User-Agent", "Playa/1.4").build()
                withTimeout(20_000) { NetGate.client.newCall(req).answer().use { r ->
                    if (r.isSuccessful) r.body.bytes() else { if (r.code != 404) failed = java.io.IOException("cover: ${r.code}"); null }
                } }?.let { return it }
            } catch (e: TimeoutCancellationException) { failed = java.io.IOException("cover timed out") } catch (e: java.io.IOException) { failed = e }
        }
        failed?.let { throw it }
        return null
    }

    companion object {
        private const val DAY = 24 * 3600_000L
        private val BRACKETS = Regex("\\(.*?\\)|\\[.*?]")
        private val NUMBER = Regex("^\\d{1,3}[ .\\-_]+")
        private val OTHER = Regex("[^\\p{L}\\p{N}]+")

        /** Runs the call; cancelling the coroutine (a newer search, a closed page) drops it at once. */
        suspend fun okhttp3.Call.answer(): okhttp3.Response = suspendCancellableCoroutine { c ->
            c.invokeOnCancellation { cancel() }
            enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) { if (c.isActive) c.resumeWithException(e) }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) { c.resume(response) { _, r, _ -> r.close() } }
            })
        }

        /** Similarity in 0..1, case- and punctuation-insensitive, used to match files to release tracks. */
        fun similarity(a: String, b: String): Double {
            val x = norm(a); val y = norm(b)
            if (x.isEmpty() || y.isEmpty()) return 0.0
            if (x == y) return 1.0
            val d = IntArray(y.length + 1) { it }
            for (i in 1..x.length) {
                var prev = d[0]; d[0] = i
                for (j in 1..y.length) {
                    val tmp = d[j]
                    d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (x[i - 1] == y[j - 1]) 0 else 1)
                    prev = tmp
                }
            }
            return 1.0 - d[y.length].toDouble() / maxOf(x.length, y.length)
        }

        private fun norm(s: String) = s.lowercase().replace(BRACKETS, " ").replace(NUMBER, "").replace(OTHER, " ").trim()
    }
}
