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

    /** The best of what [search] finds for [s], or null if none of it is the song: a song left out can be looked for, a wrong one goes unnoticed. */
    fun find(s: Track, search: (String) -> List<Track>): Track? {
        val want = Owned.index(listOf(s))
        var near: Track? = null
        for (q in queries(s.title, s.artist)) {
            val results = search(q).take(6)
            results.firstOrNull { Owned.match(it, want) != null }?.let { return it }
            results.firstOrNull { Owned.match(it, want, searched = true) != null }?.let { return it }
            if (near == null) near = results.firstOrNull { nearly(s, it) }
        }
        return near
    }

    /**
     * Whether [t] is [s] under a somewhat different name ("So What" and "So What - Remastered 1997", "Sharps & Flats"
     * and "Nobuo Hara and His Sharps & Flats"): the same length to a few seconds, most of the title, and an artist in common.
     */
    fun nearly(s: Track, t: Track): Boolean {
        if (s.durationMs <= 0 || t.durationMs <= 0 || abs(s.durationMs - t.durationMs) > 4_000) return false
        return alike(s.title.replace(REMASTER, ""), t.title.replace(REMASTER, ""), 0.6) && alike(s.artist, t.artist, 0.5)
    }

    /** Whether [t], found for [s] before, still counts as it. */
    fun holds(s: Track, t: Track): Boolean = s.durationMs <= 0 || t.durationMs <= 0 || Owned.match(t, Owned.index(listOf(s)), searched = true) != null || nearly(s, t)

    /** Whether two names share enough of the shorter one's words; names in different writings can't be told apart, and pass. */
    private fun alike(a: String, b: String, enough: Double): Boolean {
        val x = Owned.names(a).ifEmpty { listOf(Owned.norm(a)) }; val y = Owned.names(b).ifEmpty { listOf(Owned.norm(b)) }
        var compared = false
        for (p in x) for (q in y) {
            if (p.isEmpty() || q.isEmpty() || !Script.comparable(p, q)) continue
            compared = true
            if (p == q || Script.telling(p) && p in q || Script.telling(q) && q in p) return true
            if (minOf(p.length, q.length) >= 6 && app.playa.tagger.MusicBrainz.similarity(p, q) >= 0.85) return true
            val w = words(p); val v = words(q)
            if (w.isNotEmpty() && v.isNotEmpty() && w.count { x1 -> v.any { spelled(x1, it) } } >= enough * minOf(w.size, v.size)) return true
        }
        return !compared
    }
    /** " - Remastered 2009", "(2011 Remaster)": the same recording to anyone looking for it. */
    private val REMASTER = Regex("""(?i)\s*[-–(\[]\s*(\d{4}\s+)?(digital(ly)?\s+)?remaster(ed)?(\s+version)?(\s+\d{4})?\s*[)\]]?""")
    /** The same word, or the same name written in Latin letters another way: "Fairouz" and "Fairuz", "Kalthoum" and "Kalsoum". */
    private fun spelled(a: String, b: String) = a == b || minOf(a.length, b.length) >= 5 && app.playa.tagger.MusicBrainz.similarity(a, b) >= 0.75
    private val FILLER = setOf("the", "a", "an", "and", "his", "her", "of", "trio", "quartet", "quintet", "group", "orchestra", "band", "topic")
    private fun words(s: String) = s.split(' ').filter { it.isNotEmpty() && it !in FILLER }.toSet()

}
