package app.playa.importer

import app.playa.data.LocalLibrary
import app.playa.data.MusicDao
import app.playa.data.Owned
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import app.playa.online.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Imports a public Apple Music playlist from its share link (music.apple.com/…/playlist/…).
 * The public web page lists each song's title, artists, album and length. Each song is matched
 * to a file on the phone first, otherwise found on YouTube Music; songs found nowhere are reported.
 * No Apple account is needed or used. The web page shows up to about 100 songs of a long playlist.
 */
class AppleMusicImport(private val dao: MusicDao, private val library: LocalLibrary) {
    /** Applies the user's playlist prefix (set by the app). */
    var named: (String) -> String = { it }

    data class Song(val id: String, val title: String, val artist: String, val album: String?, val durationMs: Long)
    /** [art]: the playlist's square cover; [trackCount]: how many songs it has (the page lists up to about 100). */
    data class Page(val name: String, val songs: List<Song>, val art: String? = null, val trackCount: Int = 0)

    suspend fun import(link: String, name0: String, progress: (Int, Int) -> Unit): ImportResult = coroutineScope {
        if (NetGate.offline) error("Offline only is on; the playlist page can't be read")
        val page = withContext(Dispatchers.IO) { fetch(link) }
        if (page.songs.isEmpty()) error("That page lists no songs. Is the playlist shared publicly?")
        val done = AtomicInteger()
        val gate = Semaphore(4)
        val found = page.songs.map { s ->
            async(Dispatchers.IO) {
                val t = gate.withPermit { find(s) }
                progress(done.incrementAndGet(), page.songs.size)
                s to t
            }
        }.awaitAll()
        val tracks = found.mapNotNull { it.second }
        if (tracks.isNotEmpty()) dao.createWith(named(name0.ifBlank { page.name }), tracks)
        ImportResult(if (tracks.isEmpty()) 0 else 1, tracks.size,
            found.filter { it.second == null }.map { "${it.first.artist} – ${it.first.title}" })
    }

    /** Your own copy if you have it; otherwise the best YouTube Music result that fits. */
    private fun find(s: Song): Track? {
        // A "web:" key: LocalLibrary.owned only looks for files matching online tracks.
        val probe = Track("web:am:${s.id}", "", s.title, s.artist, s.album, s.durationMs)
        library.owned(probe)?.let { return it }
        val results = runCatching { Online.search("${s.artist} ${s.title}", Source.YT_MUSIC) }.getOrElse { return null }.take(6)
        val want = mapOf(Owned.norm(s.title) to listOf(probe))
        results.firstOrNull { Owned.match(it, want) != null }?.let { return it }
        // Titles can differ ("Remastered", other spelling): accept the top hit if the length is right.
        return results.firstOrNull()?.takeIf { s.durationMs > 0 && it.durationMs > 0 && abs(it.durationMs - s.durationMs) <= 4000 }
    }

    private fun fetch(link: String): Page {
        val req = Request.Builder().url(link.trim()).header("User-Agent", NetGate.USER_AGENT).build()
        val html = NetGate.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error(if (r.code == 404) "Apple Music says that playlist doesn't exist (or isn't public)" else "Apple Music answered ${r.code}")
            app.playa.data.Limits.text(r.body.byteStream(), app.playa.data.Limits.WEB_PAGE, "That page")
        }
        return parse(html)
    }

    companion object {
        private val LINK = Regex("""https?://(?:embed\.)?music\.apple\.com/[^\s"'<>]*/playlist/[^\s"'<>]+""")

        /** The first Apple Music playlist link in [text], if any. */
        fun linkIn(text: String): String? = LINK.find(text)?.value?.trimEnd(',', '.', ')', ']', ';')

        /** Reads the playlist from the page's embedded data (the "serialized-server-data" script). */
        fun parse(html: String): Page {
            val json = Regex("""<script[^>]*id="serialized-server-data"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
                ?: error("Apple Music changed its page; Playa can't read it any more")
            val root = JSONObject(json)
            val data = root.getJSONArray("data").getJSONObject(0).getJSONObject("data")
            val sections = data.getJSONArray("sections")
            var name = data.optJSONObject("seoData")?.optString("pageTitle")?.substringBefore(" - Playlist")?.trim().orEmpty()
            var art: String? = null
            var count = 0
            val songs = mutableListOf<Song>()
            for (i in 0 until sections.length()) {
                val sec = sections.getJSONObject(i)
                val items = sec.optJSONArray("items") ?: continue
                when (sec.optString("itemKind")) {
                    "containerDetailHeaderLockup" -> items.optJSONObject(0)?.let { h ->
                        h.optString("title").takeIf { it.isNotBlank() }?.let { name = it }
                        count = h.optInt("trackCount")
                        art = h.optJSONObject("artwork")?.optJSONObject("dictionary")?.optString("url")
                            ?.replace("{w}", "600")?.replace("{h}", "600")?.replace("{f}", "jpg")?.takeIf { it.startsWith("https://") }
                    }
                    "trackLockup" -> for (j in 0 until items.length()) {
                        val it = items.getJSONObject(j)
                        val title = it.optString("title").takeIf { t -> t.isNotBlank() } ?: continue
                        val artist = titles(it.optJSONArray("subtitleLinks")).joinToString(", ")
                        val album = titles(it.optJSONArray("tertiaryLinks")).firstOrNull()
                        val id = it.optJSONObject("contentDescriptor")?.optJSONObject("identifiers")?.optString("storeAdamID")?.takeIf { s -> s.isNotBlank() } ?: "$j"
                        songs += Song(id, title, artist.ifBlank { "Unknown artist" }, album, it.optLong("duration", 0))
                    }
                }
            }
            return Page(name.ifBlank { "Apple Music" }, songs, art, count)
        }

        private fun titles(a: JSONArray?): List<String> =
            if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("title")?.takeIf { t -> t.isNotBlank() } }
    }
}
