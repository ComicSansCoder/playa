package app.playa

import app.playa.data.Backup
import app.playa.ui.EdgeScroll
import app.playa.ui.Night
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class V11Test {
    @Test fun sealedBackupOpensOnlyWithItsPassword() {
        val text = """{"app":"Playa","playlists":[]}"""
        val sealed = JSONObject(Backup.seal(text, "hunter2"))
        assertTrue(sealed.getBoolean("sealed"))
        assertTrue("hunter2" !in sealed.toString() && "playlists" !in sealed.toString())
        assertEquals(text, Backup.open(sealed, "hunter2"))
        try { Backup.open(sealed, "wrong"); fail() } catch (e: Backup.WrongPassword) {}
    }

    @Test fun candleLightHasNoBlue() {
        val (r, g, b) = Night.rgb(1000)
        assertEquals(1f, r, 0.01f); assertTrue(g in 0.15f..0.35f); assertEquals(0f, b, 0.01f)
        val (_, _, b2) = Night.rgb(3400); assertTrue(b2 > 0.4f)
    }

    @Test fun edgeScrollRampsThenHoldsSteady() {
        val d = 2.75f
        assertEquals(0f, EdgeScroll.step(500f, 0f, 1000f, 1000, 16f, d), 0f)
        val start = EdgeScroll.step(990f, 0f, 1000f, 0, 16f, d)
        val mid = EdgeScroll.step(990f, 0f, 1000f, 200, 16f, d)
        val later = EdgeScroll.step(990f, 0f, 1000f, 2000, 16f, d)
        val laterStill = EdgeScroll.step(990f, 0f, 1000f, 5000, 16f, d)
        assertEquals(0f, start, 0.001f); assertTrue(mid in 0.001f..later); assertEquals(later, laterStill, 0.001f)
        assertTrue(EdgeScroll.step(10f, 0f, 1000f, 2000, 16f, d) < 0)
    }
}

class AutoplayNamesTest {
    private fun web(title: String, artist: String) = app.playa.data.Track.web("https://www.youtube.com/watch?v=x", title, artist, 0, null)
    @Test fun uploaderChannelIsNotTheArtist() =
        assertEquals("Chet Baker" to "Almost blue", app.playa.discover.Autoplay.named(web("Chet Baker - Almost blue", "SomeChannel")))
    @Test fun artistChannelRepeatsItself() =
        assertEquals("Miles Davis" to "Blue In Green", app.playa.discover.Autoplay.named(web("Miles Davis - Blue In Green (Official Audio)", "Miles Davis")))
    @Test fun topicChannelKeepsItsTitle() =
        assertEquals("Daphni" to "Ye Ye - Edit", app.playa.discover.Autoplay.named(web("Ye Ye - Edit", "Daphni - Topic")))
    @Test fun plainTitleKeepsChannel() =
        assertEquals("Burial" to "Archangel", app.playa.discover.Autoplay.named(web("Archangel", "Burial")))
}

class EqualiserTextTest {
    @Test fun bandsRoundTrip() {
        val b = app.playa.data.Settings.EqText.bands("3.0,-2.5,0,1", 10)
        assertEquals(10, b.size); assertEquals(3f, b[0], 0f); assertEquals(-2.5f, b[1], 0f); assertEquals(0f, b[9], 0f)
        assertEquals(10, app.playa.data.Settings.EqText.bands("", 10).size)
    }
    @Test fun presetsKeepTheirOrderAndNames() {
        val p = app.playa.data.Settings.EqText.presets("Night drive=1,2,3\nBass=6,4", 10)
        assertEquals(listOf("Night drive", "Bass"), p.keys.toList()); assertEquals(4f, p.getValue("Bass")[1], 0f)
    }
}
