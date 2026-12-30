package app.playa

import app.playa.data.Reaction
import app.playa.data.Settings
import app.playa.data.STARTS_OVER
import app.playa.discover.Taste
import app.playa.discover.Way
import app.playa.playback.Listening
import app.playa.playback.Needle
import app.playa.playback.Verdict
import app.playa.playback.Waveforms
import app.playa.ui.kindOf
import app.playa.ui.releaseLine
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** What 1.9.5 decides without the screen, the player or the network. */
class V195Test {
    /** Plays [secs] seconds on from where it is, told once a second. */
    private class Song(val len: Long) { var clock = 0L; var pos = 0L; val l = Listening(len, 0, 0)
        fun play(secs: Int) = apply { repeat(secs) { clock += 1000; pos += 1000; l.tick(clock, pos) } }
        fun jump(to: Long) = apply { clock += 200; pos = to; l.tick(clock, pos) } }

    @Test fun whatWasReallyHeard() {
        Song(240_000).play(240).let { assertEquals(240_000, it.l.heard); assertEquals(Verdict.DONE, it.l.verdict()) }
        // Jumped to the middle, left ten seconds later.
        Song(240_000).play(2).jump(120_000).play(10).let { assertEquals(12_000, it.l.heard); assertEquals(Verdict.SKIPPED, it.l.verdict()); assertFalse("not a listen", it.l.counts) }
        // Only the ending was heard: that isn't hearing it out.
        assertEquals(Verdict.SKIPPED, Song(240_000).jump(225_000).play(15).l.verdict())
        assertEquals(Verdict.LEFT, Song(240_000).play(100).l.verdict()); assertTrue(Song(240_000).play(30).l.counts)
        assertEquals("back and forth, but heard out", Verdict.DONE, Song(240_000).play(150).jump(100_000).play(138).l.verdict())
        assertEquals("a short one", Verdict.DONE, Song(40_000).play(38).l.verdict()); assertEquals("nearly all of a short one isn't a skip", Verdict.LEFT, Song(40_000).play(22).l.verdict())
        // Paused for an hour: nothing heard.
        Song(240_000).play(20).also { it.clock += 3_600_000; it.l.tick(it.clock, it.pos) }.play(5).let { assertEquals(25_000, it.l.heard) }
    }

    private val now = 100L * Taste.DAY
    private fun said(what: String, artist: String, days: Double = 0.0, via: String = "RADIO") = Reaction(0, "web:$artist", artist, "x", what, via, now - (days * Taste.DAY).toLong())
    private val key = { s: String -> s.lowercase() }

    @Test fun skipsFadeAndAreForgotten() {
        fun w(d: Double) = Taste.weight(said("skip", "A", d), now)
        assertEquals(-1.0, w(0.0), 0.001); assertTrue(w(1.0) < w(7.0)); assertEquals(0.0, w(14.0), 0.001); assertEquals(0.0, w(40.0), 0.001)
        assertTrue("saves last", Taste.weight(said("saved", "A", 40.0), now) > 0.3)
        assertTrue("your own song skipped says less", Taste.weight(said("skip", "A", 0.0, ""), now) > w(0.0))
        val who = Taste.artists(listOf(said("skip", "A"), said("saved", "B"), said("skip", "C", 20.0)), now, key)
        assertTrue(who.getValue("a") < 0); assertTrue(who.getValue("b") > 0); assertEquals(0.0, who.getValue("c"), 0.001)
        assertEquals(setOf("a"), Taste.enough(listOf(said("skip", "A"), said("skip", "A", 0.05), said("skip", "B"), said("skip", "D", 1.0), said("skip", "D", 1.1)), now, key))
        val ways = Taste.ways(listOf(said("skip", "A", 0.0, "NEAR"), said("saved", "B", 0.0, "DEEP,COLLAB"), said("skip", "C", 2.0, "RADIO")), now)
        assertTrue(ways.getValue(Way.NEAR) < 0); assertTrue(ways.getValue(Way.DEEP) > 0); assertFalse("another day's sitting", Way.RADIO in ways)
    }

    @Test fun genresTellWhatIsClose() {
        val burial = mapOf("future garage" to 15, "dubstep" to 14, "ambient" to 7, "electronic" to 6, "2-step" to 4, "uk garage" to 3)
        val daft = mapOf("electronic" to 42, "house" to 22, "french house" to 20, "dance" to 6, "disco" to 4)
        val swift = mapOf("pop" to 60, "country pop" to 20, "synth-pop" to 25, "folk" to 10); val kimbie = mapOf("dubstep" to 6, "electronic" to 9, "future garage" to 5, "ambient" to 2)
        val justice = mapOf("electronic" to 30, "french house" to 9, "house" to 8, "electro house" to 12); val hecker = mapOf("ambient" to 20, "drone" to 15, "electronic" to 12)
        assertEquals(Way.DEEP, Taste.direction(Taste.alike(burial, kimbie))); assertEquals(Way.DEEP, Taste.direction(Taste.alike(daft, justice)))
        assertEquals("next door", Way.NEAR, Taste.direction(Taste.alike(burial, hecker)))
        assertNull("neither", Taste.direction(Taste.alike(daft, swift))); assertNull(Taste.direction(Taste.alike(burial, swift)))
        for (x in listOf("Beautiful Day (take 1)", "1997-06-29: BBC Radio 1", "[unknown]", "Almost Home (teaser)", "Hotel California (live at the Forum)", "Glue Song (instrumental)", "Thieverycorp2008-07-04d1 live at DC", "")) assertTrue(x, Taste.scrap(x))
        for (x in listOf("Take On Me", "Live Forever", "Archangel", "1979", "Demons", "Intro", "Alive")) assertFalse(x, Taste.scrap(x))
    }

    @Test fun blockedArtists() {
        val no = setOf("Burial", "Simon & Garfunkel")
        assertTrue(Taste.blocked("Burial", "Archangel", no)); assertTrue(Taste.blocked("Four Tet & Burial", "Moth", no)); assertTrue(Taste.blocked("Four Tet", "Nova (feat. Burial)", no)); assertTrue(Taste.blocked("Simon & Garfunkel", "America", no))
        assertFalse("another name", Taste.blocked("Burial Hex", "X", no)); assertFalse(Taste.blocked("Paul Simon", "Graceland", no)); assertFalse(Taste.blocked("Burial", "X", emptySet()))
        val dir = java.nio.file.Files.createTempDirectory("s").toFile(); val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        val s = Settings(androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(STARTS_OVER, scope = scope) { java.io.File(dir, "s.preferences_pb") }, kotlinx.coroutines.CoroutineScope(scope.coroutineContext + kotlinx.coroutines.Dispatchers.Unconfined))
        s.setBlocked("Burial", true); s.setBlocked("burial", true); assertEquals(setOf("burial"), s.blocked.value); s.setBlocked("BURIAL", false); assertTrue(s.blocked.value.isEmpty())
    }

    private fun option(artist: String, kept: Boolean = false, novel: Boolean = !kept, plays: Int = 0, rare: Double = 0.5, seed: Boolean = false, vararg ways: Way) =
        Taste.Option(artist, (ways.toList() + if (kept) listOf(Way.LIBRARY) else emptyList()).toSet(), 1, kept, novel, seed, 0.5, 0.0, 0.0, rare, plays, false)
    private fun rounds(lean: String, options: List<Taste.Option>, n: Int = 300): List<List<Taste.Option>> { val (lib, new) = Taste.shares(lean, emptyMap())
        return (0 until n).map { i -> Taste.round(options.map { it to it }, { Taste.score(it, lean) + (it.hashCode() * 31 + i * 7919).mod(1000) / 1000.0 * 0.06 }, lib, new, emptyList(), key, i / n.toDouble(), 3) } }

    /** Each setting really looks somewhere else. */
    @Test fun theThreeSettingsDiffer() {
        val pool = (1..12).map { option("own$it", kept = true, plays = it * 2) } + option("worn", kept = true, plays = 60) + option("fresh", kept = true, plays = 0) +
            (1..8).map { option("deep$it", rare = 0.9, ways = arrayOf(Way.DEEP)) } + (1..8).map { option("near$it", rare = 0.9, ways = arrayOf(Way.NEAR)) } +
            (1..5).map { option("mate$it", ways = arrayOf(Way.COLLAB)) } + (1..10).map { option("hit$it", rare = 0.1, ways = arrayOf(Way.RADIO)) }
        fun share(r: List<List<Taste.Option>>, f: (Taste.Option) -> Boolean) = r.flatten().count(f) / r.flatten().size.toDouble()
        val fam = rounds("Familiar", pool); val bal = rounds("Balanced", pool); val dis = rounds("Discover", pool)
        for (r in fam + bal + dis) { assertEquals(3, r.size); assertEquals("no artist twice", 3, r.map { it.artist }.toSet().size) }
        assertEquals(0.67, share(fam) { it.kept }, 0.08); assertEquals(0.4, share(bal) { it.kept }, 0.08); assertEquals(0.0, share(dis) { it.kept }, 0.001)
        assertTrue("the least played of the library", share(fam) { it.artist == "fresh" } > share(fam) { it.artist == "worn" }); assertEquals(0.0, share(fam) { it.artist == "worn" }, 0.01)
        assertTrue(share(dis) { Way.DEEP in it.ways || Way.NEAR in it.ways } > 0.7); assertTrue(dis.count { r -> r.map { it.ways }.toSet().size > 1 } > dis.size / 2)
        // Skipping what's from the library in Balanced leaves less of it, but some.
        val (less, _) = Taste.shares("Balanced", mapOf(Way.LIBRARY to -0.25)); assertTrue(less in 0.19..0.3)
        assertEquals("only what there is", 1, Taste.round(listOf(option("a") to option("a")).map { it.first to it.second }, { 1.0 }, 0.5, 0.5, listOf("b"), key, 0.5, 3).size)
        assertEquals("not right after themselves", 0, Taste.round(listOf(1 to option("a")), { 1.0 }, 0.5, 0.5, listOf("a"), key, 0.5, 3).size)
    }

    /** A point every three quarters of a second, whatever the length: every song slides at one speed. */
    @Test fun waveformsKeepTime() {
        assertEquals(320, Waveforms.points(240_000)); assertEquals(4800, Waveforms.points(3_600_000)); assertEquals(8, Waveforms.points(0))
        val up = Waveforms.resample(FloatArray(100) { it / 100f }, 400); assertEquals(400, up.size); assertTrue((1 until 400).all { up[it] >= up[it - 1] - 1e-4f })
        assertEquals(50, Waveforms.resample(FloatArray(1800) { abs(sin(it / 50f)) }, 50).size)
    }

    /** The scratch: nothing while the hand rests, backwards when it goes back, never a squeak, never a bang. */
    @Test fun theNeedleFollowsTheHand() {
        val rate = 32_000; val len = rate * 120L
        fun needle(f: Double = 200.0) = Needle(rate) { i -> if (i in 0 until len) (0.8 * sin(2 * PI * f * i / rate)).toFloat() else null }
        fun crossings(x: List<Float>) = (1 until x.size).count { x[it - 1] < 0 && x[it] >= 0 }
        fun run(n: Needle, blocks: Int, from: Double, perBlock: Double): List<Float> { val out = ArrayList<Float>(); val b = FloatArray(512); var h = from; repeat(blocks) { h += perBlock; n.turn(b, h); out += b.toList() }; return out }
        val start = rate * 60.0
        val still = needle().also { it.put(start) }.let { run(it, 60, start, 0.0) }; assertTrue(still.all { abs(it) < 1e-3 })
        val one = needle().also { it.put(start) }.let { run(it, 125, start, 512.0) }; assertEquals("at its own speed it's the song", 200.0 * 2, crossings(one).toDouble(), 12.0); assertTrue(one.takeLast(4000).maxOf { abs(it) } > 0.6)
        val back = needle().also { it.put(start) }.let { run(it, 125, start, -512.0) }; assertTrue(back.takeLast(4000).maxOf { abs(it) } > 0.6)
        val fast = needle().also { it.put(start) }.let { run(it, 40, start, 512.0 * 40) }
        val hz = crossings(fast) / (fast.size / rate.toDouble()); assertTrue("40 times as fast sounds about four times as high: $hz", hz in 600.0..1100.0)
        for (x in listOf(one, back, fast)) { assertTrue(x.maxOf { abs(it) } <= 0.9f); assertTrue("no clicks", (1 until x.size).maxOf { abs(x[it] - x[it - 1]) } < 0.25f) }
        assertEquals(-Needle.audible(20.0), Needle.audible(-20.0), 1e-9); assertEquals(1.0, Needle.audible(1.0), 1e-9); assertTrue(Needle.audible(100.0) < 5.5)
        val off = Needle(rate) { null }.also { it.put(start) }.let { run(it, 20, start, 900.0) }; assertTrue("not read yet: silence", off.all { it == 0f })
    }

    @Test fun albumLines() {
        assertEquals("LP · 6 Oct 2017", releaseLine("Album", "2017-10-06")); assertEquals("EP · Feb 2010", releaseLine("EP", "2010-02")); assertEquals("Single", releaseLine("Single", "")); assertEquals("2001", releaseLine(null, "2001")); assertNull(kindOf("Release"))
    }
}
