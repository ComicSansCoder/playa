package app.playa.discover

import app.playa.playback.Verdict
import app.playa.data.Reaction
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
import kotlinx.coroutines.*
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Autoplay: when the last song in the queue is playing, Playa finds the next three, and adds them as
 * it ends (or at once, if it's skipped). A round that's been added isn't changed: what's skipped,
 * saved, heard to its end or queued by hand while it plays decides the round after it.
 *
 * 1. Seeds: the last songs in the queue, newest weighing most. One queued by hand counts most of
 *    all, one that was skipped not at all, and a suggestion only once it was kept or heard out.
 * 2. Options, gathered while the last song plays: YouTube Music's radio for the two newest seeds
 *    (or SoundCloud's and Bandcamp's related tracks); the library's songs by the seed artists, by who
 *    they've worked with (MusicBrainz's credits) and by who's heard by the same people (ListenBrainz);
 *    songs they made together; little-played songs by those artists, sorted by their genres into
 *    more of the same and next door; and, with a Last.fm key, its similar tracks.
 * 3. One entry per song (a file on the phone first); nothing queued, heard in the last two weeks,
 *    by a blocked artist or one skipped twice in this sitting; no takes, tapes or teasers.
 * 4. Scored by [Taste] for the chosen setting: Familiar looks in the library first, the songs least
 *    played there; Balanced half and half; Discover at what few have played by artists new to you.
 *    Skips count against an artist and a direction, less by the day, and are gone after two weeks.
 *
 * "YouTube Music" order keeps the radio's own order instead, with the same filters.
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

    /** Everything a round can be chosen from, gathered for the song [forKey]. */
    private class Pool(val forKey: String, val cands: List<Cand>, val just: List<String>)
    private var pool: Pool? = null
    private var job: Job? = null
    private var failedAt = 0L
    private var failedFor: String? = null
    /** Next was pressed (or the song ended) before there was a next: go on as soon as there is. */
    @Volatile private var waiting = false
    private var since = 0L
    /** The song playing, if it's just been turned down: no guide to the next ones. */
    @Volatile private var unwanted: String? = null
    /** How each suggestion was come to, for what's said about it later. */
    private val came = ConcurrentHashMap<String, String>()
    /** Queued by hand lately, newest first: where the user wants to go. */
    private val asked = java.util.Collections.synchronizedList(mutableListOf<Track>())

    private data class Cand(
        val artist: String, val title: String, var track: Track?,
        val sources: MutableSet<String> = mutableSetOf(), val ways: MutableSet<Way> = mutableSetOf(),
        var radio: Double = 0.0, var sim: Double = 0.0, var match: Double = 0.0, /** Known to be little played. */ var deep: Boolean = false,
    ) {
        lateinit var option: Taste.Option
        val key get() = Owned.norm(artist.replace(TOPIC, "")) + "|" + Owned.norm(title)
    }

    fun start() {
        scope.launch { added.collect { keys -> withContext(Dispatchers.IO) { runCatching { file.writeText(JSONArray(keys.toList()).toString()) } } } }
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED)) {
                    // Played, skipped past or gone from the queue: no longer a grey suggestion.
                    val still = player.queueTracks.drop(player.currentMediaItemIndex + 1).mapTo(HashSet()) { it.key }
                    if (added.value.any { it !in still }) added.value = added.value.filterTo(HashSet()) { it in still }
                }
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) { waiting = false; if (pool?.forKey != player.currentTrack?.key) { pool = null; job?.cancel(); busy.value = false } }
            }
        })
        app.memory.onLeft = { t, v -> react(t, Taste.said(v)) }
        player.more = ::goOn
        scope.launch { withContext(Dispatchers.IO) { val now = System.currentTimeMillis(); dao.forgetReactions(now - 90 * Taste.DAY, now - Taste.FORGET) } }
        // Saved: starred, put in a playlist or downloaded while it's in the queue.
        scope.launch {
            var stars: Set<String>? = null
            dao.starKeys().collect { l -> val now = l.toSet(); val new = stars?.let { now - it }.orEmpty(); stars = now
                if (new.isNotEmpty()) player.queueTracks.distinctBy { it.key }.filter { "t:${it.key}" in new }.forEach { react(it, "saved") } }
        }
        scope.launch {
            var kept: Set<String>? = null
            app.songs.collect { l -> val now = l.mapTo(HashSet()) { it.key }; val new = kept?.takeIf { it.isNotEmpty() }?.let { now - it }.orEmpty(); kept = now
                if (new.size in 1..50) player.queueTracks.distinctBy { it.key }.filter { it.key in new }.forEach { react(it, "saved") } }
        }
        scope.launch {
            while (true) { delay(1500); if (player.playWhenReady) tend() }
        }
        // Turned off: the suggestions still waiting go.
        app.settings.autoplay.let { flow -> scope.launch { flow.collect { on -> if (!on) clearUpcoming() } } }
    }

    /** Takes out the suggestions not played yet. */
    fun clearUpcoming() {
        job?.cancel(); busy.value = false; pool = null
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

    // ---- What the user does ----

    private var lastSaid: Pair<String, Long>? = null
    private fun react(t: Track, what: String) {
        // Starred and then put in a playlist is one "yes"; Next at the very end is told twice.
        val now = System.currentTimeMillis()
        val about = t.key + if (what == "skip" || what == "left" || what == "done") "left" else what
        if (lastSaid?.let { it.first == about && now - it.second < 120_000 } == true) return
        lastSaid = about to now
        val (artist, title) = named(t)
        if (DEBUG) android.util.Log.i("PlayaAutoplay", "$what: $artist – $title ${came[t.key].orEmpty()}")
        scope.launch(Dispatchers.IO) { dao.react(Reaction(trackKey = t.key, artist = artist, title = title, what = what, via = came[t.key].orEmpty())) }
    }

    /** Songs queued by hand: the next round follows them. A whole album or playlist isn't a pointer to one place. */
    fun steer(tracks: List<Track>) {
        if (tracks.isEmpty() || tracks.size > 5) return
        synchronized(asked) { asked.removeAll { a -> tracks.any { it.key == a.key } }; asked.addAll(0, tracks); while (asked.size > 5) asked.removeAt(asked.lastIndex) }
        tracks.forEach { react(it, "queued") }
    }

    /** A suggestion taken out of the queue. */
    fun removed(t: Track) { if (came.containsKey(t.key)) react(t, "removed") }

    /** Takes a newly blocked artist's suggestions out of the queue. */
    fun block(artist: String) {
        app.settings.setBlocked(artist, true)
        val q = player.queueTracks; val cur = player.currentMediaItemIndex
        for (i in q.indices.reversed()) if (i > cur && q[i].key in added.value && Taste.blocked(named(q[i]).first, q[i].title, setOf(artist))) player.removeMediaItem(i)
        pool = null
    }

    // ---- When ----

    private fun on() = app.settings.autoplay.value && player.repeatMode == Player.REPEAT_MODE_OFF && player.mediaItemCount > 0

    /** While the last song plays: gather, and near its end, choose. */
    private fun tend() {
        if (!on() || player.mediaItemCount - player.currentMediaItemIndex - 1 > 0) return
        val t = player.currentTrack ?: return
        if (failedFor == t.key && System.currentTimeMillis() - failedAt < 45_000) return
        if (pool?.forKey != t.key) return gather(t)
        val left = player.duration - player.currentPosition
        // Early enough to be ready (and cached) in time, late enough to know how this one went.
        if (player.duration <= 0 || left < 35_000 || waiting) choose()
    }

    /** Next with nothing after it, or the end of the last song. True: songs are coming. */
    private fun goOn(): Boolean {
        if (!on()) return false
        val t = player.currentTrack ?: return false
        if (failedFor == t.key && System.currentTimeMillis() - failedAt < 45_000) return false
        val v = app.memory.verdictNow()
        v?.let { react(t, Taste.said(it)) }
        unwanted = t.key.takeIf { v == Verdict.SKIPPED }
        if (!waiting && pool?.forKey != t.key) app.notice.value = "Finding the next songs…"
        if (!waiting) since = System.currentTimeMillis()
        waiting = true
        if (pool?.forKey == t.key) choose() else gather(t)
        return true
    }

    private fun gather(t: Track) {
        if (job?.isActive == true) return
        busy.value = true
        run(t) {
            // The player is read here, on the main thread; the looking happens off it.
            val q = player.queueTracks; val cur = player.currentMediaItemIndex.coerceAtLeast(0)
            val found = withContext(Dispatchers.IO) { options(q, cur) }
            if (found.cands.isEmpty()) nothing(t, null) else { pool = found; if (waiting) add(found, t) }
        }
    }

    private fun choose() {
        val p = pool ?: return; val t = player.currentTrack ?: return
        if (job?.isActive == true) return
        busy.value = true
        run(t) { add(p, t) }
    }

    private fun run(t: Track, f: suspend () -> Unit) {
        job = scope.launch {
            try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w("Playa", "autoplay failed", e); nothing(t, Online.explain(e)) }
            finally { busy.value = false }
        }
    }

    private fun nothing(t: Track, why: String?) {
        failedAt = System.currentTimeMillis(); failedFor = t.key; note.value = why
        if (waiting) { waiting = false; player.nothingMore() }
    }

    /** Chooses three from [p] and puts them after [t], the last song. */
    private suspend fun add(p: Pool, t: Track) {
        val picks = withContext(Dispatchers.IO) { pick(p) }
        // Something was queued, or another song started, meanwhile: these wait for their turn, or aren't wanted.
        if (player.currentTrack?.key != t.key || player.mediaItemCount - player.currentMediaItemIndex - 1 > 0) return
        if (picks.isEmpty()) return nothing(t, null)
        note.value = null; pool = null
        picks.forEach { (track, ways) -> came[track.key] = ways }
        added.value = added.value + picks.map { it.first.key }
        player.addMediaItems(picks.map { with(player) { it.first.toItem() } })
        player.extended.value = true
        if (waiting) { waiting = false; player.seekToNextMediaItem(); player.play() }
    }

    // ---- Where to look ----

    /** Asks a source without holding anything up: null if it fails. */
    private fun <T> later(f: suspend () -> T): Deferred<T?> = scope.async(Dispatchers.IO) { try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { null } }

    /** Its answer, if it comes within ten seconds of [began], or two and a half of Next being pressed. */
    private suspend fun <T> Deferred<T?>.by(began: Long): T? {
        while (!isCompleted) {
            val now = System.currentTimeMillis()
            if (now - began > 10_000 || waiting && now - maxOf(since, began) > 2_500) return null
            delay(50)
        }
        return await()
    }

    private suspend fun options(q: List<Track>, cur: Int): Pool {
        val now = System.currentTimeMillis()
        val lib = app.library.library.value.songs
        val lean = app.settings.autoplayLean.value
        val radioOnly = app.settings.autoplayOrder.value == "YouTube Music"
        // Kept: files, and streams saved in playlists or starred.
        val keptSongs = app.songs.value
        val kept = (keptSongs.map { songKey(named(it).first, named(it).second) } + lib.map { songKey(it.artist, it.title) }).toSet()
        fun isKept(t: Track) = songKey(named(t).first, named(t).second) in kept || app.library.owned(t) != null
        val said = dao.reactions(now - 90 * Taste.DAY)
        val out = said.filter { it.what == "skip" || it.what == "removed" }.mapTo(HashSet()) { it.trackKey }
        val liked = said.filter { it.what == "done" || it.what == "saved" }.mapTo(HashSet()) { it.trackKey }
        // Seeds, newest first; the playing one always, even if it's being skipped (there may be nothing else to go by).
        val wanted = synchronized(asked) { asked.map { it.key } }
        val mine = q.take(cur + 1).reversed().filterIndexed { i, t -> i == 0 && t.key !in out || t.key !in out && (came[t.key] == null || isKept(t) || t.key in liked) }.let { l -> l.filter { it.key != unwanted }.ifEmpty { l } }.ifEmpty { listOf(q[cur]) }.take(8)
        val starredArtists = dao.starKeysOnce().filter { it.startsWith("ar:") }.map { artistKey(it.removePrefix("ar:")) }.toSet()
        val weighted = mine.mapIndexed { i, t -> t to (0.85.pow(i) * (if (t.key in wanted) 1.8 else if (isKept(t)) 1.0 else 0.6) * (if (artistKey(named(t).first) in starredArtists) 1.2 else 1.0)) }.sortedByDescending { it.second }.take(4)
        val seeds = weighted.map { it.first }; val weights = weighted.map { it.second / weighted[0].second }
        val seedArtists = seeds.map { artistKey(named(it).first) }.toSet()
        val blocked = app.settings.blocked.value
        val known = (lib.map { artistKey(it.artist) } + keptSongs.map { artistKey(named(it).first) } + dao.playedArtists().map(::artistKey)).toSet()
        val recent = dao.recentTracks(now - 14 * Taste.DAY).map { songKey(named(it).first, named(it).second) }.toSet()
        // Heard once and not kept: not again, unless it's the familiar that's asked for.
        val passed = if (lean == "Familiar") emptySet() else dao.playedTracks().filterNot(::isKept).map { songKey(named(it).first, named(it).second) }.toSet()
        val gone = said.filter { it.what == "removed" || it.what == "skip" && now - it.at < Taste.FORGET }.map { songKey(it.artist, it.title) }.toSet()
        val queued = q.map { songKey(named(it).first, named(it).second) }.toSet()
        val enough = Taste.enough(said, now, ::artistKey)
        val counts = dao.playCountsOnce().associate { it.key to it.n }
        val variantsOk = seeds.any { VARIANT.containsMatchIn(it.title) }

        val found = ConcurrentHashMap<String, Cand>()
        fun add(c: Cand, src: String, vararg w: Way) {
            val e = synchronized(found) { found.getOrPut(c.key) { c } }
            synchronized(e) {
                e.sources += src; e.ways += w
                if (e !== c) { e.radio = maxOf(e.radio, c.radio); e.sim = maxOf(e.sim, c.sim); e.match = maxOf(e.match, c.match); e.deep = e.deep || c.deep; if (e.track == null) e.track = c.track }
            }
        }
        /** The library's songs by an artist: [w] says how they were come to. */
        val shelf = (keptSongs + lib).distinctBy { it.key }.groupBy { artistKey(named(it).first) }
        fun fromShelf(name: String, sim: Double, vararg w: Way) = shelf[artistKey(name)].orEmpty().sortedBy { counts[it.key] ?: 0 }.take(12).shuffled().take(4)
            .forEach { t -> val (a, ti) = named(t); add(Cand(a, ti, t, sim = sim), "library", Way.LIBRARY, *w) }

        if (NetGate.offline) {
            val near = seeds.flatMap { s -> simCache[artistKey(named(s).first)].orEmpty() }
            seeds.forEach { fromShelf(named(it).first, 1.0) }; near.forEach { fromShelf(it.first, it.second, Way.SIMILAR) }
            if (found.size < 12) lib.shuffled().take(60).forEach { t -> val (a, ti) = named(t); add(Cand(a, ti, t), "library", Way.LIBRARY) }
            found.values.removeAll { c -> c.track?.let { !app.cache.offline(it) } != false }
        } else {
            // Every source is asked at once, and none is waited for long: what comes too late is kept for the next round.
            val began = System.currentTimeMillis()
            val radios = seeds.take(2).map { seed -> later { Online.mix(seed, 40) } }
            val lead = seeds.zip(weights).distinctBy { artistKey(named(it.first).first) }.filter { named(it.first).first.let { n -> n.isNotBlank() && n != "Unknown artist" } }.take(3)
            if (!radioOnly) {
                lead.forEach { (t, w) -> fromShelf(named(t).first, w) }
                val (from, to) = when (lean) { "Familiar" -> 50 to 100; "Balanced" -> 15 to 80; else -> 0 to 45 }
                val ids = lead.map { (t, _) -> later { app.artists.mbidFor(named(t).first) } }
                val sims = later { similarArtists(lead) }
                val lastfm = later { lastfmSimilar(seeds.first()) }
                val collabs = lead.take(2).mapIndexed { i, (t, _) -> later { ids[i].await()?.let { collaborators(named(t).first, it) } } }
                // Little-played songs by the artists heard alongside, and by who they worked with; for Familiar, the better known ones.
                val deeps = lead.take(2).mapIndexed { i, _ -> later { ids[i].await()?.let { deep(it, if (lean == "Discover") "medium" else "easy", from, to) } } }
                val people = HashSet<String>()
                collabs.forEachIndexed { i, d -> d.by(began)?.let { c -> val w = lead[i].second
                    c.people.forEachIndexed { k, n -> people += artistKey(n); fromShelf(n, w * (1 - k * 0.08), Way.COLLAB) }
                    c.songs.forEach { (x, t) -> add(Cand(x, t, null, sim = w), "credits", Way.COLLAB) }
                } }
                deeps.forEachIndexed { i, d -> d.by(began).orEmpty().forEach { s ->
                    if (Taste.scrap(s.title)) return@forEach
                    val alike = s.alike
                    val way = if (artistKey(s.artist) in people) Way.COLLAB else if (alike == null) Way.SIMILAR else Taste.direction(alike)
                    // An artist with none of these genres is only there because everyone listens to them.
                    if (way != null) add(Cand(s.artist, s.title, null, sim = lead[i].second * (alike ?: 0.3), deep = to <= 50), "lb", way)
                } }
                sims.by(began).orEmpty().forEachIndexed { i, (n, s) ->
                    if (i < 40) fromShelf(n, s, Way.SIMILAR)
                    found.values.filter { artistKey(it.artist) == artistKey(n) }.forEach { it.sim = maxOf(it.sim, s); it.ways += Way.SIMILAR }
                }
                lastfm.by(began).orEmpty().forEach { (artist, title, m) -> add(Cand(artist, title, null, match = m), "lastfm", Way.SIMILAR) }
            }
            radios.forEachIndexed { s, d -> d.by(began).orEmpty().forEachIndexed { i, t ->
                val (artist, title) = named(t)
                add(Cand(artist, title, t, radio = (1.0 - i / 40.0) * weights[s]), "radio", Way.RADIO) } }
            if (DEBUG) android.util.Log.i("PlayaAutoplay", "asked for ${System.currentTimeMillis() - began} ms; in time: radio ${radios.count { it.isCompleted }}, " + "seeds ${lead.size}")
        }

        val cands = found.values.filter { c ->
            val k = c.key; val a = artistKey(c.artist)
            k !in recent && k !in queued && k !in passed && k !in gone && a !in enough && !Taste.blocked(c.artist, c.title, blocked) &&
                (variantsOk || !VARIANT.containsMatchIn(c.title)) && c.title.isNotBlank()
        }.onEach { c ->
            val a = artistKey(c.artist)
            val isIn = c.key in kept
            if (isIn) c.ways += Way.LIBRARY
            c.option = Taste.Option(c.artist, c.ways.toSet(), c.sources.size, isIn, a !in known, a in seedArtists, c.sim.coerceIn(0.0, 1.0), c.radio, c.match,
                if (c.deep) 0.85 else obscurity(c.track), c.track?.let { counts[it.key] } ?: 0, a in starredArtists)
        }
        if (DEBUG) {
            android.util.Log.i("PlayaAutoplay", "seeds: " + weighted.joinToString(" | ") { "%s – %s %.2f".format(named(it.first).first, named(it.first).second, it.second) })
            android.util.Log.i("PlayaAutoplay", "${found.size} gathered, ${cands.size} left; $lean; " + Way.entries.joinToString { w -> "$w ${cands.count { w in it.ways }}" })
        }
        return Pool(q[cur].key, cands, q.take(cur + 1).takeLast(3).map { artistKey(named(it).first) })
    }

    /** The round itself: the options judged by what's been skipped and saved up to this moment. With each, how it was come to. */
    private suspend fun pick(p: Pool): List<Pair<Track, String>> {
        val now = System.currentTimeMillis()
        val said = dao.reactions(now - 90 * Taste.DAY)
        val lean = app.settings.autoplayLean.value
        val who = Taste.artists(said, now, ::artistKey); val where = Taste.ways(said, now); val enough = Taste.enough(said, now, ::artistKey)
        val left = p.cands.filter { artistKey(it.artist) !in enough && !Taste.blocked(it.artist, it.title, app.settings.blocked.value) }.toMutableList()
        val out = ArrayList<Pair<Track, String>>()
        val just = p.just.toMutableList()
        val (lib, new) = Taste.shares(lean, where)
        val scores = left.associate { c -> c.option to Taste.score(c.option, lean) + (who[artistKey(c.artist)] ?: 0.0) + c.ways.sumOf { where[it] ?: 0.0 } / c.ways.size.coerceAtLeast(1) + Math.random() * 0.06 }
        var tries = 0
        // A song known by name only is looked up now; one that can't be found gives its place to another.
        while (out.size < ROUND && left.isNotEmpty() && tries++ < 7) {
            val chosen = if (app.settings.autoplayOrder.value == "YouTube Music") { val used = just.toMutableSet(); left.filter { "radio" in it.sources }.sortedByDescending { it.radio }.filter { used.add(artistKey(it.artist)) }.take(ROUND - out.size) }
                else Taste.round(left.map { it to it.option }, { scores.getValue(it) }, lib, new, just, ::artistKey, Math.random(), ROUND - out.size)
            if (chosen.isEmpty()) break
            left -= chosen.toSet()
            coroutineScope { chosen.map { c -> async { c to (c.track?.let { app.library.owned(it) ?: it } ?: resolve(c)) } }.awaitAll() }.forEach { (c, t) ->
                if (t == null || out.any { it.first.key == t.key }) return@forEach
                out += t to c.ways.joinToString(",") { it.name }; just += artistKey(c.artist)
                if (DEBUG) android.util.Log.i("PlayaAutoplay", "  %s – %s  [%s] %.2f%s".format(c.artist, c.title, c.ways.joinToString(","), scores.getValue(c.option), if (c.option.novel) " NEW" else ""))
            }
        }
        return out
    }

    /**
     * 1 for a song few have played, 0 for a hit: from the play count the site showed (a thousand
     * plays or fewer counts as fully obscure, a hundred million as not at all); 0.5 when unknown.
     */
    private fun obscurity(t: Track?): Double {
        val v = t?.let { Online.views[it.key] } ?: return 0.5
        return (1.0 - (kotlin.math.log10(v.toDouble().coerceAtLeast(1.0)) - 3.0) / 5.0).coerceIn(0.0, 1.0)
    }

    // ---------------- Sources ----------------

    private val simCache = ConcurrentHashMap<String, List<Pair<String, Double>>>()

    /** Who an artist has made music with, most often first, and the songs they made together (artist, title). */
    private class Together(val people: List<String>, val songs: List<Pair<String, String>>)
    private val togetherCache = ConcurrentHashMap<String, Together>()
    private suspend fun collaborators(name: String, id: String): Together = togetherCache[id] ?: run {
        val a = app.musicBrainz.json("recording?artist=$id&inc=artist-credits&limit=100&fmt=json").optJSONArray("recordings") ?: JSONArray()
        val people = HashMap<String, Int>(); val songs = LinkedHashMap<String, Pair<String, String>>()
        for (i in 0 until a.length()) {
            val r = a.getJSONObject(i); val c = r.optJSONArray("artist-credit") ?: continue
            if (c.length() < 2) continue
            val names = (0 until c.length()).map { c.getJSONObject(it) }
            names.map { it.optString("name") }.filter { it.isNotBlank() && artistKey(it) != artistKey(name) }.forEach { people.merge(it, 1, Int::plus) }
            val title = r.optString("title")
            if (!Taste.scrap(title) && names.size <= 3) songs.putIfAbsent(Owned.norm(title), names.joinToString("") { it.optString("name") + it.optString("joinphrase") } to title)
        }
        Together(people.entries.sortedByDescending { it.value }.map { it.key }.take(8), songs.values.shuffled().take(6)).also { togetherCache[id] = it }
    }

    /** A song by name from ListenBrainz's radio; [alike]: how much its artist's genres are the seed's (null: not known). */
    private class Deep(val artist: String, val title: String, val alike: Double?)
    private val genreCache = ConcurrentHashMap<String, Map<String, Int>>()

    private fun genres(ids: List<String>): Map<String, Map<String, Int>> {
        val ask = ids.distinct().filterNot { genreCache.containsKey(it) }
        if (ask.isNotEmpty()) get("https://api.listenbrainz.org/1/metadata/artist/?artist_mbids=${ask.joinToString(",")}&inc=tag", lbToken())?.let { b ->
            val a = runCatching { JSONArray(b) }.getOrNull() ?: return@let
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val t = o.optJSONObject("tag")?.optJSONArray("artist") ?: JSONArray()
                genreCache[o.optString("mbid").ifEmpty { o.optString("artist_mbid") }] = (0 until t.length()).mapNotNull { t.optJSONObject(it) }.filter { it.optString("genre_mbid").length == 36 }
                    .associate { it.optString("tag") to it.optInt("count", 1).coerceAtLeast(1) }
            }
        }
        return ids.associateWith { genreCache[it].orEmpty() }
    }

    /** Songs by [id] and the artists heard alongside, between the [from]th and [to]th hundredth of how much each is played. */
    private fun deep(id: String, mode: String, from: Int, to: Int): List<Deep> {
        val r = get("https://api.listenbrainz.org/1/lb-radio/artist/$id?mode=$mode&max_similar_artists=14&max_recordings_per_artist=3&pop_begin=$from&pop_end=$to", lbToken())?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyList()
        val recs = r.keys().asSequence().flatMap { k -> val l = r.optJSONArray(k) ?: JSONArray(); (0 until l.length()).asSequence().mapNotNull { l.optJSONObject(it)?.optString("recording_mbid")?.ifBlank { null } } }.distinct().toList().shuffled().take(40)
        if (recs.isEmpty()) return emptyList()
        val names = get("https://api.listenbrainz.org/1/metadata/recording/?recording_mbids=${recs.joinToString(",")}&inc=artist", lbToken())?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyList()
        val songs = names.keys().asSequence().mapNotNull { k ->
            val o = names.optJSONObject(k) ?: return@mapNotNull null
            val a = o.optJSONObject("artist") ?: return@mapNotNull null
            val lead = a.optJSONArray("artists")?.optJSONObject(0)?.optString("artist_mbid").orEmpty()
            Triple(a.optString("name"), o.optJSONObject("recording")?.optString("name").orEmpty(), lead)
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() }.toList()
        val g = genres(listOf(id) + songs.map { it.third }.filter { it.length == 36 })
        val own = g[id].orEmpty()
        return songs.map { (a, t, m) -> Deep(a, t, g[m]?.takeIf { it.isNotEmpty() && own.isNotEmpty() }?.let { Taste.alike(own, it) }) }
    }

    /** ListenBrainz similar artists for the seed artists (scores 0–1, weighted by seed). */
    private suspend fun similarArtists(seeds: List<Pair<Track, Double>>): List<Pair<String, Double>> {
        val near = HashMap<String, Pair<String, Double>>()
        val mbids = HashMap<String, String>()
        for ((t, w) in seeds) {
            val name = named(t).first.takeUnless { it.isBlank() || it == "Unknown artist" } ?: continue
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
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.take(60)
        val top = items.maxOfOrNull { it.optDouble("score", 0.0) }?.takeIf { it > 0 } ?: 1.0
        return items.mapNotNull { o ->
            val n = o.optString("name").ifBlank { null } ?: return@mapNotNull null
            o.optString("artist_mbid").ifBlank { null }?.let { mbids[artistKey(n)] = it }
            n to (o.optDouble("score", 0.0) / top).coerceIn(0.0, 1.0)
        }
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
        return hits.firstOrNull { Owned.match(it, Owned.index(listOf(probe))) != null }
    }

    /** Your ListenBrainz token, if there is one: with it the site has more patience. */
    private fun lbToken() = app.secrets.get(Secrets.LISTENBRAINZ)?.let { "Token $it" }

    private fun get(url: String, auth: String? = null): String? = runCatching {
        val b = okhttp3.Request.Builder().url(url).header("User-Agent", "Playa/1.2 (personal music player)")
        if (auth != null) b.header("Authorization", auth)
        NetGate.client.newCall(b.build()).execute().use { if (it.isSuccessful) it.body.string() else null }
    }.getOrNull()

    companion object {
        /** Songs at a time: few enough that the next ones follow what's just been skipped or saved. */
        const val ROUND = 3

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
