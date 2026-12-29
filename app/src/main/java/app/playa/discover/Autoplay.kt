package app.playa.discover

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.playa.PlayaApp
import app.playa.BuildConfig.DEBUG
import app.playa.data.Owned
import app.playa.data.Secrets
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import app.playa.online.Source
import app.playa.tagger.MusicBrainz
import kotlinx.coroutines.*
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Autoplay: when the queue is about to run out, Playa adds about eight more, chosen from the last
 * few tracks, and leaning towards music you don't know yet.
 *
 * 1. Seeds: the last eight tracks in the queue (what you queued yourself, not earlier
 *    suggestions), newest weighing most, and songs in your library twice as much as others. A
 *    song autoplay played that you didn't keep (not in the library) is "ignored": it isn't a seed
 *    and is never suggested again. A track skipped within 30 seconds counts against its artist
 *    for the rest of the session.
 * 2. Candidates, gathered at once: YouTube Music's radio for the two newest seeds (or SoundCloud
 *    and Bandcamp's related tracks for their streams); ListenBrainz's similar artists for the seed
 *    artists; those artists' songs (from your files, or
 *    their top songs on YouTube Music, or with a ListenBrainz token their most listened); and
 *    with a Last.fm key, Last.fm's similar tracks.
 * 3. One entry per song across sources (a file on the phone first); nothing already queued,
 *    heard in the last two weeks, or by an artist skipped this session; no live, remix or
 *    sped-up versions unless a seed was one.
 * 4. Scored by how many sources agree, how close its artist is, its place in the radio, and how
 *    little it's been played (the site's own count): the less known is preferred.
 * 5. Sequenced, not just sorted: one song per artist per batch (the seed artists share one slot
 *    between them), never the same artist within three, and a share of artists new to you set by
 *    Familiar / Balanced / Discover.
 * Long tracks are never held against: a mix is as welcome as a single.
 *
 * "YouTube Music" order keeps the radio's own order instead, with the same filters and one song
 * per artist.
 */
@UnstableApi
class Autoplay(private val app: PlayaApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.e("Playa", "autoplay failed", e) })
    private val player get() = app.player
    private val dao get() = app.db.dao()

    /** Keys of the tracks autoplay added (shown grey in the queue until they play); kept on disk with the queue. */
    val added = MutableStateFlow(load())
    private val file get() = java.io.File(app.filesDir, "autoplay.json")
    private fun load(): Set<String> = runCatching {
        val a = JSONArray(java.io.File(app.filesDir, "autoplay.json").readText()); (0 until a.length()).map { a.getString(it) }.toSet()
    }.getOrDefault(emptySet())
    /** True while a batch is being chosen. */
    val busy = MutableStateFlow(false)
    /** Why the last batch found nothing (shown under the queue's end line), or null. */
    val note = MutableStateFlow<String?>(null)

    private val skipped = ConcurrentHashMap<String, Int>()
    private var job: Job? = null
    private var failedAt = 0L

    private data class Cand(
        val artist: String, val title: String, var track: Track?,
        val sources: MutableSet<String> = mutableSetOf(),
        var radio: Double = 0.0, var sim: Double = 0.0, var match: Double = 0.0,
        var novel: Boolean = false, var seedArtist: Boolean = false,
    ) {
        val key get() = Owned.norm(artist.replace(TOPIC, "")) + "|" + Owned.norm(title)
        var score = 0.0
    }

    fun start() {
        scope.launch { added.collect { keys -> withContext(Dispatchers.IO) { runCatching { file.writeText(JSONArray(keys.toList()).toString()) } } } }
        // Skips: a track left before 30 seconds counts against its artist this session.
        var lastKey: String? = null; var lastPos = 0L; var lastLen = 0L; var lastArtist = ""
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    if (lastKey != null && lastPos in 1 until 30_000 && lastLen > 60_000) skipped.merge(artistKey(lastArtist), 1, Int::plus)
                    val t = player.currentTrack
                    lastKey = t?.key; lastPos = 0; lastLen = t?.durationMs ?: 0; lastArtist = t?.artist ?: ""
                    // Played (or skipped past): no longer a grey suggestion.
                    val playedKeys = player.queueTracks.take(player.currentMediaItemIndex + 1).map { it.key }.toSet()
                    if (added.value.any { it in playedKeys }) added.value = added.value - playedKeys
                }
            }
        })
        scope.launch {
            while (true) {
                delay(2500)
                if (player.playWhenReady) { lastPos = player.currentPosition; if (player.duration > 0) lastLen = player.duration }
                maybeFill()
            }
        }
        // Turned off: the suggestions still waiting go.
        app.settings.autoplay.let { flow -> scope.launch { flow.collect { on -> if (!on) clearUpcoming() else maybeFill() } } }
    }

    /** Takes out the suggestions not played yet. */
    fun clearUpcoming() {
        job?.cancel(); busy.value = false
        val keys = added.value
        if (keys.isEmpty()) return
        val q = player.queueTracks; val cur = player.currentMediaItemIndex
        for (i in q.indices.reversed()) if (i > cur && q[i].key in keys) player.removeMediaItem(i)
        added.value = emptySet()
    }

    /** Where a track the user adds should go: before the suggestions waiting at the end. */
    fun userInsertIndex(): Int {
        val q = player.queueTracks; val keys = added.value; val cur = player.currentMediaItemIndex
        var i = q.size
        while (i - 1 > cur && q[i - 1].key in keys) i--
        return i
    }

    private fun maybeFill() {
        val s = app.settings
        if (!s.autoplay.value || job?.isActive == true) return
        val n = player.mediaItemCount; if (n == 0) return
        if (player.repeatMode != Player.REPEAT_MODE_OFF) return
        val left = n - player.currentMediaItemIndex - 1
        if (left > 2) return
        if (System.currentTimeMillis() - failedAt < 60_000) return
        job = scope.launch {
            busy.value = true
            try {
                // The player is read here, on the main thread; the choosing happens off it.
                val q = player.queueTracks; val cur = player.currentMediaItemIndex.coerceAtLeast(0)
                val picks = withContext(Dispatchers.IO) { choose(q, cur) }
                if (picks.isEmpty()) { failedAt = System.currentTimeMillis(); return@launch }
                note.value = null
                player.addMediaItems(picks.map { with(player) { it.toItem() } })
                added.value = added.value + picks.map { it.key }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                failedAt = System.currentTimeMillis(); note.value = Online.explain(e)
                android.util.Log.w("Playa", "autoplay failed", e)
            } finally { busy.value = false }
        }
    }

    // ---------------- Choosing ----------------

    private suspend fun choose(q: List<Track>, cur: Int): List<Track> {
        val lib = app.library.library.value.songs
        // Kept: files, and streams saved in playlists or starred.
        val kept = (app.songs.value.map { songKey(named(it).first, named(it).second) } + lib.map { songKey(it.artist, it.title) }).toSet()
        fun isKept(t: Track) = songKey(named(t).first, named(t).second) in kept || app.library.owned(t) != null
        // Ignored: heard (autoplay played it, or you did) and never kept.
        val ignored = dao.playedTracks().filterNot(::isKept).map { songKey(named(it).first, named(it).second) }.toSet()
        // Seeds: the queue you made (earlier suggestions left out), newest first; the playing one always.
        val suggested = added.value
        val mine = q.filterIndexed { i, t -> i == cur || t.key !in suggested }
        val curInMine = mine.indexOf(q[cur]).coerceAtLeast(0)
        val seeds0 = mine.take(curInMine + 1).takeLast(8).reversed().filterIndexed { i, t -> i == 0 || songKey(named(t).first, named(t).second) !in ignored } +
            mine.drop(curInMine + 1).filter(::isKept).take(3)
        // Starred artists lead a little: as seeds, and among the songs to choose from.
        val starredArtists = dao.starKeysOnce().filter { it.startsWith("ar:") }.map { artistKey(it.removePrefix("ar:")) }.toSet()
        val weighted = seeds0.mapIndexed { i, t -> t to (0.85.pow(i) * (if (isKept(t)) 1.0 else 0.5) * (if (artistKey(named(t).first) in starredArtists) 1.3 else 1.0)) }.sortedByDescending { it.second }.take(5)
        val seeds = weighted.map { it.first }
        if (seeds.isEmpty()) return emptyList()
        val weights = weighted.map { it.second }
        val lean = app.settings.autoplayLean.value
        val order = app.settings.autoplayOrder.value
        val known = (lib.map { artistKey(it.artist) } + dao.playedArtists().map(::artistKey)).toSet()
        val seedArtists = seeds.map { artistKey(named(it).first) }.toSet()
        // Kept songs heard in the last two weeks wait a while; ignored ones never come back.
        val recent = dao.recentTracks(System.currentTimeMillis() - 14 * 86_400_000L).map { songKey(it.artist, it.title) }.toSet() + ignored
        val queued = q.map { songKey(it.artist, it.title) }.toSet()
        val variantsOk = seeds.any { VARIANT.containsMatchIn(it.title) }

        val pool = ConcurrentHashMap<String, Cand>()
        fun add(c: Cand, src: String) {
            val k = c.key
            val e = pool.getOrPut(k) { c }
            e.sources += src
            if (e !== c) { e.radio = maxOf(e.radio, c.radio); e.sim = maxOf(e.sim, c.sim); e.match = maxOf(e.match, c.match); if (e.track == null) e.track = c.track }
        }

        if (NetGate.offline) return offline(seeds, recent, queued)

        coroutineScope {
            // YouTube Music radio (or related tracks) for the two newest seeds.
            val radios = seeds.take(2).map { seed -> async { runCatching { Online.mix(seed, 40) }.getOrDefault(emptyList()) } }
            // Similar artists (ListenBrainz).
            val sims = async { similarArtists(seeds.zip(weights).distinctBy { artistKey(it.first.artist) }.take(3)) }
            val lastfm = async { lastfmSimilar(seeds.first()) }

            radios.forEachIndexed { s, d -> d.await().forEachIndexed { i, t ->
                val (artist, title) = named(t)
                add(Cand(artist, title, t, radio = (1.0 - i / 40.0) * weights[s]), "radio") } }

            if (order != "YouTube Music") {
                val near = sims.await()
                near.forEach { (name, score) -> pool.values.filter { artistKey(it.artist) == artistKey(name) }.forEach { it.sim = maxOf(it.sim, score); it.sources += "lb" } }
                // Their songs: from the phone for artists you have, else their top songs online.
                val gate = Semaphore(4)
                near.filterNot { artistKey(it.first) in seedArtists }.take(14).map { (name, sc) -> async { gate.withPermit {
                    songsOf(name, lib).take(2).forEach { t -> add(Cand(name, t.title, t, sim = sc), "lb") }
                } } }.awaitAll()
                lastfm.await().forEach { (artist, title, m) -> add(Cand(artist, title, null, match = m), "lastfm") }
            }
        }

        // Filters.
        val cands = pool.values.filter { c ->
            val k = c.key
            k !in recent && k !in queued && (skipped[artistKey(c.artist)] ?: 0) < 2 &&
                (variantsOk || !VARIANT.containsMatchIn(c.title)) && c.title.isNotBlank()
        }.onEach { c ->
            c.novel = artistKey(c.artist) !in known
            c.seedArtist = artistKey(c.artist) in seedArtists
            c.score = 0.3 * (c.sources.size.coerceAtMost(3) / 3.0) + 0.25 * c.sim + 0.15 * c.radio + 0.05 * c.match + 0.25 * obscurity(c.track) + (if (artistKey(c.artist) in starredArtists) 0.1 else 0.0) + Math.random() * 0.05
        }

        val chosen = if (order == "YouTube Music") radioOrder(cands, q) else sequence(cands, q, lean)
        if (DEBUG) {
            android.util.Log.i("PlayaAutoplay", "seeds: " + seeds.joinToString(" | ") { "${it.artist} – ${it.title}" })
            android.util.Log.i("PlayaAutoplay", "${pool.size} gathered, ${cands.size} after filters, ${cands.count { it.novel }} by new artists; lean $lean, order $order")
            chosen.forEach { c -> android.util.Log.i("PlayaAutoplay", "  %s – %s  [%s] score %.2f%s".format(c.artist, c.title, c.sources.joinToString(","), c.score, if (c.novel) " NEW" else "")) }
        }
        // Songs that came without a stream (Last.fm, ListenBrainz): found on YouTube Music now.
        return chosen.mapNotNull { c -> c.track?.let { app.library.owned(it) ?: it } ?: resolve(c) }.distinctBy { it.key }
    }

    /**
     * 1 for a song few have played, 0 for a hit: from the play count the site showed (a thousand
     * plays or fewer counts as fully obscure, a hundred million as not at all); 0.5 when unknown.
     */
    private fun obscurity(t: Track?): Double {
        val v = t?.let { Online.views[it.key] } ?: return 0.5
        return (1.0 - (kotlin.math.log10(v.toDouble().coerceAtLeast(1.0)) - 3.0) / 5.0).coerceIn(0.0, 1.0)
    }

    /** The radio's own order: same filters, one song per artist. */
    private fun radioOrder(cands: List<Cand>, q: List<Track>): List<Cand> {
        val used = q.takeLast(3).map { artistKey(it.artist) }.toMutableSet()
        return cands.filter { "radio" in it.sources }.sortedByDescending { it.radio }.filter { used.add(artistKey(it.artist)) }.take(BATCH)
    }

    /**
     * Picks one at a time: the best-scoring song whose artist isn't in this batch or the last three,
     * keeping the share of new artists near the lean's target; seed artists get one slot between them.
     */
    private fun sequence(cands: List<Cand>, q: List<Track>, lean: String): List<Cand> {
        val target = when (lean) { "Familiar" -> 0.25; "Balanced" -> 0.5; else -> 0.8 }
        val left = cands.sortedByDescending { it.score }.toMutableList()
        val out = mutableListOf<Cand>()
        val recentArtists = ArrayDeque(q.takeLast(3).map { artistKey(it.artist) })
        val usedArtists = mutableSetOf<String>()
        var seedUsed = false
        while (out.size < BATCH && left.isNotEmpty()) {
            val newSoFar = out.count { it.novel }
            val wantNew = newSoFar < Math.ceil(target * (out.size + 1)).toInt()
            fun ok(c: Cand) = artistKey(c.artist) !in usedArtists && artistKey(c.artist) !in recentArtists.takeLast(3) && !(c.seedArtist && seedUsed)
            val pick = left.firstOrNull { ok(it) && it.novel == wantNew } ?: left.firstOrNull { ok(it) } ?: break
            out += pick; left -= pick
            usedArtists += artistKey(pick.artist); recentArtists.addLast(artistKey(pick.artist))
            if (pick.seedArtist) seedUsed = true
        }
        return out
    }

    /** Offline: files only, by the seed artists' similar artists Playa already knows, else by the seeds' own artists. */
    private fun offline(seeds: List<Track>, recent: Set<String>, queued: Set<String>): List<Track> {
        val lib = app.library.library.value.songs
        val near = seeds.flatMap { s -> simCache[artistKey(s.artist)].orEmpty().map { artistKey(it.first) } }.toSet()
        val pool = lib.filter { songKey(it.artist, it.title) !in recent && songKey(it.artist, it.title) !in queued }
        val pick = pool.filter { artistKey(it.artist) in near }.ifEmpty { pool }.shuffled()
        val used = mutableSetOf<String>()
        return pick.filter { used.add(artistKey(it.artist)) }.take(BATCH)
    }

    // ---------------- Sources ----------------

    private val simCache = ConcurrentHashMap<String, List<Pair<String, Double>>>()

    /** ListenBrainz similar artists for the seed artists (scores 0–1, weighted by seed). */
    private suspend fun similarArtists(seeds: List<Pair<Track, Double>>): List<Pair<String, Double>> {
        val near = HashMap<String, Pair<String, Double>>()
        val mbids = HashMap<String, String>()
        for ((t, w) in seeds) {
            val name = cleanArtist(t.artist).takeUnless { it.isBlank() || it == "Unknown artist" } ?: continue
            val list = simCache[artistKey(name)] ?: run {
                val id = runCatching { app.artists.mbidFor(name) }.getOrNull() ?: return@run null
                lbSimilar(id, mbids).also { simCache[artistKey(name)] = it }
            } ?: continue
            list.forEach { (n, s) -> val k = artistKey(n); val v = s * w; if ((near[k]?.second ?: -1.0) < v) near[k] = n to v }
        }
        return near.values.sortedByDescending { it.second }
    }

    private fun lbSimilar(mbid: String, mbids: MutableMap<String, String>): List<Pair<String, Double>> {
        val url = "https://labs.api.listenbrainz.org/similar-artists/json?artist_mbids=$mbid&algorithm=${Artists.LB_ALGORITHM}"
        val body = get(url) ?: return emptyList()
        val arr = runCatching { JSONArray(body) }.getOrElse { JSONObject(body).optJSONArray("payload") ?: JSONArray() }
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.take(30)
        val top = items.maxOfOrNull { it.optDouble("score", 0.0) }?.takeIf { it > 0 } ?: 1.0
        return items.mapNotNull { o ->
            val n = o.optString("name").ifBlank { null } ?: return@mapNotNull null
            o.optString("artist_mbid").ifBlank { null }?.let { mbids[artistKey(n)] = it }
            n to (o.optDouble("score", 0.0) / top).coerceIn(0.0, 1.0)
        }
    }

    /** An artist's songs: your files by them first; else (with a ListenBrainz token) their most listened; else their top songs on YouTube Music. */
    private suspend fun songsOf(name: String, lib: List<Track>): List<Track> {
        val mine = lib.filter { artistKey(it.artist) == artistKey(name) }
        if (mine.isNotEmpty()) return mine.shuffled()
        lbTopTitles(name)?.let { titles -> return titles.take(3).mapNotNull { resolve(Cand(name, it, null)) } }
        return runCatching { Online.search(name, Source.YT_MUSIC) }.getOrDefault(emptyList())
            .filter { MusicBrainz.similarity(cleanArtist(it.artist), name) >= 0.85 }.take(4)
    }

    private suspend fun lbTopTitles(name: String): List<String>? {
        val token = app.secrets.get(Secrets.LISTENBRAINZ) ?: return null
        val id = runCatching { app.artists.mbidFor(name) }.getOrNull() ?: return null
        val body = get("https://api.listenbrainz.org/1/popularity/top-recordings-for-artist/$id", "Token $token") ?: return null
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("recording_name")?.ifBlank { null } }.distinct()
    }

    /** Last.fm's similar tracks to the newest seed: (artist, title, match 0–1). Needs the user's API key. */
    private fun lastfmSimilar(seed: Track): List<Triple<String, String, Double>> {
        val key = app.secrets.get(Secrets.LASTFM) ?: return emptyList()
        val artist = cleanArtist(seed.artist); val title = seed.title.replace(DECOR, "").trim()
        if (artist.isBlank() || artist == "Unknown artist") return emptyList()
        val body = get("https://ws.audioscrobbler.com/2.0/?method=track.getsimilar&artist=${enc(artist)}&track=${enc(title)}&autocorrect=1&limit=40&api_key=${enc(key)}&format=json") ?: return emptyList()
        val arr = runCatching { JSONObject(body).getJSONObject("similartracks").getJSONArray("track") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { o ->
            val a = o.optJSONObject("artist")?.optString("name") ?: return@mapNotNull null
            Triple(a, o.optString("name"), o.optDouble("match", 0.0).coerceIn(0.0, 1.0))
        }
    }

    /** A song known by name only, found on the phone or on YouTube Music. */
    private fun resolve(c: Cand): Track? {
        val probe = Track("web:probe", "", c.title, c.artist)
        app.library.owned(probe)?.let { return it }
        val hits = runCatching { Online.search("${c.artist} ${c.title}", Source.YT_MUSIC) }.getOrDefault(emptyList()).take(5)
        return hits.firstOrNull { Owned.match(it, mapOf(Owned.norm(c.title) to listOf(probe))) != null }
    }

    private fun get(url: String, auth: String? = null): String? = runCatching {
        val b = okhttp3.Request.Builder().url(url).header("User-Agent", "Playa/1.2 (personal music player)")
        if (auth != null) b.header("Authorization", auth)
        NetGate.client.newCall(b.build()).execute().use { if (it.isSuccessful) it.body.string() else null }
    }.getOrNull()

    companion object {
        const val BATCH = 8

        /**
         * Who a track is really by. Uploads that aren't an official "- Topic" channel are often
         * "Artist - Song" under someone else's channel ("SomeChannel: Chet Baker - Almost Blue"):
         * the artist is read from the title then, and the title is the rest.
         */
        fun named(t: Track): Pair<String, String> =
            if (!t.isOnline) cleanArtist(t.artist) to t.title.replace(DECOR, "").trim() else app.playa.data.Names.stream(t)
        private val TOPIC = Regex("(?i)\\s*-\\s*topic$|vevo$")
        private val DECOR = Regex("""(?i)\s*[(\[][^)\]]*(official|video|audio|lyric|visuali[sz]er|hd|hq|4k)[^)\]]*[)\]]""")
        private val VARIANT = Regex("""(?i)\b(live|remix|sped up|slowed|nightcore|karaoke|instrumental|cover|8d)\b""")
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        fun cleanArtist(a: String) = a.replace(TOPIC, "").trim()
        fun artistKey(a: String) = Owned.norm(cleanArtist(a))
        fun songKey(artist: String, title: String) = artistKey(artist) + "|" + Owned.norm(title)

        /** True if Last.fm accepts [key]. */
        fun lastfmKeyWorks(key: String): Boolean {
            val req = okhttp3.Request.Builder().url("https://ws.audioscrobbler.com/2.0/?method=chart.gettopartists&limit=1&api_key=${enc(key)}&format=json").build()
            return NetGate.client.newCall(req).execute().use { r -> r.isSuccessful && !JSONObject(r.body.string()).has("error") }
        }
        /** True if ListenBrainz accepts [token]. */
        fun listenBrainzTokenWorks(token: String): Boolean {
            val req = okhttp3.Request.Builder().url("https://api.listenbrainz.org/1/validate-token").header("Authorization", "Token $token").build()
            return NetGate.client.newCall(req).execute().use { r -> r.isSuccessful && JSONObject(r.body.string()).optBoolean("valid") }
        }
    }
}
