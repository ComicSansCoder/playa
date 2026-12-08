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

    /**
     * Best first, but the same artist isn't played twice within three tracks, and a run of
     * near-identical sounding tracks is broken up, while there's another choice nearly as good.
     */
    fun order(cands: List<Candidate>, scores: Map<String, Double>): List<String> {
        val left = cands.sortedByDescending { scores[it.key] ?: 0.0 }.toMutableList()
        val out = mutableListOf<Candidate>()
        while (left.isNotEmpty()) {
            val recent = out.takeLast(2)
            val pick = left.maxBy { c ->
                var s = scores[c.key] ?: 0.0
                if (recent.any { same(it.artist, c.artist) }) s -= 0.3
                val last = out.lastOrNull()
                if (last?.sound != null && c.sound != null && SoundMath.similarity(last.sound, c.sound) > 0.92) s -= 0.08
                s
            }
            left.remove(pick); out += pick
        }
        return out.map { it.key }
    }

    private fun same(a: String, b: String) = norm(a) == norm(b)
    private fun norm(s: String) = s.lowercase().removeSuffix(" - topic").trim()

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
