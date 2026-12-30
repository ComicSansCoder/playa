package app.playa.discover

import android.content.Context
import android.net.Uri
import app.playa.data.LocalLibrary
import app.playa.data.Track
import app.playa.online.Online
import app.playa.online.Source
import app.playa.tagger.MusicBrainz
import app.playa.tagger.TagWriter
import app.playa.online.NetGate
import app.playa.tagger.MusicBrainz.Companion.answer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.RequestBody.Companion.toRequestBody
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
data class Release(val id: String, val title: String, val artist: String, val type: String, val date: String, val url: String? = null, val art: String? = null) {
    val year get() = date.take(4).toIntOrNull() ?: 0
}

/** Someone connected to an artist, and how ("member", "featured", "also on Warp"). */
data class Link(val name: String, val why: String)

/**
 * What Playa knows about an artist from outside the library. [full]: the slower extras are in too
 * (every release MusicBrainz has, and who they appear with).
 */
data class ArtistInfo(val mbid: String?, val discography: List<Release>, val similar: List<String>, val appearsWith: List<Link>,
                      val full: Boolean = true, val at: Long = System.currentTimeMillis())

/** An artist's page as it fills in: what's known so far, whether the first answer is still awaited, and what went wrong. */
data class Lookup(val info: ArtistInfo? = null, val busy: Boolean = false, val error: Throwable? = null)

/**
 * Looks artists up: their MusicBrainz id (from the tags in your files where possible), their
 * releases with covers and similar artists (one question to ListenBrainz), then who they appear
 * with (MusicBrainz). Only artist names and ids are sent. Answers are kept on the phone: an old
 * one shows at once while a newer one is fetched, and artists in the library are looked up ahead
 * of time (see [warm]), so most pages open complete.
 */
class Artists(ctx: Context, private val scope: CoroutineScope, private val mb: MusicBrainz, private val tags: TagWriter, private val library: LocalLibrary,
              /** Whether looking ahead is fine now (Wi-Fi, or any connection that isn't metered). */
              private val ahead: () -> Boolean,
              /** Fetches these covers into the cache. */
              private val covers: (List<String>) -> Unit = {}) {
    private val dir = File(ctx.filesDir, "artists").apply { mkdirs() }
    private val ids = ConcurrentHashMap<String, String>()
    private val pages = ConcurrentHashMap<String, MutableStateFlow<Lookup>>()
    private val jobs = ConcurrentHashMap<String, Job>()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun file(name: String) = File(dir, name.lowercase().hashCode().toUInt().toString(16) + ".json")

    /** [name]'s page, filling in as answers arrive. Call [open] to start it. */
    fun page(name: String): StateFlow<Lookup> = pageOf(name)
    private fun pageOf(name: String) = pages.getOrPut(name.lowercase()) { MutableStateFlow(Lookup()) }

    /** Brings [name]'s page up to date if it's missing, old or incomplete (or anyway with [again]). */
    fun open(name: String, again: Boolean = false) {
        val k = name.lowercase()
        if (jobs[k]?.isActive == true) return
        jobs[k] = scope.launch(Dispatchers.IO) { lookUp(name, again) }
    }

    private suspend fun lookUp(name: String, again: Boolean) {
        val page = pageOf(name)
        if (page.value.info == null) load(name)?.let { page.value = Lookup(it) }
        val had = page.value.info
        val old = had == null || System.currentTimeMillis() - had.at > WEEK
        // An empty answer isn't taken as final: it's asked again each time.
        val empty = had != null && had.discography.isEmpty()
        if (!again && !old && !empty && had!!.full) return
        if (NetGate.offline) return
        val t0 = System.nanoTime()
        fun took(what: String) { if (app.playa.BuildConfig.DEBUG) android.util.Log.i("PlayaTime", "artist $name: $what after ${(System.nanoTime() - t0) / 1_000_000} ms") }
        try {
            val all = again || old || empty
            if (all) page.value = Lookup(had, busy = true)
            val id = had?.mbid ?: mbidFor(name)
            if (id == null) {
                val info = ArtistInfo(null, fromYouTube(name), emptyList(), featured(name))
                page.value = Lookup(info); save(name, info); took("${info.discography.size} releases from YouTube Music")
                return
            }
            // Everything is asked at once, and shown as it comes: ListenBrainz (releases with covers,
            // similar artists) and MusicBrainz (every release) race to be first.
            val at = Mutex()
            var now = if (had != null && !again) had.copy(mbid = id, full = false) else ArtistInfo(id, had?.discography.orEmpty(), had?.similar.orEmpty(), had?.appearsWith ?: featured(name), full = false)
            var waiting = if (all) 2 else 0
            // MusicBrainz's releases wait for ListenBrainz to say where their covers are, rather than
            // fetching each from a guessed address and then again from the right one.
            var placed = !all
            var listed = emptyList<Release>()
            suspend fun add(answersReleases: Boolean, f: (ArtistInfo) -> ArtistInfo) = at.withLock {
                now = f(now)
                if (answersReleases) { waiting--; if (now.discography.isNotEmpty()) waiting = 0; took("${now.discography.size} releases") }
                page.value = Lookup(now, busy = waiting > 0)
                if (answersReleases && placed) covers(now.discography.take(16).mapNotNull { it.art })
            }
            val ok = coroutineScope {
                listOfNotNull(
                    if (!all) null else async {
                        val i = orNull { fromListenBrainz(id, name) }
                        add(true) { n -> placed = true; n.copy(discography = merge(i?.discography.orEmpty(), merge(n.discography, listed))) }
                        i != null
                    },
                    // Who's heard by the same people. ListenBrainz's page has a list too, but that one puts the
                    // musicians on their records first (Daft Punk's bass player, before Justice).
                    async { if (!all && now.similar.isNotEmpty()) true else { val s = orNull { similar(id) }; if (s != null) add(false) { n -> n.copy(similar = s) }; s != null } },
                    async { val more = orNull { discography(id, name) }
                        add(all) { n -> listed = more.orEmpty(); n.copy(discography = merge(n.discography, if (placed) listed else listed.map { it.copy(art = null) })) }
                        more != null },
                    async { val l = orNull { relations(id) }; if (l != null) add(false) { n -> n.copy(appearsWith = people(name, l + n.appearsWith)) }; l != null },
                    async { val l = orNull { labelmates(id, name) }; if (l != null) add(false) { n -> n.copy(appearsWith = people(name, n.appearsWith + l)) }; l != null },
                ).awaitAll().all { it }
            }
            // Nothing under that id: YouTube Music may still have their albums.
            if (now.discography.isEmpty()) now = now.copy(discography = orNull { fromYouTube(name) }.orEmpty())
            now = now.copy(full = ok, at = if (all) System.currentTimeMillis() else now.at)
            // No answer at all isn't "they have nothing": it's said, and not kept.
            if (!ok && now.discography.isEmpty()) { page.value = Lookup(now, error = java.io.IOException("No answer from ListenBrainz or MusicBrainz. Try again in a moment.")); return }
            page.value = Lookup(now); save(name, now); took("all of it ($ok)")
        } catch (e: CancellationException) { throw e } catch (e: Exception) { page.value = Lookup(page.value.info, error = e) }
    }

    private suspend fun <T> orNull(f: suspend () -> T): T? = try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) {
        android.util.Log.w("Playa", "artist lookup: $e"); null }

    private fun people(name: String, l: List<Link>) = l.distinctBy { it.name.lowercase() }.filterNot { it.name.equals(name, true) }

    /** Releases with covers, in one answer. */
    private suspend fun fromListenBrainz(id: String, name: String): ArtistInfo {
        val req = okhttp3.Request.Builder().url("https://listenbrainz.org/artist/$id/").header("User-Agent", "Playa/1.4")
            .post(ByteArray(0).toRequestBody()).build()
        val o = withTimeoutOrNull(12_000) { NetGate.client.newCall(req).answer().use { r ->
            if (r.code == 429) throw Busy()
            if (!r.isSuccessful) throw java.io.IOException("ListenBrainz said ${r.code}")
            JSONObject(r.body.string())
        } } ?: throw java.io.IOException("ListenBrainz took too long")
        return parsePage(o, id, name)
    }
    private class Busy : java.io.IOException("ListenBrainz is busy")

    private var warming: Job? = null
    /**
     * Looks [names] up ahead of time, a question every couple of seconds, on an unmetered
     * connection, once a week each.
     */
    fun warm(names: List<String>) {
        if (warming?.isActive == true) return
        warming = scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(8_000)
            var asked = 0
            if (app.playa.BuildConfig.DEBUG) android.util.Log.i("PlayaTime", "looking ahead: ${names.size} artists, unmetered ${ahead()}")
            for (name in names) {
                if (name.equals("Various Artists", true)) continue
                if (NetGate.offline || !ahead() || asked >= 200) return@launch
                if (System.currentTimeMillis() - file(name).lastModified() < WEEK || jobs[name.lowercase()]?.isActive == true) continue
                asked++
                try {
                    val id = withContext(MusicBrainz.Background) { mbidFor(name) }
                    // Nobody by that name: noted, so it isn't asked again at every launch.
                    if (id == null) { save(name, ArtistInfo(null, emptyList(), emptyList(), emptyList(), full = false)); continue }
                    val i = fromListenBrainz(id, name)
                    if (i.discography.isNotEmpty() && jobs[name.lowercase()]?.isActive != true) {
                        val full = i.copy(appearsWith = featured(name))
                        save(name, full); pages[name.lowercase()]?.value = Lookup(full)
                        // The covers seen first on their page.
                        covers(i.discography.take(4).mapNotNull { it.art })
                    }
                } catch (e: Busy) { return@launch } catch (e: CancellationException) { throw e } catch (e: Exception) { }
                kotlinx.coroutines.delay(2_000)
            }
        }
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
        // A failed search isn't "nobody by that name": it's thrown, and not remembered.
        val a = mb.json("artist?query=${enc(name.replace("\"", "").let { "artist:\"$it\" OR alias:\"$it\"" })}&limit=5&fmt=json").optJSONArray("artists") ?: JSONArray()
        val hits = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optInt("score") >= 80 }
        fun same(s: String) = MusicBrainz.similarity(s, name) >= 0.95
        // By their name; else by another name they go by.
        val found = (hits.firstOrNull { same(it.optString("name")) } ?: hits.firstOrNull { h -> h.optJSONArray("aliases")?.let { l -> (0 until l.length()).any { same(l.getJSONObject(it).optString("name")) } } == true })?.optString("id")
        ids[name.lowercase()] = found ?: ""
        return found
    }

    /** Albums, EPs and singles (no compilations, live albums or remixes), newest first. */
    private suspend fun discography(id: String, name: String): List<Release> {
        val a = mb.json("release-group?artist=$id&limit=100&fmt=json").optJSONArray("release-groups") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { rg ->
            rg.optString("primary-type") in KEPT && (rg.optJSONArray("secondary-types")?.length() ?: 0) == 0
        }.map { rg -> Release(rg.getString("id"), rg.optString("title"), name, rg.optString("primary-type"), rg.optString("first-release-date"),
            art = "https://coverartarchive.org/release-group/${rg.getString("id")}/front-250") }
            .sortedByDescending { it.date }
    }

    /** For artists MusicBrainz lacks: their albums on YouTube Music (no dates there). */
    private suspend fun fromYouTube(name: String): List<Release> = withContext(Dispatchers.IO) {
        Online.searchAlbums(name, Source.YT_MUSIC).filter { MusicBrainz.similarity(it.artist, name) >= 0.8 }
            .map { Release("yt:${it.url}", it.name, name, "Album", "", it.url, it.art) }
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
        val o = JSONObject().put("mbid", i.mbid ?: "").put("at", i.at).put("full", i.full).put("v", 3)
            .put("disc", JSONArray(i.discography.map { JSONObject().put("id", it.id).put("t", it.title).put("a", it.artist).put("ty", it.type).put("d", it.date).put("u", it.url ?: "").put("ar", it.art ?: "") }))
            .put("sim", JSONArray(i.similar))
            .put("app", JSONArray(i.appearsWith.map { JSONObject().put("n", it.name).put("w", it.why) }))
        file(name).writeText(o.toString())
    }

    private fun load(name: String): ArtistInfo? = runCatching {
        val o = JSONObject(file(name).readText())
        val d = o.getJSONArray("disc"); val s = o.getJSONArray("sim"); val ap = o.getJSONArray("app")
        ArtistInfo(o.optString("mbid").ifEmpty { null },
            (0 until d.length()).map { d.getJSONObject(it).let { r -> Release(r.getString("id"), r.getString("t"), r.getString("a"), r.getString("ty"), r.getString("d"), r.optString("u").ifEmpty { null }, r.optString("ar").ifEmpty { null }) } },
            if (o.optInt("v") < 3) emptyList() else (0 until s.length()).map { s.getString(it) },
            (0 until ap.length()).map { ap.getJSONObject(it).let { l -> Link(l.getString("n"), l.getString("w")) } },
            full = o.optBoolean("full"),
            // Kept by an older Playa: shown, but looked up again.
            at = if (o.optInt("v") < 3) 0 else o.getLong("at"))
    }.getOrNull()

    private val lists = ConcurrentHashMap<String, List<Track>>()
    /** [r]'s songs, to stream or download: the same album found on YouTube Music. Kept for the session. Throws [IllegalStateException] if it isn't there. */
    suspend fun tracks(r: Release): List<Track> = lists[r.id] ?: withContext(Dispatchers.IO) { tracksOnline(r) }.also { if (it.isNotEmpty()) lists[r.id] = it }

    /** Its songs by name only, from MusicBrainz, for one YouTube Music doesn't have. */
    suspend fun songNames(r: Release): List<app.playa.tagger.ReleaseTrack> {
        if (r.id.startsWith("yt:")) return emptyList()
        val rel = mb.json("release?release-group=${r.id}&limit=1&fmt=json").optJSONArray("releases")?.optJSONObject(0)?.optString("id") ?: return emptyList()
        return mb.releaseTracks(rel)
    }

    /** Blocking. */
    private fun tracksOnline(r: Release): List<Track> {
        val url = r.url ?: pick(r, Online.searchAlbums("${r.artist} ${r.title}", Source.YT_MUSIC).map { Release(it.url, it.name, it.artist, "", "", it.url) })?.url
            ?: throw IllegalStateException("YouTube Music doesn't have \"${r.title}\"")
        return Online.playlist(url, 200).tracks.mapIndexed { i, t -> t.copy(album = r.title, trackNo = i + 1, year = r.year) }.ifEmpty { throw IllegalStateException("\"${r.title}\" is empty on YouTube Music") }
    }

    companion object {
        /** Which of [found] is [r]: its name, by its artist. Another artist's only if the name is the same to the letter (the artist may be written in another script). */
        fun pick(r: Release, found: List<Release>): Release? {
            fun name(x: Release) = MusicBrainz.similarity(x.title, r.title)
            fun by(x: Release) = MusicBrainz.similarity(x.artist, r.artist)
            return found.filter { name(it) >= 0.7 && (by(it) >= 0.5 || name(it) >= 0.98 && !app.playa.data.Script.comparable(it.artist, r.artist)) }.maxByOrNull { name(it) + by(it) }
        }
        private const val WEEK = 7L * 24 * 3600_000
        val KEPT = setOf("Album", "EP", "Single")

        /** ListenBrainz's answer for an artist: releases (albums, EPs and singles only) with covers. */
        fun parsePage(o: JSONObject, id: String, name: String): ArtistInfo {
            val g = o.optJSONArray("releaseGroups") ?: JSONArray()
            val disc = (0 until g.length()).mapNotNull { g.optJSONObject(it) }.filter { it.optString("type") in KEPT && (it.optJSONArray("secondary_types")?.length() ?: 0) == 0 }
                .map { r ->
                    val rel = r.optString("caa_release_mbid"); val pic = r.optLong("caa_id")
                    Release(r.getString("mbid"), r.optString("name"), name, r.optString("type"), r.optString("date").takeIf { it != "null" }.orEmpty(),
                        art = if (pic > 0 && rel.length == 36) "https://archive.org/download/mbid-$rel/mbid-$rel-${pic}_thumb250.jpg" else null)
                }.distinctBy { it.id }.sortedByDescending { it.date }
            return ArtistInfo(id, disc, emptyList(), emptyList(), full = false)
        }

        /** Both lists' releases, newest first; where both have one, [known]'s cover is kept. */
        fun merge(known: List<Release>, more: List<Release>): List<Release> {
            val art = known.associateBy { it.id }
            return (more.map { m -> art[m.id]?.let { k -> m.copy(art = k.art ?: m.art, date = m.date.ifEmpty { k.date }) } ?: m } + known)
                .distinctBy { it.id }.sortedByDescending { it.date }
        }
        const val LB_ALGORITHM = "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
    }
}
