package app.playa.lyrics

import android.content.Context
import android.net.Uri
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.tagger.TagWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import kotlin.math.abs

/** One timed line of synced lyrics. */
data class Line(val ms: Long, val text: String)

/**
 * Lyrics for a track. [lines] are time-synced (LRC); [plain] is the untimed text.
 * [fromFile] means they came from the track's own tags, so there's nothing to embed.
 */
data class Lyrics(val lines: List<Line>, val plain: String?, val instrumental: Boolean, val fromFile: Boolean, val source: String) {
    val synced get() = lines.isNotEmpty()
    val hasText get() = !instrumental && (synced || !plain.isNullOrBlank())
    /** What gets written into a file's tag: the LRC text if timed, else the plain text. */
    fun forTag(): String = if (synced) lines.joinToString("\n") { "[%02d:%05.2f]%s".format(it.ms / 60000, (it.ms % 60000) / 1000.0, it.text) } else plain.orEmpty()
}

/**
 * Finds lyrics: first in the file's own tags, then on LRCLIB (lrclib.net, free and open).
 * LRCLIB answers are cached on the phone, including "instrumental"; "none" is asked again after
 * a week. Nothing is looked up in offline-only mode. Streams' names are tidied first: YouTube's
 * "Artist - Topic" channels and titles like "Artist - Song (Official Video)".
 */
class LyricsFinder(private val ctx: Context, private val tags: TagWriter, private val site: String = "https://lrclib.net") {
    private val dir = File(ctx.cacheDir, "lyrics").apply { mkdirs() }

    suspend fun find(t: Track): Lyrics? = withContext(Dispatchers.IO) {
        if (!t.isOnline) runCatching { tags.readLyrics(Uri.parse(t.uri)) }.getOrNull()?.let { return@withContext parse(it, fromFile = true, source = "the file") }
        val f = File(dir, "v2-" + t.key.hashCode().toUInt().toString(16) + "-" + t.key.length + ".json")
        val cached = runCatching { JSONObject(f.readText()) }.getOrNull()
            ?.takeUnless { it.optBoolean("none") && System.currentTimeMillis() - f.lastModified() > 7 * 86_400_000L }
        val json = cached ?: run {
            if (NetGate.offline) return@withContext null
            val got = runCatching { lrclib(t) }.getOrElse { return@withContext null } ?: JSONObject().put("none", true)
            runCatching { f.writeText(got.toString()) }
            got
        }
        if (json.optBoolean("none")) return@withContext null
        val synced = json.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" }
        val plain = json.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" }
        Lyrics(synced?.let(::parseLrc).orEmpty(), plain, json.optBoolean("instrumental"), fromFile = false, source = "LRCLIB")
    }

    private fun get(url: String): String? {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Playa/0.3 (personal music player)").build()
        return NetGate.client.newCall(req).execute().use {
            when {
                it.isSuccessful -> app.playa.data.Limits.text(it.body.byteStream(), app.playa.data.Limits.WEB_PAGE, "LRCLIB's answer")
                it.code == 404 -> null
                // The site is having trouble: not the same as "no lyrics", which is remembered for a week.
                else -> throw java.io.IOException("LRCLIB answered ${it.code}")
            }
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Exact match on artist, title, album and length first; then the closest search result. */
    private fun lrclib(t: Track): JSONObject? {
        val artist = t.artist.takeUnless { it == "Unknown artist" }.orEmpty()
        val secs = t.durationMs / 1000
        if (artist.isNotBlank() && secs > 0) {
            val q = "artist_name=${enc(artist)}&track_name=${enc(t.title)}" + (t.album?.let { "&album_name=${enc(it)}" } ?: "") + "&duration=$secs"
            get("$site/api/get?$q")?.let { return JSONObject(it) }
        }
        val q = "track_name=${enc(t.title)}" + if (artist.isNotBlank()) "&artist_name=${enc(artist)}" else ""
        val arr = JSONArray(get("$site/api/search?$q") ?: return null)
        val all = (0 until arr.length()).map { arr.getJSONObject(it) }
        // Same length within 4 seconds, preferring timed lyrics.
        return all.filter { secs <= 0 || abs(it.optDouble("duration", 0.0) - secs) <= 4 }
            .sortedByDescending { if (it.optString("syncedLyrics").isNotBlank() && it.optString("syncedLyrics") != "null") 1 else 0 }
            .firstOrNull()
    }

    companion object {
        private val TOPIC = Regex("(?i)\\s*-\\s*topic$|vevo$")
        private val DECOR = Regex("""(?i)\s*[(\[][^)\]]*(official|video|audio|lyric|visuali[sz]er|music video|hd|hq|4k|remaster(ed)?|explicit)[^)\]]*[)\]]""")
        private val FEAT = Regex("""(?i)\s+[(\[]?(feat|ft)\.?\s[^)\]]*[)\]]?""")

        /** A stream's artist and title as LRCLIB has them: no "- Topic", no "(Official Video)", "Artist - Song" split. */
        fun tidy(artist0: String, title0: String): Pair<String, String> {
            var artist = artist0.replace(TOPIC, "").trim()
            var title = title0.replace(DECOR, "").replace(FEAT, "").trim()
            val parts = title.split(" - ", " – ", " — ", limit = 2)
            if (parts.size == 2) {
                val lead = parts[0].trim()
                if (artist.isBlank() || lead.equals(artist, true) || lead.lowercase().startsWith(artist.lowercase()) || artist.lowercase().startsWith(lead.lowercase())) {
                    if (artist.isBlank()) artist = lead
                    title = parts[1].trim()
                }
            }
            return artist to title.trim('"', ' ')
        }

        private val STAMP = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")

        /** Reads LRC ("[01:02.34]words"); lines may carry several stamps. */
        fun parseLrc(text: String): List<Line> = text.lines().flatMap { raw ->
            val stamps = STAMP.findAll(raw).toList()
            if (stamps.isEmpty()) return@flatMap emptyList()
            val words = raw.substring(stamps.last().range.last + 1).trim()
            stamps.map { m ->
                val frac = m.groupValues[3]
                val ms = when (frac.length) { 0 -> 0; 1 -> frac.toInt() * 100; 2 -> frac.toInt() * 10; else -> frac.take(3).toInt() }
                Line(m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toLong() * 1000 + ms, words)
            }
        }.sortedBy { it.ms }

        /** Tag text may be LRC or plain. */
        fun parse(text: String, fromFile: Boolean, source: String): Lyrics {
            val lines = parseLrc(text)
            return Lyrics(lines, if (lines.isEmpty()) text.trim() else null, instrumental = false, fromFile = fromFile, source = source)
        }
    }
}
