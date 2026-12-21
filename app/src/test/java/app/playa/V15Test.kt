package app.playa

import app.playa.data.Names
import app.playa.data.Owned
import app.playa.data.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class V15Test {
    private fun file(title: String, artist: String, ms: Long) = Track("local:$title", "content://x/$title", title, artist, durationMs = ms)
    private fun web(title: String, artist: String, ms: Long) = Track.web("https://www.youtube.com/watch?v=" + title.hashCode(), title, artist, ms, null)
    private fun lib(vararg t: Track) = t.groupBy { Owned.norm(it.title) }

    @Test fun sameRecordingMatches() {
        val f = file("Planet", "Four Tet", 300_000)
        assertNotNull(Owned.match(web("Planet", "Four Tet - Topic", 302_000), lib(f)))
        assertNotNull(Owned.match(web("Four Tet - Planet (Official Audio)", "SomeChannel", 301_000), lib(f)))
    }

    @Test fun otherVersionsDont() {
        val f = file("Planet", "Four Tet", 300_000)
        assertNull("live", Owned.match(web("Planet (Live at Funkhaus)", "Four Tet", 301_000), lib(f)))
        assertNull("remix", Owned.match(web("Planet (Daphni Remix)", "Four Tet", 300_000), lib(f)))
        assertNull("a live stream has no length", Owned.match(web("Planet", "Four Tet", 0), lib(f)))
        assertNull("length", Owned.match(web("Planet", "Four Tet", 420_000), lib(f)))
        // The file is the live one: the studio stream isn't it either.
        assertNull(Owned.match(web("Money", "Pink Floyd", 383_000), lib(file("Money (Live)", "Pink Floyd", 384_000))))
        // "Original Mix" is just the track.
        assertNotNull(Owned.match(web("Bias", "Floating Points", 380_000), lib(file("Bias (Original Mix)", "Floating Points", 381_000))))
    }

    @Test fun fileNames() {
        assertEquals(Triple("Ye", "Jesus Lord, Pt. 2", 2), Names.fromFileName("Ye - Donda - 02.02 - Jesus Lord, Pt. 2.flac"))
        assertEquals(Triple("Aphex Twin", "Mt Saint Michel + Saint Michaels Mount", 10), Names.fromFileName("Aphex Twin_Drukqs_01-10_Mt Saint Michel + Saint Michaels Mount.flac"))
        assertEquals(Triple(null, "Cuss Cuss", 3), Names.fromFileName("03 - Cuss Cuss.flac"))
        assertEquals(Triple(null, "Outro", 16), Names.fromFileName("16. Outro.flac"))
        assertEquals(Triple("Lipps, Inc", "Funkytown", 0), Names.fromFileName("Lipps, Inc - Funkytown.flac"))
        assertEquals(Triple(null, "4 bit 9d api+e+6", 0), Names.fromFileName("4 bit 9d api+e+6.mp3"))
        assertEquals(Triple(null, "1980's (1999 Mix)", 2), Names.fromFileName("02. 1980's (1999 Mix).flac"))
    }

    @Test fun streamNames() {
        assertEquals("Jim Hall" to "Concierto De Aranjuez", Names.stream(web("Jim Hall - Concierto De Aranjuez", "Adan Karlı", 1)))
        assertEquals("Burial" to "Archangel", Names.stream(web("Archangel (Official Video)", "Burial - Topic", 1)))
        assertEquals("Kanye West" to "Believe What I Say", Names.stream(web("Kanye West - Believe What I Say (Audio)", "KanyeWestVEVO", 1)))
        assertEquals("Stevie Wonder" to "Pastime Paradise", Names.stream(web("Stevie Wonder-Pastime Paradise", "SpartanVc", 1)))
        assertEquals("Wu" to "Tang Clan", Names.stream(web("Wu - Tang Clan", "x", 1)))
        assertEquals("x" to "Wu-Tang Clan Ain't Nuthing ta F' Wit", Names.stream(web("Wu-Tang Clan Ain't Nuthing ta F' Wit", "x", 1)))
        assertEquals("Fred again.." to "Marea (we’ve lost dancing)", Names.stream(web("Marea (we’ve lost dancing)", "Fred again..", 1)))
    }
}
