package app.playa.importer

import app.playa.data.Limits
import app.playa.data.Secrets
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** A song as Spotify or Apple Music lists it. */
data class Song(val id: String, val title: String, val artist: String, val album: String?, val durationMs: Long)

/** What a site says about a playlist: songs to find ([songs]) or streams as they are ([tracks]). */
class Remote(val name: String, val art: String?, val total: Int, val songs: List<Song>? = null, val tracks: List<Track>? = null, val keyed: Boolean = false, val note: String? = null)

/**
 * Reads shared playlists from Spotify, Apple Music and YouTube. [key] gives the user's own keys
 * (see [Secrets]); without them Spotify and Apple Music are read from their public pages.
 */
class SharedSites(private val key: (String) -> String?) {

    /** Reads the playlist at [url] (a tidy address, see [SharedSync.tidy]) from its site. Blocking. */
    fun read(service: String, url: String): Remote = when (service) {
        "spotify" -> spotify(url)
        "apple" -> apple(url)
        else -> Online.playlist(url, 5000).let { Remote(it.name, it.art, it.tracks.size, tracks = it.tracks, keyed = true) }
    }

    private fun get(url: String, auth: String? = null, what: String, agent: String = NetGate.USER_AGENT): String {
        val b = Request.Builder().url(url).header("User-Agent", agent)
        if (auth != null) b.header("Authorization", auth)
        return NetGate.client.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code, what)
            Limits.text(r.body.byteStream(), Limits.WEB_PAGE, what)
        }
    }

    class HttpError(val code: Int, what: String) : java.io.IOException(
        when (code) { 401, 403 -> "$what refused (code $code)"; 404 -> "$what: not found. Is the playlist public?"; 429 -> "$what: too many requests, try again later"; else -> "$what answered $code" })

    // Spotify

    private fun spotify(url: String): Remote {
        val id = SharedSync.SPOTIFY.find(url)?.groupValues?.get(1) ?: error("Not a Spotify playlist link")
        val cid = key(Secrets.SPOTIFY_ID); val sec = key(Secrets.SPOTIFY_SECRET)
        if (cid != null && sec != null) {
            try { return spotifyApi(id, cid, sec) }
            catch (e: HttpError) {
                // Spotify keeps its own playlists from new apps (and its API changes): the public page still shows the first 100.
                if (e.code == 429) throw e
                return spotifyPage(id).let { Remote(it.name, it.art, it.total, it.songs, note = "Spotify didn't let your key read this playlist (code ${e.code}), so this is its public page") }
            }
        }
        return spotifyPage(id)
    }

    /** The embed page: the playlist's name, cover and first 100 songs, no account needed. */
    private fun spotifyPage(id: String): Remote {
        val html = get("https://open.spotify.com/embed/playlist/$id", what = "Spotify")
        val e = nextData(html)?.optJSONObject("props")?.optJSONObject("pageProps")?.optJSONObject("state")?.optJSONObject("data")?.optJSONObject("entity")
            ?: error("Spotify changed its page; Playa can't read it any more")
        val songs = parseSpotifyEmbed(e)
        var total = songs.size
        // The embed lists at most 100: the playlist's own page says how many there are (in its
        // preview tags, which Spotify gives plain clients rather than full browsers).
        if (songs.size >= 100) runCatching {
            Regex("""<meta name="music:song_count" content="(\d+)"""").find(get("https://open.spotify.com/playlist/$id", what = "Spotify", agent = "Mozilla/5.0"))?.groupValues?.get(1)?.toInt()
        }.getOrNull()?.let { total = maxOf(it, songs.size) }
        val art = e.optJSONObject("coverArt")?.optJSONArray("sources")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.maxByOrNull { it.optInt("width") } }?.optString("url")?.takeIf { it.startsWith("https://") }
        return Remote(e.optString("name").ifBlank { e.optString("title") }, art, total, songs)
    }

    private var spotifyToken: Pair<String, Long>? = null

    private fun spotifyApi(id: String, cid: String, sec: String): Remote {
        val token = spotifyToken?.takeIf { it.second > System.currentTimeMillis() + 60_000 }?.first ?: run {
            val basic = java.util.Base64.getEncoder().encodeToString("$cid:$sec".toByteArray())
            val req = Request.Builder().url("https://accounts.spotify.com/api/token").header("Authorization", "Basic $basic")
                .post(FormBody.Builder().add("grant_type", "client_credentials").build()).build()
            val o = NetGate.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException(if (r.code == 400 || r.code == 401) "Spotify didn't accept your key (Settings → Sync)" else "Spotify answered ${r.code}")
                JSONObject(Limits.text(r.body.byteStream(), Limits.WEB_PAGE, "Spotify"))
            }
            val t = o.getString("access_token")
            spotifyToken = t to System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000
            t
        }
        val auth = "Bearer $token"
        val head = JSONObject(get("https://api.spotify.com/v1/playlists/$id?fields=name,images(url,width),tracks(total)", auth, "Spotify"))
        val songs = mutableListOf<Song>()
        var next: String? = "https://api.spotify.com/v1/playlists/$id/tracks?limit=100&fields=next,items(track(id,name,duration_ms,artists(name),album(name)))"
        while (next != null && songs.size < MAX_SONGS) {
            val page = JSONObject(get(next, auth, "Spotify"))
            val items = page.optJSONArray("items") ?: error("Spotify's answer had no songs in it")
            for (i in 0 until items.length()) {
                val t = items.optJSONObject(i)?.optJSONObject("track") ?: continue
                val name = t.optString("name").takeIf { it.isNotBlank() } ?: continue
                val artists = t.optJSONArray("artists")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } } }.orEmpty()
                val sid = t.optString("id").takeIf { it.isNotBlank() && it != "null" } ?: "local:${name.hashCode()}"
                songs += Song(sid, name, artists.joinToString(", ").ifBlank { "Unknown artist" }, t.optJSONObject("album")?.optString("name")?.takeIf { it.isNotBlank() }, t.optLong("duration_ms"))
            }
            next = page.optString("next").takeIf { it.startsWith("https://api.spotify.com/") }
        }
        val art = head.optJSONArray("images")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.maxByOrNull { it.optInt("width") } }?.optString("url")?.takeIf { it.startsWith("https://") }
        return Remote(head.optString("name"), art, head.optJSONObject("tracks")?.optInt("total") ?: songs.size, songs, keyed = true)
    }

    // Apple Music

    private fun apple(url: String): Remote {
        val token = key(Secrets.APPLE_TOKEN)
        if (token != null) {
            val m = APPLE_ID.find(url)
            if (m != null) try { return appleApi(m.groupValues[1], m.groupValues[2], token) }
            catch (e: HttpError) {
                if (e.code == 401 || e.code == 403) throw java.io.IOException("Apple Music didn't accept your token (Settings → Sync)")
                if (e.code != 404) throw e
            }
        }
        val html = get(url, what = "Apple Music")
        val page = AppleMusicImport.parse(html)
        // The square cover from the page's data; the preview picture (a wide card) only if that's missing.
        val art = page.art ?: Regex("""<meta property="og:image" content="([^"]+)"""").find(html)?.groupValues?.get(1)?.takeIf { it.startsWith("https://") }
        // The page lists up to about 100, and says how many there are.
        return Remote(page.name, art, maxOf(page.trackCount, page.songs.size), page.songs.map { Song(it.id, it.title, it.artist, it.album, it.durationMs) })
    }

    private fun appleApi(storefront: String, id: String, token: String): Remote {
        val auth = "Bearer $token"
        val o = JSONObject(get("https://api.music.apple.com/v1/catalog/$storefront/playlists/$id", auth, "Apple Music"))
        val p = o.getJSONArray("data").getJSONObject(0)
        val attrs = p.optJSONObject("attributes") ?: JSONObject()
        val songs = mutableListOf<Song>()
        var tracks = p.optJSONObject("relationships")?.optJSONObject("tracks")
        while (tracks != null && songs.size < MAX_SONGS) {
            val data = tracks.optJSONArray("data") ?: JSONArray()
            for (i in 0 until data.length()) {
                val t = data.optJSONObject(i) ?: continue
                val a = t.optJSONObject("attributes") ?: continue
                val name = a.optString("name").takeIf { it.isNotBlank() } ?: continue
                songs += Song(t.optString("id").ifBlank { "$i:$name" }, name, a.optString("artistName").ifBlank { "Unknown artist" }, a.optString("albumName").takeIf { it.isNotBlank() }, a.optLong("durationInMillis"))
            }
            val next = tracks.optString("next").takeIf { it.startsWith("/v1/") } ?: break
            tracks = JSONObject(get("https://api.music.apple.com$next", auth, "Apple Music"))
        }
        val art = attrs.optJSONObject("artwork")?.optString("url")?.replace("{w}", "600")?.replace("{h}", "600")?.takeIf { it.startsWith("https://") }
        return Remote(attrs.optString("name"), art, songs.size, songs, keyed = true)
    }

    companion object {
        /**
         * Why [found] of [listed] songs (the site says there are [total]) can't be the playlist as it is
         * now, when Playa's copy has [had]; null if it can. A site that's having a bad day answers with an
         * empty page, and following that would empty the copy too.
         */
        fun doubt(listed: Int, total: Int, had: Int): String? = when {
            listed > 0 -> null
            total > 0 -> "The site says there are $total songs but listed none, so nothing was changed"
            had > 0 -> "The site listed no songs, so Playa kept the $had it had"
            else -> null
        }

        private const val MAX_SONGS = 5000
        private val APPLE_ID = Regex("""music\.apple\.com/([a-z]{2})/playlist/(?:[^/?#\s]+/)?(pl\.[A-Za-z0-9-]+)""")

        private fun nextData(html: String): JSONObject? =
            Regex("""<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.let { runCatching { JSONObject(it) }.getOrNull() }

        /** The songs in Spotify's embed data (its "entity"). */
        fun parseSpotifyEmbed(e: JSONObject): List<Song> {
            val list = e.optJSONArray("trackList") ?: error("Spotify changed its page; Playa can't read it any more")
            return (0 until list.length()).mapNotNull { i ->
                val t = list.optJSONObject(i) ?: return@mapNotNull null
                val title = t.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val id = t.optString("uri").substringAfterLast(':').ifBlank { "$i:$title" }
                Song(id, title, t.optString("subtitle").replace(' ', ' ').ifBlank { "Unknown artist" }, null, t.optLong("duration"))
            }
        }
    }
}
