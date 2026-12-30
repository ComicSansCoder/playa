package app.playa.discover

import app.playa.data.Owned
import app.playa.data.Reaction
import app.playa.playback.Verdict
import kotlin.math.floor

/** How autoplay came to a song: each is a direction the next round can lean towards or away from. */
enum class Way { /** In the library. */ LIBRARY, /** With, or by someone who worked with, who's playing. */ COLLAB, /** Heard by the same people. */ SIMILAR,
    /** The same genre, little played. */ DEEP, /** A genre next to it. */ NEAR, /** The site's own radio. */ RADIO }

/** What autoplay makes of what the user does. No network, no player: only the judging. */
object Taste {
    const val DAY = 86_400_000L
    /** Skips are forgotten after this: taste changes. */
    const val FORGET = 14 * DAY
    /** One sitting: what's done in it also says where to look, not only whom to play. */
    const val SITTING = 3 * 3_600_000L

    fun said(v: Verdict) = when (v) { Verdict.DONE -> "done"; Verdict.LEFT -> "left"; Verdict.SKIPPED -> "skip" }

    /** How much a reaction counts now: from -1 (turned down just now) to 1 (saved, or asked for). */
    fun weight(r: Reaction, now: Long): Double {
        val age = (now - r.at).coerceAtLeast(0)
        val fresh = (1.0 - age / FORGET.toDouble()).coerceAtLeast(0.0)
        // A song of the user's own choosing that's skipped says less about where to go than a suggestion.
        return when (r.what) {
            "skip" -> -(if (r.via.isEmpty()) 0.5 else 1.0) * fresh
            "removed" -> -0.6 * fresh
            "left" -> -0.1 * fresh
            "done" -> 0.4 * (0.3 + 0.7 * fresh)
            "queued" -> 0.8 * (0.3 + 0.7 * fresh)
            "saved" -> 1.0 * (0.4 + 0.6 * fresh)
            else -> 0.0
        }
    }

    /** What each artist has going for or against them, from -0.6 to 0.4. */
    fun artists(l: List<Reaction>, now: Long, key: (String) -> String): Map<String, Double> =
        l.groupBy { key(it.artist) }.mapValues { (_, r) -> (r.sumOf { weight(it, now) } * 0.25).coerceIn(-0.6, 0.4) }

    /** Which directions went down well in this sitting, from -0.25 to 0.25. */
    fun ways(l: List<Reaction>, now: Long): Map<Way, Double> {
        val sum = HashMap<Way, Double>()
        for (r in l) if (now - r.at < SITTING) for (w in r.via.split(',')) Way.entries.firstOrNull { it.name == w }?.let { sum.merge(it, weight(r, now) * 0.1, Double::plus) }
        return sum.mapValues { it.value.coerceIn(-0.25, 0.25) }
    }

    /** Artists skipped twice in this sitting: enough for now. */
    fun enough(l: List<Reaction>, now: Long, key: (String) -> String): Set<String> =
        l.filter { it.what == "skip" && now - it.at < SITTING }.groupingBy { key(it.artist) }.eachCount().filterValues { it >= 2 }.keys

    // ---- Genres ----

    /** Too wide to say two artists are alike. */
    private val WIDE = setOf("electronic", "rock", "pop", "alternative", "indie", "dance", "hip hop", "rap", "soul", "world", "folk", "alternative rock", "indie rock", "pop rock", "experimental", "classical")

    /** How alike two artists' genres are, 0 to 1. Each: genre to how many said so. */
    fun alike(a: Map<String, Int>, b: Map<String, Int>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        fun norm(m: Map<String, Int>): Map<String, Double> { val top = m.values.max().toDouble(); return m.mapValues { (g, n) -> n / top * if (g in WIDE) 0.2 else 1.0 } }
        val x = norm(a); val y = norm(b)
        val shared = x.keys.intersect(y.keys).sumOf { minOf(x.getValue(it), y.getValue(it)) }
        return (shared / minOf(x.values.sum(), y.values.sum())).coerceIn(0.0, 1.0)
    }

    /** What a little-played song by an artist this much [alike] is: more of the same, next door, or neither (null). */
    fun direction(alike: Double): Way? = when { alike >= 0.45 -> Way.DEEP; alike >= 0.12 -> Way.NEAR; else -> null }

    /** Not songs to come across by chance: alternative takes, tapes of concerts, bits of songs. */
    private val SCRAPS = Regex("""(?i)\[(unknown|untitled|silence)[^\]]*\]|\b(take \d+|teaser|snippet|interview|interlude|skit|lyric video|instrumental|a ?cappella|acapella|karaoke|demo|rehearsal|outtake|soundcheck|multitrack|live (from|at|in|on)|bbc radio|commentary|megamix|continuous mix)\b|\b(19|20)\d\d-\d\d-\d\d|\d{8}|\((live|edit|radio edit|remix|mixed)\)""")
    fun scrap(title: String) = title.isBlank() || SCRAPS.containsMatchIn(title)

    // ---- Blocked artists ----

    private val JOIN = Regex("""(?i)\s*(?:,|;|/|&|\+|\bx\b|\band\b|\bwith\b|\bfeat\.?|\bft\.?|\bfeaturing\b|\bvs\.?)\s*""")
    private val GUEST = Regex("""(?i)[(\[]?\b(?:feat\.?|ft\.?|featuring|with)\s+([^)\]]+)""")
    /** Whether a blocked artist is on this song, by themselves, with others or as a guest. */
    fun blocked(artist: String, title: String, names: Set<String>): Boolean {
        if (names.isEmpty()) return false
        val no = names.mapTo(HashSet()) { Owned.norm(it) }
        val guests = GUEST.findAll("$artist $title").map { it.groupValues[1] }
        return (sequenceOf(artist) + guests).flatMap { sequenceOf(it) + it.split(JOIN).asSequence() }.any { Owned.norm(it).let { n -> n.isNotEmpty() && n in no } }
    }

    // ---- A round ----

    /** A song that could come next, with everything known about it. */
    class Option(val artist: String, val ways: Set<Way>, val sources: Int, val kept: Boolean, val novel: Boolean, val seedArtist: Boolean,
                 val sim: Double, val radio: Double, val match: Double, /** 1: hardly anyone has played it. */ val rare: Double, /** How often you did. */ val plays: Int, val starred: Boolean)

    /** How good a next song [o] is under [lean], before what was skipped and saved is counted in. */
    fun score(o: Option, lean: String): Double {
        val base = 0.25 * (o.sources.coerceAtMost(3) / 3.0) + 0.2 * o.sim + 0.15 * o.radio + 0.05 * o.match + if (o.starred) 0.1 else 0.0
        val unworn = 1.0 / (1 + o.plays)
        fun on(w: Way, v: Double) = if (w in o.ways) v else 0.0
        return base + when (lean) {
            // The library, the least worn of it first; then who they worked with.
            "Familiar" -> (if (o.kept) 0.15 + 0.35 * unworn else 0.0) + on(Way.COLLAB, 0.25) + 0.05 * (1 - o.rare)
            "Balanced" -> (if (o.kept) 0.05 + 0.25 * unworn else 0.0) + on(Way.COLLAB, 0.15) + on(Way.DEEP, 0.12) + 0.15 * o.rare
            else -> on(Way.DEEP, 0.25) + on(Way.NEAR, 0.15) + on(Way.COLLAB, 0.15) + 0.25 * o.rare - (if (o.kept) 0.3 else 0.0)
        }
    }

    /** The share of songs from the library, and of artists that are new, under [lean], moved a little by how those went down. */
    fun shares(lean: String, ways: Map<Way, Double>): Pair<Double, Double> {
        val (lib, new) = when (lean) { "Familiar" -> 0.67 to 0.15; "Balanced" -> 0.4 to 0.45; else -> 0.0 to 0.85 }
        val pull = (ways[Way.LIBRARY] ?: 0.0) - listOf(Way.DEEP, Way.NEAR, Way.SIMILAR).sumOf { ways[it] ?: 0.0 } / 3
        return if (lean == "Discover") lib to (new - pull * 0.4).coerceIn(0.6, 1.0) else (lib + pull).coerceIn(0.2, 0.9) to (new - pull).coerceIn(0.05, 0.8)
    }

    /**
     * Picks [n] one at a time, the best first: no artist twice or right after themselves, the seed
     * artists at most once, the library and new artists each getting about their share ([luck], 0 to 1,
     * settles the odd one, so it evens out over rounds), and not the same direction every time.
     */
    fun <T> round(options: List<Pair<T, Option>>, score: (Option) -> Double, lib: Double, new: Double, just: List<String>, key: (String) -> String, luck: Double, n: Int): List<T> {
        val left = options.map { Triple(it.first, it.second, score(it.second)) }.sortedByDescending { it.third }.toMutableList()
        val out = ArrayList<Triple<T, Option, Double>>()
        val used = just.toMutableSet()
        while (out.size < n && left.isNotEmpty()) {
            fun ok(o: Option) = key(o.artist) !in used && !(o.seedArtist && out.any { it.second.seedArtist })
            val wantKept = out.count { it.second.kept } < floor(lib * (out.size + 1) + luck * 0.999).toInt().coerceAtMost(Math.ceil(lib * n).toInt())
            val wantNew = !wantKept && out.count { it.second.novel } < floor(new * (out.size + 1) + luck * 0.999).toInt()
            val taken = out.flatMap { it.second.ways }
            fun worth(t: Triple<T, Option, Double>) = t.third - 0.15 * t.second.ways.count { it in taken && it != Way.LIBRARY && it != Way.RADIO }
            val fits = left.filter { ok(it.second) }
            val pick = (fits.filter { it.second.kept == wantKept && (wantKept || it.second.novel == wantNew) }.ifEmpty { fits.filter { it.second.kept == wantKept } }.ifEmpty { fits }).maxByOrNull(::worth) ?: break
            out += pick; left -= pick; used += key(pick.second.artist)
        }
        return out.map { it.first }
    }
}
