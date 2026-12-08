package app.playa

import app.playa.data.Track
import app.playa.discover.Discovery
import app.playa.discover.MixRanker
import app.playa.discover.Sound
import app.playa.discover.SoundMath
import app.playa.discover.Words
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

class SmartMixTest {
    private val rate = SoundMath.RATE

    /** Notes (MIDI numbers) held together, with a soft click every beat at [bpm]. */
    private fun music(notes: List<Int>, bpm: Double, seconds: Int = 20, seed: Int = 1): FloatArray {
        val rnd = Random(seed)
        val n = rate * seconds
        val beat = (rate * 60 / bpm)
        return FloatArray(n) { i ->
            val t = i.toDouble() / rate
            var v = 0.0
            for (m in notes) v += 0.12 * sin(2 * PI * 440 * 2.0.pow((m - 69) / 12.0) * t)
            val sinceBeat = i % beat
            if (sinceBeat < rate * 0.02) v += 0.5 * (rnd.nextDouble() * 2 - 1) * (1 - sinceBeat / (rate * 0.02))
            v.toFloat()
        }
    }

    @Test fun fftMatchesPlainDft() {
        val rnd = Random(7)
        val x = DoubleArray(16) { rnd.nextDouble() - 0.5 }
        val re = x.copyOf(); val im = DoubleArray(16)
        SoundMath.fft(re, im)
        for (k in 0 until 16) {
            var r = 0.0; var i = 0.0
            for (n in 0 until 16) { r += x[n] * cos(2 * PI * k * n / 16); i -= x[n] * sin(2 * PI * k * n / 16) }
            assertEquals(r, re[k], 1e-9); assertEquals(i, im[k], 1e-9)
        }
    }

    @Test fun findsTempo() {
        for (bpm in listOf(90.0, 120.0, 140.0)) {
            val s = SoundMath.analyse(music(listOf(57, 61, 64), bpm))!!
            assertTrue("$bpm read as ${s.bpm}", abs(s.bpm - bpm) / bpm < 0.04)
        }
    }

    @Test fun findsKey() {
        // A major: A, C#, E and the scale's D and B, the root loudest.
        val aMajor = SoundMath.analyse(music(listOf(57, 57, 61, 64, 69, 62, 71), 100.0))!!
        assertEquals(9, aMajor.key); assertEquals(false, aMajor.minor)
        // C minor: C, E flat, G, with F and B flat.
        val cMinor = SoundMath.analyse(music(listOf(48, 48, 51, 55, 60, 53, 58), 100.0))!!
        assertEquals(0, cMinor.key); assertEquals(true, cMinor.minor)
    }

    @Test fun alikeSoundsScoreHigher() {
        val a = SoundMath.analyse(music(listOf(57, 61, 64), 120.0, seed = 1))!!
        val b = SoundMath.analyse(music(listOf(57, 61, 64, 69), 121.0, seed = 2))!!
        val c = SoundMath.analyse(music(listOf(51, 54, 58), 76.0, seed = 3))!!
        assertTrue(SoundMath.similarity(a, b) > SoundMath.similarity(a, c) + 0.15)
        // Half time feels the same.
        assertTrue(SoundMath.tempoMatch(140.0, 70.0) > 0.95)
        assertTrue(SoundMath.tempoMatch(120.0, 100.0) < 0.2)
    }

    @Test fun silenceIsNotAnalysed() {
        assertEquals(null, SoundMath.analyse(FloatArray(rate * 20)))
        assertEquals(null, SoundMath.analyse(FloatArray(rate * 2) { 0.5f }))
    }

    @Test fun sharedWordsScoreHigher() {
        val seed = "Rain on the harbour, rain on the lighthouse, salt in the harbour air"
        val sim = Words.similarity(seed, mapOf(
            "sea" to "The lighthouse keeper watches the harbour in the rain",
            "party" to "Dance all night, the party never stops, dance dance",
            "none" to "",
        ))
        assertTrue(sim.getValue("sea") > sim.getValue("party"))
        assertTrue("none" !in sim)
        assertEquals(emptyMap<String, Double>(), Words.similarity("", mapOf("a" to "words here")))
    }

    private fun sound(bpm: Double, key: Int) = Sound(bpm, key, false, 0.8, List(12) { if (it == key) 0.3 else 0.7 / 11 }, -14.0, 1500.0)

    @Test fun ranksCloseTracksFirstAndSpacesArtists() {
        val seed = sound(120.0, 9)
        val c = listOf(
            MixRanker.Candidate("far", "X", 0, sound(75.0, 3), null),
            MixRanker.Candidate("close1", "Y", 1, sound(120.0, 9), null),
            MixRanker.Candidate("close2", "Y - Topic", 2, sound(121.0, 9), null),
            MixRanker.Candidate("mid", "Z", 3, sound(118.0, 4), null),
        )
        val order = MixRanker.order(c, MixRanker.scores(seed, c))
        assertEquals("close1", order.first())
        // The same artist twice running is avoided while there's something else.
        assertTrue(order.indexOf("close2") - order.indexOf("close1") > 1)
        assertEquals(c.size, order.size)
    }

    @Test fun theSeedsArtistDoesntCrowdTheStart() {
        val seed = sound(120.0, 9)
        // Six close tracks by the seed's artist, twelve a little further by others.
        val c = (0 until 6).map { MixRanker.Candidate("a$it", if (it % 2 == 0) "Four Tet" else "Four Tet - Topic", it, sound(120.0 + it * 0.1, 9), null) } +
            (0 until 12).map { MixRanker.Candidate("o$it", "Other $it", 6 + it, sound(112.0, 4), null) }
        val order = MixRanker.order(c, MixRanker.scores(seed, c), before = listOf("FourTetVEVO"))
        val byFourTet = order.map { it.startsWith("a") }
        // Not right after the seed, and never within ARTIST_GAP of each other while others are left.
        val at = byFourTet.indices.filter { byFourTet[it] }
        // The seed counts: not in the first ARTIST_GAP, then ARTIST_GAP others between each.
        assertEquals(MixRanker.ARTIST_GAP, at.first())
        assertTrue(at.zipWithNext().take(2).all { (x, y) -> y - x > MixRanker.ARTIST_GAP })
        assertEquals(c.size, order.size)
        assertEquals(c.map { it.key }.toSet(), order.toSet())
    }

    @Test fun artistKeysMatchTheMainArtist() {
        val k = MixRanker.artistKey("Four Tet")
        listOf("Four Tet - Topic", "FourTetVEVO", "Four Tet, Burial", "Four Tet & Thom Yorke", "four tet feat. Ellie", "Four Tet x Skrillex").forEach {
            assertEquals(it, k, MixRanker.artistKey(it))
        }
        assertTrue(MixRanker.artistKey("Burial") != k)
    }

    @Test fun arrangeMovesOnlyMixTracksAfterThePlayingOne() {
        val q = listOf("played", "now", "a", "mine", "b", "c")
        // "now" is playing (1); "mine" was added by hand and keeps its place.
        assertEquals(listOf("played", "now", "c", "mine", "a", "b"), MixRanker.arrange(q, 1, listOf("c", "a", "b")))
        // Unknown and missing keys are ignored; nothing is lost.
        val r = MixRanker.arrange(q, 1, listOf("zzz", "b", "played"))
        assertEquals(q.sorted(), r.sorted())
        assertEquals(q, r)
    }

    @Test fun wildCardHelpers() {
        // Spread 3 among 9: after the 2nd, (one inserted) 5th, 7th… each counting earlier inserts.
        assertEquals(listOf(2, 5, 8), Discovery.spread(9, 3))
        assertEquals(emptyList<Int>(), Discovery.spread(9, 0))
        assertEquals(listOf(0, 1), Discovery.spread(0, 2))
        val g = Discovery.pickGenres(listOf("dub techno", "polka", "free jazz", "techno", "zydeco"), listOf("Techno", "ambient"), 10, Random(1))
        assertEquals(setOf("polka", "free jazz", "zydeco"), g.toSet())
        assertEquals(listOf("C", "D", "E"), Discovery.weaker(listOf("A", "B", "C", "D", "E")))
        fun t(k: String) = Track.web("https://x/$k", k, "a", 0, null)
        val picked = Discovery.pickLessPlayed(listOf(t("huge") to 90_000_000L, t("small") to 5_000L), Random(3))
        assertEquals("small", picked!!.title)
        assertEquals("a", Discovery.key("A - Topic"))
    }
}
