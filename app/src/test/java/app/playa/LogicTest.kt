package app.playa

import app.playa.data.Settings
import app.playa.tagger.MusicBrainz
import app.playa.tagger.PicardScript
import app.playa.tagger.TagSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    private val script = Settings.DEFAULT_SCRIPT
    private val base = TagSet(title = "So What", artist = "Miles Davis", album = "Kind of Blue", albumArtist = "Miles Davis",
        date = "1959-08-17", track = 1, trackTotal = 5, disc = 1, discTotal = 1)

    @Test fun albumTrack() = assertEquals("Miles Davis/1959 - Kind of Blue/01 So What", PicardScript.render(script, base))

    @Test fun multiDisc() = assertEquals("Miles Davis/1959 - Kind of Blue/2-03 So What",
        PicardScript.render(script, base.copy(disc = 2, discTotal = 2, track = 3)))

    @Test fun manyDiscs() = assertEquals("Miles Davis/1959 - Kind of Blue/04-03 So What",
        PicardScript.render(script, base.copy(disc = 4, discTotal = 12, track = 3)))

    @Test fun compilation() = assertEquals("Various Artists/2001 - Jazz Hits/07 Miles Davis - So What",
        PicardScript.render(script, base.copy(albumArtist = "Various Artists", album = "Jazz Hits", date = "2001", track = 7, multiArtist = true)))

    // No album artist: Picard's script puts a standalone track straight in the artist folder.
    @Test fun standalone() = assertEquals("Miles Davis/1959 - So What",
        PicardScript.render(script, base.copy(albumArtist = "", track = null)))

    @Test fun slashesInValuesDontMakeFolders() = assertEquals("AC_DC/1980 - Back In Black/06 Back_In Black",
        PicardScript.render(script, TagSet(title = "Back/In Black", artist = "AC/DC", albumArtist = "AC/DC", album = "Back In Black", date = "1980", track = 6)))

    @Test fun titleMatching() {
        assertTrue(MusicBrainz.similarity("01 - So What (Remastered)", "So What") > 0.95)
        assertTrue(MusicBrainz.similarity("Blue in Green", "Freddie Freeloader") < 0.5)
    }
}

class LinkParseTest {
    @Test fun lines() = org.junit.Assert.assertEquals(
        listOf("https://www.youtube.com/watch?v=aaa", "https://soundcloud.com/x/y"),
        app.playa.importer.NewPipeImport.links("My list\nhttps://www.youtube.com/watch?v=aaa\n\nhttps://soundcloud.com/x/y,\nhttps://www.youtube.com/watch?v=aaa"))

    @Test fun watchVideos() = org.junit.Assert.assertEquals(
        listOf("https://www.youtube.com/watch?v=a1", "https://www.youtube.com/watch?v=b2"),
        app.playa.importer.NewPipeImport.links("https://www.youtube.com/watch_videos?video_ids=a1,b2"))
}

class LrcTest {
    @Test fun parsesStampsAndFractions() {
        val l = app.playa.lyrics.LyricsFinder.parseLrc("[ar:Someone]\n[00:01.50]one\n[01:02.345]two\n[00:10][00:20]both")
        org.junit.Assert.assertEquals(listOf(1500L, 10_000L, 20_000L, 62_345L), l.map { it.ms })
        org.junit.Assert.assertEquals(listOf("one", "both", "both", "two"), l.map { it.text })
    }
}

class OwnedTest {
    private fun local(title: String, artist: String, ms: Long = 200_000) = app.playa.data.Track("local:$title", "content://x/$title", title, artist, durationMs = ms)
    private val lib = listOf(local("Wallowa", "Wapato"), local("So What", "Miles Davis", 562_000), local("Intro", "The xx", 128_000))
        .groupBy { app.playa.data.Owned.norm(it.title) }
    private fun web(title: String, artist: String, ms: Long = 200_000) = app.playa.data.Track.web("https://youtu.be/$title", title, artist, ms, null)

    @Test fun matchesTopicChannels() { assertEquals("Wallowa", app.playa.data.Owned.match(web("Wallowa", "Wapato - Topic", 203_000), lib)?.title) }
    @Test fun matchesArtistDashTitleVideos() { assertEquals("So What", app.playa.data.Owned.match(web("Miles Davis - So What (Official Audio)", "MilesDavisVEVO", 560_000), lib)?.title) }
    @Test fun rejectsOtherArtists() { assertEquals(null, app.playa.data.Owned.match(web("Intro", "M83", 128_000), lib)) }
    @Test fun rejectsDifferentLengths() { assertEquals(null, app.playa.data.Owned.match(web("So What", "Miles Davis", 300_000), lib)) }
}

class DitherTest {
    @Test fun midGreyIsAboutHalfWhite() {
        val n = 32
        val bits = app.playa.ui.Dither.atkinson(FloatArray(n * n) { 0.5f }, n, n)
        val white = bits.count { it } / (n * n).toFloat()
        assertTrue("got $white", white in 0.4f..0.6f)
    }
    @Test fun blackStaysBlack() { assertTrue(app.playa.ui.Dither.atkinson(FloatArray(64) { 0f }, 8, 8).none { it }) }
}
