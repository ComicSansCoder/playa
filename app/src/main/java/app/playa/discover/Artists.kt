package app.playa.discover

import android.content.Context
import android.net.Uri
import app.playa.data.LocalLibrary
import app.playa.data.Track
import app.playa.online.Online
import app.playa.online.Source
import app.playa.tagger.MusicBrainz
import app.playa.tagger.TagWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * A release by an artist: a MusicBrainz release group ([id]), or, for artists MusicBrainz doesn't
 * know, an album found on YouTube Music ([url] set, [id] "yt:…"). [date] is "YYYY", "YYYY-MM" or
 * "YYYY-MM-DD" (empty if unknown).
 */
data class Release(val id: String, val title: String, val artist: String, val type: String, val date: String, val url: String? = null) {
    val year get() = date.take(4).toIntOrNull() ?: 0
}

/** Someone connected to an artist, and how ("member", "featured", "also on Warp"). */
data class Link(val name: String, val why: String)

/** What Playa knows about an artist from outside the library. */
data class ArtistInfo(val mbid: String?, val discography: List<Release>, val similar: List<String>, val appearsWith: List<Link>, val at: Long = System.currentTimeMillis())

/**
 * Looks artists up: their MusicBrainz id (from the tags in your files where possible), their
 * releases, similar artists (ListenBrainz) and who they appear with (MusicBrainz). Only artist
 * names and ids are sent. Answers are kept on the phone for a week.
 */
class Artists(ctx: Context, private val mb: MusicBrainz, private val tags: TagWriter, private val library: LocalLibrary) {
    private val dir = File(ctx.filesDir, "artists").apply { mkdirs() }
    private val mem = ConcurrentHashMap<String, ArtistInfo>()
    private val ids = ConcurrentHashMap<String, String>()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun file(name: String) = File(dir, name.lowercase().hashCode().toUInt().toString(16) + ".json")

    /** Cached answer for [name] (null if never looked up or older than a week). */
    fun cached(name: String): ArtistInfo? = (mem[name.lowercase()] ?: load(name)?.also { mem[name.lowercase()] = it })
        ?.takeIf { System.currentTimeMillis() - it.at < WEEK }

    suspend fun info(name: String, refresh: Boolean = false): ArtistInfo {
        if (!refresh) cached(name)?.let { return it }
        val id = mbidFor(name)
        val disc = if (id != null) runCatching { discography(id, name) }.getOrDefault(emptyList()) else emptyList()
        val discography = disc.ifEmpty { runCatching { fromYouTube(name) }.getOrDefault(emptyList()) }
        val similar = if (id != null) runCatching { similar(id) }.getOrDefault(emptyList()) else emptyList()
        val appears = (featured(name) + (if (id != null) runCatching { relations(id) }.getOrDefault(emptyList()) + runCatching { labelmates(id, name) }.getOrDefault(emptyList()) else emptyList()))
            .distinctBy { it.name.lowercase() }.filterNot { it.name.equals(name, true) }
        return ArtistInfo(id, discography, similar, appears).also { mem[name.lowercase()] = it; save(name, it) }
    }

    /** The artist's MusicBrainz id: from the tags of one of your files by them, else a MusicBrainz search (exact name only). */
    suspend fun mbidFor(name: String, search: Boolean = true): String? {
        ids[name.lowercase()]?.let { return it.ifEmpty { null } }
        val fromTags = withContext(Dispatchers.IO) {
            val songs = library.library.value.songs
            val mine = library.library.value.albums.filter { it.artist.equals(name, true) }.flatMap { it.tracks.take(1) } +
                songs.filter { it.artist.equals(name, true) }.take(2)
            mine.take(3).firstNotNullOfOrNull { t ->
                runCatching { tags.read(Uri.parse(t.uri)).tags }.getOrNull()?.let { g ->
                    when {
                        g.albumArtist.equals(name, true) -> g.mbAlbumArtistId
                        g.artist.equals(name, true) -> g.mbArtistId
                        else -> null
                    }
                }?.ifBlank { null }
            }
        }
        if (fromTags != null || !search) { if (fromTags != null) ids[name.lowercase()] = fromTags; return fromTags }
        val found = runCatching {
            val a = mb.json("artist?query=${enc("artist:\"${name.replace("\"", "")}\"")}&limit=5&fmt=json").optJSONArray("artists") ?: JSONArray()
            (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optInt("score") >= 90 && MusicBrainz.similarity(it.optString("name"), name) >= 0.95 }?.optString("id")
        }.getOrNull()
        ids[name.lowercase()] = found ?: ""
        return found
    }

    /** Albums, EPs and singles (no compilations, live albums or remixes), newest first. */
    private suspend fun discography(id: String, name: String): List<Release> {
        val a = mb.json("release-group?artist=$id&limit=100&fmt=json").optJSONArray("release-groups") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { rg ->
            rg.optString("primary-type") in KEPT && (rg.optJSONArray("secondary-types")?.length() ?: 0) == 0
        }.map { rg -> Release(rg.getString("id"), rg.optString("title"), name, rg.optString("primary-type"), rg.optString("first-release-date")) }
            .sortedByDescending { it.date }
    }

    /** For artists MusicBrainz lacks: their albums on YouTube Music (no dates there). */
    private suspend fun fromYouTube(name: String): List<Release> = withContext(Dispatchers.IO) {
        Online.searchAlbums(name, Source.YT_MUSIC).filter { MusicBrainz.similarity(it.artist, name) >= 0.8 }
            .map { Release("yt:${it.url}", it.name, name, "Album", "", it.url) }
    }

    /**
     * Similar artists (ListenBrainz), closest first: from the week's cache when there is one,
     * else just this one lookup (not the artist's whole page).
     */
    suspend fun similarTo(name: String): List<String> {
        cached(name)?.let { return it.similar }
        val id = mbidFor(name) ?: return emptyList()
        return runCatching { similar(id) }.getOrDefault(emptyList())
    }

    /** The artist's genres on MusicBrainz, most voted first. */
    suspend fun genresOf(name: String): List<String> {
        val id = mbidFor(name) ?: return emptyList()
        val g = runCatching { mb.json("artist/$id?inc=genres&fmt=json").optJSONArray("genres") }.getOrNull() ?: return emptyList()
        return (0 until g.length()).map { g.getJSONObject(it) }.sortedByDescending { it.optInt("count") }.map { it.optString("name") }.filter { it.isNotBlank() }
    }

    private suspend fun similar(id: String): List<String> = withContext(Dispatchers.IO) {
        val url = "https://labs.api.listenbrainz.org/similar-artists/json?artist_mbids=$id&algorithm=$LB_ALGORITHM"
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Playa/0.8").build()
        val body = app.playa.online.NetGate.client.newCall(req).execute().use { if (it.isSuccessful) it.body.string() else "[]" }
        val arr = runCatching { JSONArray(body) }.getOrElse { JSONObject(body).optJSONArray("payload") ?: JSONArray() }
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.ifBlank { null } }.take(20)
    }

    /** Band members, bands they're in, collaborations. */
    private suspend fun relations(id: String): List<Link> {
        val rels = mb.json("artist/$id?inc=artist-rels&fmt=json").optJSONArray("relations") ?: return emptyList()
        return (0 until rels.length()).map { rels.getJSONObject(it) }.mapNotNull { r ->
            val other = r.optJSONObject("artist")?.optString("name")?.ifBlank { null } ?: return@mapNotNull null
            val back = r.optString("direction") == "backward"
            val why = when (r.optString("type")) {
                "member of band" -> if (back) "member" else "band"
                "collaboration" -> "collaboration"
                "is person" -> "also known as"
                "supporting musician", "vocal supporting musician", "instrumental supporting musician" -> if (back) "plays with them" else "played with"
                "teacher" -> if (back) "student" else "teacher"
                "subgroup" -> "related group"
                else -> null
            } ?: return@mapNotNull null
            Link(other, why)
        }.take(15)
    }

    /** Others on the label this artist releases on most. */
    private suspend fun labelmates(id: String, name: String): List<Link> {
        val rels = mb.json("release?artist=$id&inc=labels&limit=50&fmt=json").optJSONArray("releases") ?: return emptyList()
        val labels = (0 until rels.length()).flatMap { i ->
            val li = rels.getJSONObject(i).optJSONArray("label-info") ?: JSONArray()
            (0 until li.length()).mapNotNull { li.optJSONObject(it)?.optJSONObject("label") }
        }.filterNot { it.optString("name").lowercase() in setOf("[no label]", "not on label", "self-released", "") }
        val top = labels.groupBy { it.optString("id") }.maxByOrNull { it.value.size }?.value?.first() ?: return emptyList()
        val label = top.optString("name")
        val others = mb.json("release?label=${top.optString("id")}&inc=artist-credits&limit=80&fmt=json").optJSONArray("releases") ?: return emptyList()
        return (0 until others.length()).mapNotNull { i ->
            others.getJSONObject(i).optJSONArray("artist-credit")?.optJSONObject(0)?.optString("name")
        }.filterNot { it.equals(name, true) || it.equals("Various Artists", true) }.groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(10).map { Link(it.key, "also on $label") }
    }

    /** Who they're featured with in your own files ("A feat. B", "A & B"). */
    private fun featured(name: String): List<Link> {
        val n = name.lowercase()
        val split = Regex("""\s*(?:,|&|\bx\b|\bwith\b|\bfeat\.?|\bft\.?|\bfeaturing\b|\bvs\.?)\s*""", RegexOption.IGNORE_CASE)
        return library.library.value.songs.asSequence().map { it.artist }.filter { n in it.lowercase() && !it.equals(name, true) }
            .flatMap { it.split(split).map(String::trim) }.filter { it.length > 1 && !it.equals(name, true) && n !in it.lowercase() }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(10).map { Link(it.key, "featured") }.toList()
    }

    private fun save(name: String, i: ArtistInfo) = runCatching {
        val o = JSONObject().put("mbid", i.mbid ?: "").put("at", i.at)
            .put("disc", JSONArray(i.discography.map { JSONObject().put("id", it.id).put("t", it.title).put("a", it.artist).put("ty", it.type).put("d", it.date).put("u", it.url ?: "") }))
            .put("sim", JSONArray(i.similar))
            .put("app", JSONArray(i.appearsWith.map { JSONObject().put("n", it.name).put("w", it.why) }))
        file(name).writeText(o.toString())
    }

    private fun load(name: String): ArtistInfo? = runCatching {
        val o = JSONObject(file(name).readText())
        val d = o.getJSONArray("disc"); val s = o.getJSONArray("sim"); val ap = o.getJSONArray("app")
        ArtistInfo(o.optString("mbid").ifEmpty { null },
            (0 until d.length()).map { d.getJSONObject(it).let { r -> Release(r.getString("id"), r.getString("t"), r.getString("a"), r.getString("ty"), r.getString("d"), r.optString("u").ifEmpty { null }) } },
            (0 until s.length()).map { s.getString(it) },
            (0 until ap.length()).map { ap.getJSONObject(it).let { l -> Link(l.getString("n"), l.getString("w")) } },
            o.getLong("at"))
    }.getOrNull()

    /**
     * The release's tracks to stream: the same album found on YouTube Music. Blocking.
     */
    fun tracksOnline(r: Release): List<Track> {
        val url = r.url ?: Online.searchAlbums("${r.artist} ${r.title}", Source.YT_MUSIC)
            .filter { MusicBrainz.similarity(it.name, r.title) >= 0.7 }
            .maxByOrNull { MusicBrainz.similarity(it.name, r.title) + MusicBrainz.similarity(it.artist, r.artist) }?.url
            ?: throw IllegalStateException("Couldn't find \"${r.title}\" on YouTube Music")
        return Online.playlist(url, 200).tracks.map { it.copy(album = r.title) }
    }

    companion object {
        private const val WEEK = 7L * 24 * 3600_000
        val KEPT = setOf("Album", "EP", "Single")
        const val LB_ALGORITHM = "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
    }
}
