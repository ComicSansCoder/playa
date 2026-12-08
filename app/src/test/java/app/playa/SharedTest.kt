package app.playa

import app.playa.importer.SharedSync
import app.playa.ui.PaletteDither
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedTest {
    @Test fun linksAreTidied() {
        assertEquals("spotify" to "https://open.spotify.com/playlist/37i9dQZF1DX5Ejj0EkURtP",
            SharedSync.tidy("check this https://open.spotify.com/playlist/37i9dQZF1DX5Ejj0EkURtP?si=abc123 !"))
        assertEquals("spotify" to "https://open.spotify.com/playlist/37i9dQZF1DX5Ejj0EkURtP",
            SharedSync.tidy("https://open.spotify.com/intl-de/playlist/37i9dQZF1DX5Ejj0EkURtP"))
        assertEquals("spotify" to "https://open.spotify.com/playlist/37i9dQZF1DX5Ejj0EkURtP", SharedSync.tidy("spotify:playlist:37i9dQZF1DX5Ejj0EkURtP"))
        assertEquals("youtube" to "https://music.youtube.com/playlist?list=PLabc_DEF-123",
            SharedSync.tidy("https://music.youtube.com/playlist?list=PLabc_DEF-123&si=x"))
        assertEquals("youtube" to "https://www.youtube.com/playlist?list=PLabc",
            SharedSync.tidy("https://www.youtube.com/watch?v=abc&list=PLabc&index=2"))
        assertEquals("apple", SharedSync.tidy("https://music.apple.com/us/playlist/chill/pl.u-abc123")?.first)
        // Tracks, albums and other sites aren't playlists.
        assertNull(SharedSync.tidy("https://open.spotify.com/track/37i9dQZF1DX5Ejj0EkURtP"))
        assertNull(SharedSync.tidy("https://open.spotify.com/album/37i9dQZF1DX5Ejj0EkURtP"))
        assertNull(SharedSync.tidy("https://evil.example/open.spotify.com"))
        assertNull(SharedSync.tidy(""))
    }

    @Test fun spotifyEmbedSongs() {
        val e = JSONObject("""{"name":"X","trackList":[
            {"uri":"spotify:track:AAA","title":"Hey Ya!","subtitle":"OutKast","duration":235213},
            {"uri":"spotify:track:BBB","title":"Rich Girl","subtitle":"Gwen Stefani, Eve","duration":236000},
            {"uri":"spotify:track:CCC","title":"","subtitle":"Nobody","duration":1}]}""")
        val songs = app.playa.importer.SharedSites.parseSpotifyEmbed(e)
        assertEquals(2, songs.size)
        assertEquals("AAA", songs[0].id)
        assertEquals("Gwen Stefani, Eve", songs[1].artist)
        assertEquals(236000L, songs[1].durationMs)
    }

    @Test fun coverPaletteIsMeanMedianAndTwoModes() {
        val red = 0xFFD02020.toInt(); val blue = 0xFF2030C0.toInt(); val cream = 0xFFF0E8D0.toInt()
        val n = 40
        // Half red, a third blue, the rest cream: red and blue are the two commonest.
        val px = IntArray(n * n) { i -> val x = i % n; when { x < 20 -> red; x < 33 -> blue; else -> cream } }
        val pal = PaletteDither.palette(px).toList()
        assertEquals(4, pal.size)
        fun ch(c: Int, s: Int) = c shr s and 255
        val mean = listOf(16, 8, 0).map { s -> px.sumOf { ch(it, s) } / px.size }
        val median = listOf(16, 8, 0).map { s -> px.map { ch(it, s) }.sorted()[px.size / 2] }
        fun has(c: List<Int>) = pal.any { p -> listOf(16, 8, 0).withIndex().all { (k, s) -> kotlin.math.abs(ch(p, s) - c[k]) <= 1 } }
        assertTrue("mean $mean in $pal", has(mean))
        assertTrue("median $median in $pal", has(median))
        assertTrue(red in pal); assertTrue(blue in pal)
        assertTrue(cream !in pal)
        val out = PaletteDither.dither(px, n, n, pal.toIntArray())
        assertTrue(out.all { it in pal })
        // A one-colour picture still dithers (to that colour).
        val flat = IntArray(64) { red }
        val fp = PaletteDither.palette(flat)
        assertTrue(PaletteDither.dither(flat, 8, 8, fp).all { it == red })
    }
}
