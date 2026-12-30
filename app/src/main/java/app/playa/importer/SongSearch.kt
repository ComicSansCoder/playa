package app.playa.importer

import app.playa.data.Owned
import app.playa.data.Script
import app.playa.data.Track
import kotlin.math.abs

/** Finds a song from another service on YouTube Music. */
internal object SongSearch {
    /** What separates artists, in the ways the services write it: "A, B & C", "A、B", "A，B". */
    private val LEAD = Regex("""[,、，;/]\s*| & | x | × | feat\.? | with | y | et | und | и """)

    /**
     * What to search for, in turn: every artist first, then the first one alone (a search for "Drake,
     * Wizkid, Kyla One Dance" finds other songs), then the song's other name or, for one that isn't in
     * Latin letters, just its name: YouTube Music may know the artist only by another spelling.
     */
    fun queries(title: String, artist: String): List<String> {
        val lead = artist.split(LEAD).first().trim()
        val names = Owned.names(title)
        return buildList {
            add("$artist $title"); add("$lead $title")
            if (names.size > 1) names.drop(1).forEach { add("$lead $it") }
            if (!Script.latin(title) || !Script.latin(artist)) add(title)
        }.distinct().take(4)
    }

    /** The best of what [search] finds for [s], or null if nothing fits. Same song by title and artist, or the top hit if its length is right. */
    fun find(s: Track, search: (String) -> List<Track>): Track? {
        val want = Owned.index(listOf(s))
        var top: Track? = null
        for (q in queries(s.title, s.artist)) {
            val results = search(q).take(6)
            results.firstOrNull { Owned.match(it, want) != null }?.let { return it }
            results.firstOrNull { Owned.match(it, want, searched = true) != null }?.let { return it }
            if (top == null) top = results.firstOrNull()
        }
        return top?.takeIf { s.durationMs > 0 && it.durationMs > 0 && abs(it.durationMs - s.durationMs) <= 4000 }
    }
}
