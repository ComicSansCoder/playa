package app.playa.discover

import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import androidx.media3.common.util.UnstableApi
import app.playa.PlayaApp
import app.playa.data.Owned
import app.playa.data.Track
import app.playa.online.Online
import app.playa.online.Source
import app.playa.tagger.MusicBrainz
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import kotlin.random.Random

/**
 * Tracks from outside your usual listening, for the Discovery mix:
 *  - near ones come from YouTube Music's radio (as before);
 *  - adjacent ones from artists ListenBrainz finds only loosely similar to yours, or similar to
 *    an artist similar to yours (two steps away);
 *  - wild cards from a genre on MusicBrainz that shares no word with the genres you play.
 * Artists any mix gave you in the last 30 days are skipped, so it doesn't circle back.
 * Each adjacent and wild-card track says why it's there, under its name in the queue.
 */
@UnstableApi
class Discovery(private val app: PlayaApp) {
    data class Pick(val track: Track, val why: String)

    /** Track key → why it's in the mix ("wild card: dub techno"). Shown in the queue. */
    val why = mutableStateMapOf<String, String>()

    // ---------- Artists heard lately ----------

    private val memFile = File(app.filesDir, "mix_artists.txt")
    private val memory: MutableMap<String, Long> by lazy {
        runCatching { memFile.readLines().mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { it[0] to (it[1].toLongOrNull() ?: 0L) } }.toMap() }
            .getOrDefault(emptyMap()).toMutableMap()
    }

    /** Notes that a mix gave these artists. */
    fun heard(artists: Collection<String>) {
        val now = System.currentTimeMillis()
        synchronized(memory) {
            artists.map(::key).filter { it.isNotEmpty() }.forEach { memory[it] = now }
            memory.entries.removeIf { now - it.value > MONTH }
            runCatching { memFile.writeText(memory.entries.joinToString("\n") { "${it.key}\t${it.value}" }) }
        }
    }

    /** Artists a mix gave in the last 30 days. */
    fun recent(): Set<String> = synchronized(memory) { val now = System.currentTimeMillis(); memory.filterValues { now - it <= MONTH }.keys.toSet() }

    // ---------- Adjacent and wild ----------

    /** Up to [n] tracks by artists loosely like [seeds] (artist names), none of them in [avoid] (keys from [key]). */
    suspend fun adjacent(seeds: List<String>, n: Int, avoid: Set<String>): List<Pick> {
        if (n <= 0) return emptyList()
        val chosen = LinkedHashMap<String, String>()   // artist → why
        val taken = avoid.toMutableSet()
        for (s in seeds) {
            val sim = runCatching { app.artists.similarTo(s) }.getOrDefault(emptyList())
            if (sim.isEmpty()) continue
            // The looser half of the list: close matches are what the radio finds anyway.
            weaker(sim).shuffled().asSequence().filter { taken.add(key(it)) }.take(2).forEach { chosen[it] = "loosely like $s" }
            // And one step further out: like an artist who's like yours.
            val via = sim.shuffled().firstOrNull() ?: continue
            runCatching { app.artists.similarTo(via) }.getOrDefault(emptyList())
                .let(::weaker).shuffled().firstOrNull { taken.add(key(it)) }?.let { chosen[it] = "via $via, like $s" }
            if (chosen.size >= n * 2) break
        }
        return tracksFor(chosen.entries.take(n * 2).map { it.key to it.value }, n)
    }

    /** Up to [n] tracks from genres unlike [mine] (genre names), by artists not in [avoid]. */
    suspend fun wild(mine: Collection<String>, n: Int, avoid: Set<String>): List<Pick> {
        if (n <= 0) return emptyList()
        val genres = pickGenres(genrePage(), mine, n + 3, Random.Default)
        val chosen = mutableListOf<Pair<String, String>>()
        val taken = avoid.toMutableSet()
        for (g in genres) {
            val artists = runCatching {
                val a = app.musicBrainz.json("artist?query=${URLEncoder.encode("tag:\"${g.replace("\"", "")}\"", "UTF-8")}&limit=25&fmt=json").optJSONArray("artists")
                (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
            artists.shuffled().firstOrNull { taken.add(key(it)) }?.let { chosen += it to "wild card: $g" }
            if (chosen.size >= n + 2) break
        }
        return tracksFor(chosen, n)
    }

    /** A random page of MusicBrainz's genre list (about 2,000 genres, a hundred at a time). */
    private suspend fun genrePage(): List<String> = runCatching {
        fun names(j: org.json.JSONObject) = j.optJSONArray("genres")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("name") } }.orEmpty().filter { it.isNotBlank() }
        val first = app.musicBrainz.json("genre/all?limit=100&offset=${Random.nextInt(0, 1900)}&fmt=json")
        names(first).ifEmpty {
            val count = first.optInt("genre-count", 0)
            names(app.musicBrainz.json("genre/all?limit=100&offset=${if (count > 100) Random.nextInt(0, count - 100) else 0}&fmt=json"))
        }
    }.onFailure { if (it is CancellationException) throw it; Log.w("Playa", "genre list failed", it) }.getOrDefault(emptyList())

    /** One track for each artist in [artists] (artist, why), until [n] are found; four searches at a time. */
    private suspend fun tracksFor(artists: List<Pair<String, String>>, n: Int): List<Pick> = coroutineScope {
        val gate = Semaphore(4)
        artists.map { (artist, why) -> async { gate.withPermit { trackBy(artist)?.let { Pick(it, why) } } } }.awaitAll()
            .filterNotNull().distinctBy { it.track.key }.take(n)
    }

    /** A track by [artist] on YouTube Music, favouring the less-played ones. */
    private suspend fun trackBy(artist: String): Track? = withContext(Dispatchers.IO) {
        val found = runCatching { Online.searchWithViews(artist, Source.YT_MUSIC) }
            .onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
        val theirs = found.filter { (t, _) ->
            val a = t.artist.removeSuffix(" - Topic")
            (key(a) == key(artist) || MusicBrainz.similarity(a, artist) >= 0.85) && (t.durationMs == 0L || t.durationMs >= 60_000)
        }
        pickLessPlayed(theirs, Random.Default)
    }

    companion object {
        private const val MONTH = 30L * 24 * 60 * 60_000

        /** How artists are compared: case, "- Topic" and punctuation don't count. */
        fun key(artist: String) = Owned.norm(artist.replace(Regex("(?i)\\s*-\\s*topic$"), ""))

        /** The looser half of a similar-artists list (closest first). */
        fun weaker(similar: List<String>): List<String> = if (similar.size <= 4) similar else similar.drop(similar.size / 2)

        /** [n] genres from [page] that share no word with any of [mine]. */
        fun pickGenres(page: List<String>, mine: Collection<String>, n: Int, rnd: Random): List<String> {
            val words = mine.flatMap { it.lowercase().split(' ', '-', '/') }.filter { it.length > 2 }.toSet()
            return page.filter { g -> g.lowercase().split(' ', '-', '/').none { it in words } && mine.none { it.equals(g, true) } }.shuffled(rnd).take(n)
        }

        /** One of the first three of [found] (search order; play count, -1 if unknown) with under two million plays, if there are any. */
        fun pickLessPlayed(found: List<Pair<Track, Long>>, rnd: Random): Track? {
            if (found.isEmpty()) return null
            val (small, big) = found.partition { it.second in 0 until 2_000_000 || it.second < 0 }
            val pool = (small.ifEmpty { big }).take(3)
            return pool[rnd.nextInt(pool.size)].first
        }

        /**
         * Where to put [extras] new tracks among [upcoming] queued ones so they're spread out:
         * the places, after the playing track, to insert each in turn (each counts the ones before).
         */
        fun spread(upcoming: Int, extras: Int): List<Int> {
            if (extras <= 0) return emptyList()
            val gap = (upcoming.toDouble() / (extras + 1)).coerceAtLeast(1.0)
            return (0 until extras).map { j -> ((j + 1) * gap).toInt().coerceAtMost(upcoming) + j }
        }
    }
}
