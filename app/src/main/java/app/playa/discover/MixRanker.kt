package app.playa.discover

/**
 * Orders a mix by how close each track is to the one it started from: how it sounds (tempo,
 * key, harmony, loudness, brightness) and what its words are about, with YouTube's own order as
 * a gentle tie-breaker. Nothing is dropped: tracks are only moved.
 */
object MixRanker {
    /** A track in the mix: [rank] is its place in YouTube's order (0 first); [words] its lyric similarity to the seed, if it has lyrics. */
    data class Candidate(val key: String, val artist: String, val rank: Int, val sound: Sound?, val words: Double?)

    private const val W_ORDER = 0.2
    private const val W_SOUND = 0.5
    private const val W_WORDS = 0.3

    /** A score (0..1) per candidate. Missing measures leave the others to decide. */
    fun scores(seed: Sound?, cands: List<Candidate>): Map<String, Double> {
        val n = (cands.maxOfOrNull { it.rank } ?: 0) + 1
        // Lyric overlap is small in absolute terms; what matters is which songs share the most.
        val topWords = cands.mapNotNull { it.words }.maxOrNull() ?: 0.0
        return cands.associate { c ->
            var sum = W_ORDER * (1.0 - c.rank.toDouble() / n); var w = W_ORDER
            if (seed != null && c.sound != null) { sum += W_SOUND * SoundMath.similarity(seed, c.sound); w += W_SOUND }
            if (c.words != null && topWords > 0.02) { sum += W_WORDS * (c.words / topWords); w += W_WORDS }
            c.key to sum / w
        }
    }

    /** Tracks between two by the same artist, while there's anything else to play. */
    const val ARTIST_GAP = 4

    /**
     * Best first, with the artists spread out: the same artist doesn't come back within
     * [ARTIST_GAP] tracks while there's another choice (whatever it scores), and each further
     * track by an artist already in the mix counts for less, so the start of a mix is mostly
     * different artists rather than the closest one over and over. A run of near-identical
     * sounding tracks is broken up too. [before]: the artists just played, the playing one last
     * (the track the mix started from counts).
     */
    fun order(cands: List<Candidate>, scores: Map<String, Double>, before: List<String> = emptyList()): List<String> {
        val left = cands.sortedByDescending { scores[it.key] ?: 0.0 }.toMutableList()
        val out = mutableListOf<Candidate>()
        val recent = ArrayDeque(before.takeLast(ARTIST_GAP).map(::artistKey))
        val count = HashMap<String, Int>()
        before.forEach { val k = artistKey(it); count[k] = (count[k] ?: 0) + 1 }
        while (left.isNotEmpty()) {
            val pick = left.maxBy { c ->
                val k = artistKey(c.artist)
                var s = scores[c.key] ?: 0.0
                if (k.isNotEmpty() && k in recent) s -= 10.0            // only if there's nothing else
                s -= 0.12 * (count[k] ?: 0)                               // the third track by an artist counts much less than the first
                val last = out.lastOrNull()
                if (last?.sound != null && c.sound != null && SoundMath.similarity(last.sound, c.sound) > 0.92) s -= 0.08
                s
            }
            left.remove(pick); out += pick
            val k = artistKey(pick.artist)
            recent.addLast(k); while (recent.size > ARTIST_GAP) recent.removeFirst()
            count[k] = (count[k] ?: 0) + 1
        }
        return out.map { it.key }
    }

    /**
     * Who a track is by, for spacing: the main artist only, so "Four Tet", "Four Tet - Topic",
     * "FourTetVEVO" and "Four Tet, Burial" count as one.
     */
    fun artistKey(artist: String): String {
        val main = artist.lowercase()
            .replace(Regex("""\s*-\s*topic$"""), "")
            .split(Regex(""",\s*|\s+(?:&|x|×|and|feat\.?|ft\.?|featuring|with|vs\.?)\s+"""))
            .first()
        return main.replace(Regex("""[^\p{L}\p{N}]+"""), "").removeSuffix("vevo").removeSuffix("official")
    }

    /**
     * The queue's new order: the places after [after] held by tracks in [ranked] are refilled in
     * [ranked]'s order; everything else (the playing track, what's been played, tracks added by
     * hand) stays where it is.
     */
    fun arrange(queue: List<String>, after: Int, ranked: List<String>): List<String> {
        val wanted = ranked.toSet()
        val slots = mutableListOf<Int>(); val seen = HashSet<String>()
        for (i in queue.indices) if (i > after && queue[i] in wanted && seen.add(queue[i])) slots += i
        val fill = ranked.filter { it in seen }
        val out = queue.toMutableList()
        slots.forEachIndexed { n, i -> out[i] = fill[n] }
        return out
    }
}
