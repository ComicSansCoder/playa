package app.playa.discover

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * How alike two songs' lyrics are, by the words they share: words common to every song (the,
 * love, baby) count for little, words two songs share and others don't count for a lot. It
 * catches shared subjects and imagery, not meaning: "ocean" and "sea" are different words to it.
 * Everything runs on the phone.
 */
object Words {
    private val STOP = setOf(
        // English glue words, and the sounds songs are full of.
        "the", "and", "you", "your", "for", "that", "this", "with", "are", "was", "but", "not", "all", "can", "its", "it's",
        "i'm", "im", "you're", "don't", "dont", "can't", "cant", "won't", "i'll", "i've", "we're", "they", "them", "their",
        "she", "her", "him", "his", "our", "out", "get", "got", "just", "like", "now", "what", "when", "where", "who", "how",
        "will", "would", "could", "should", "there", "then", "than", "from", "into", "have", "has", "had", "been", "were",
        "one", "too", "did", "does", "let", "gonna", "wanna", "gotta", "cause", "'cause", "yeah", "yea", "ooh", "oooh", "ohh",
        "woah", "whoa", "hey", "nah", "na", "la", "da", "uh", "huh", "ayy", "mmm", "hmm", "baby", "know", "say", "said",
        "come", "make", "see", "way", "here", "some", "more", "never", "ever", "every", "about", "over", "only", "back",
        "still", "want", "need", "feel", "take", "give", "keep", "going", "goin", "into", "onto", "upon", "yes",
    )

    /** The words of [text] worth comparing: lower case, three letters or more, no glue words; repeats count. */
    fun tokens(text: String): List<String> =
        Regex("[\\p{L}']+").findAll(text.lowercase()).map { it.value.trim('\'') }
            .filter { it.length >= 3 && it !in STOP }.toList()

    /**
     * Similarity (0..1) of each of [others] to [seed], weighting words by how rare they are
     * across all of them. Songs with no lyrics get no score.
     */
    fun similarity(seed: String, others: Map<String, String>): Map<String, Double> {
        val docs = (others + ("\u0000seed" to seed)).mapValues { tokens(it.value) }.filterValues { it.isNotEmpty() }
        val seedTokens = docs["\u0000seed"] ?: return emptyMap()
        val df = HashMap<String, Int>()
        docs.values.forEach { d -> d.toSet().forEach { df.merge(it, 1, Int::plus) } }
        val n = docs.size.toDouble()
        fun vector(d: List<String>): Map<String, Double> =
            d.groupingBy { it }.eachCount().mapValues { (w, c) -> (1 + ln(c.toDouble())) * ln(1 + n / df.getValue(w)) }
        val s = vector(seedTokens)
        val sNorm = sqrt(s.values.sumOf { it * it })
        return docs.filterKeys { it != "\u0000seed" }.mapValues { (_, d) ->
            val v = vector(d)
            val dot = v.entries.sumOf { (w, x) -> x * (s[w] ?: 0.0) }
            val norm = sqrt(v.values.sumOf { it * it }) * sNorm
            if (norm > 0) (dot / norm).coerceIn(0.0, 1.0) else 0.0
        }
    }
}
