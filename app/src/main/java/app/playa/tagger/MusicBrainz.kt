package app.playa.tagger

import app.playa.online.NetGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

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
)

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
 * Keeps to their limit of one request per second.
 */
class MusicBrainz(private val contact: () -> String) {
    private val lock = Mutex()
    private var last = 0L

    private suspend fun get(path: String): JSONObject = lock.withLock {
        val wait = last + 1100 - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        try { withContext(Dispatchers.IO) {
            val ua = "Playa/0.1" + contact().let { if (it.isBlank()) "" else " ( $it )" }
            val req = okhttp3.Request.Builder().url("https://musicbrainz.org/ws/2/$path")
                .header("User-Agent", ua).header("Accept", "application/json").build()
            // 503 means "slow down": back off and retry a few times, as Picard does.
            var attempt = 0
            while (true) {
                val res = NetGate.client.newCall(req).execute().use { r ->
                    when {
                        r.code == 503 && attempt < 3 -> null
                        r.code == 503 -> error("MusicBrainz is busy, try again in a minute")
                        !r.isSuccessful -> error("MusicBrainz said ${r.code}")
                        else -> JSONObject(r.body.string())
                    }
                }
                if (res != null) return@withContext res
                Thread.sleep(1500L shl attempt++)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        } } finally { last = System.currentTimeMillis() }
    }

    /** Any web-service path ("release-group?…&fmt=json"), within the one-a-second limit. */
    suspend fun json(path: String): JSONObject = get(path)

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

    /** Downloads the front cover from the Cover Art Archive, falling back to the release group's. */
    fun cover(tags: TagSet): ByteArray? {
        val urls = listOfNotNull(tags.coverUrl, tags.mbReleaseGroupId?.let { "https://coverartarchive.org/release-group/$it/front-500" })
        for (u in urls) {
            val req = okhttp3.Request.Builder().url(u).header("User-Agent", "Playa/0.1").build()
            NetGate.client.newCall(req).execute().use { r -> if (r.isSuccessful) return r.body.bytes() }
        }
        return null
    }

    companion object {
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

        private fun norm(s: String) = s.lowercase()
            .replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
            .replace(Regex("^\\d{1,3}[ .\\-_]+"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    }
}
