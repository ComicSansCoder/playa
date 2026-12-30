package app.playa

import app.playa.data.Album
import app.playa.data.Track
import app.playa.discover.Artists
import app.playa.discover.Release
import app.playa.tagger.ReleaseTrack
import app.playa.tagger.TagSet
import app.playa.ui.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** What 1.9.4 decides without the screen. */
class V194Test {
    private fun file(id: String, title: String, no: Int = 0, ms: Long = 200_000, album: Long = 1, artist: String = "Daft Punk", disc: Int = 1) =
        Track("local:$id", id, title, artist, "A$album", ms, albumId = album, trackNo = no, discNo = disc)
    private fun web(title: String, ms: Long = 200_000) = Track.web("https://y/$title", title, "Daft Punk", ms, null)
    private fun album(id: Long, artist: String, t: List<Track>, name: String = "A$id", year: Int = 2001) = Album(id, name, artist, "", t, year)
    private fun named(title: String, no: Int) = ReleaseTrack(TagSet(title = title, track = no, disc = 1), 200_000)

    /** Before: any swipe that began a little to the side was taken from the one that closes Now Playing. */
    @Test fun downWinsUnlessClearlySideways() {
        val slop = 21f
        assertNull(swipeOf(3f, 5f, slop)); assertNull("still too short to be sideways", swipeOf(28f, 5f, slop))
        assertEquals(false, swipeOf(0f, 30f, slop)); assertEquals(false, swipeOf(30f, 24f, slop)); assertEquals(false, swipeOf(-25f, 22f, slop))
        assertEquals(true, swipeOf(60f, 10f, slop)); assertEquals(true, swipeOf(-90f, -20f, slop))
        // A thumb's arc: sideways first, then down.
        assertEquals(false, listOf(8f to 2f, 20f to 9f, 32f to 24f, 38f to 80f).firstNotNullOfOrNull { (x, y) -> swipeOf(x, y, slop) })
        assertEquals(true, listOf(10f to 1f, 30f to 4f, 70f to 9f).firstNotNullOfOrNull { (x, y) -> swipeOf(x, y, slop) })
    }

    @Test fun songsCountOnce() {
        val a = file("a.mp3", "One More Time", ms = 320_000); val b = file("b.flac", "One More Time", ms = 318_000); val live = file("c.mp3", "One More Time (Live)", ms = 320_000)
        val s = web("One More Time", 321_000); val long = file("d.mp3", "One More Time", ms = 480_000)
        val once = songsOnce(listOf(a, b, live, s, long))
        assertEquals(3, once.size); assertEquals("the lossless copy stands for it", listOf(b, a, s), once[0])
        assertEquals("few songs need no picking", emptyList<Track>(), mostHeard(once, mapOf(a.key to 9)))
        val many = songsOnce((1..8).map { file("$it.mp3", "Song number $it") } + a + s)
        assertEquals("plays of a stream and its file add up", listOf(a.key, "local:3.mp3"), mostHeard(many, mapOf(a.key to 2, s.key to 2, "local:3.mp3" to 3, "x" to 50)).map { it.key })
    }

    @Test fun otherSongsGatherByAlbum() {
        val own = (1..3).map { file("o$it.mp3", "Own $it", it) }
        val tron = (1..4).map { file("t$it.mp3", "Tron $it", it, album = 2) }; val single = file("s.mp3", "Alone", album = 3); val stream = web("Streamed")
        val a1 = album(1, "Daft Punk", own); val a2 = album(2, "Various Artists", tron + file("v.mp3", "Someone else", 9, album = 2, artist = "V")); val a3 = album(3, "Friends", listOf(single))
        val (groups, rest) = gather(own + tron + single + stream, listOf(a1), listOf(a1, a2, a3))
        assertEquals(listOf(a2 to 4), groups); assertEquals(setOf(single, stream), rest.toSet())
    }

    /** MusicBrainz isn't asked about an album whose files show it's all there. */
    @Test fun completeAlbumsAreNotLookedUp() {
        val all = album(1, "X", (1..14).map { file("$it", "S$it", it) })
        assertTrue(AlbumGaps.complete(all, 1, 14, 1)); assertTrue("no total in the tags", AlbumGaps.complete(all, 1, null, null))
        assertFalse("the last ones are missing", AlbumGaps.complete(all, 1, 16, 1)); assertFalse("a second disc", AlbumGaps.complete(all, 1, 14, 2))
        assertFalse("a gap", AlbumGaps.complete(album(1, "X", listOf(1, 2, 5).map { file("$it", "S$it", it) }), 1, null, null))
        assertTrue("two copies aren't a gap", AlbumGaps.complete(album(1, "X", listOf(1, 1, 2, 2).map { file("$it", "S$it", it) }), 1, 2, 1))
        assertTrue("unnumbered", AlbumGaps.complete(album(1, "X", listOf(file("a", "A"))), 1, null, null))
        val mine = listOf(file("1", "Aerodynamic", 2), file("2", "Harder, Better, Faster, Stronger", 4))
        val list = listOf(named("One More Time", 1), named("Aerodynamic", 2), named("Digital Love", 3), named("Harder, Better, Faster, Stronger", 4))
        assertEquals(listOf("One More Time", "Digital Love"), AlbumGaps.missing(mine, list).map { it.tags.title })
        assertEquals("another album altogether", emptyList<ReleaseTrack>(), AlbumGaps.missing(mine, listOf(named("Blue", 1), named("Red", 2))))
    }

    @Test fun theSongPlayingIsFoundInItsAlbum() {
        val list = listOf(file("a.flac", "Aerodynamic", 2), file("b.flac", "Veridis Quo", 11))
        assertEquals(1, playingIn(list, list[1])); assertEquals("its other copy", 1, playingIn(list, file("b.mp3", "Veridis Quo", 11)))
        assertEquals(-1, playingIn(list, file("z", "Veridis Quo", 11, album = 9))); assertEquals(-1, playingIn(list, web("Veridis Quo")))
    }

    @Test fun backLeadsToNowPlaying() {
        val nav = Nav(); var shown = 0; nav.backToPlaying = { shown++ }
        nav.push(Route.Releases)
        assertTrue(nav.leavePlaying { nav.push(Route.ArtistPage("X")) }); nav.push(Route.AlbumPage(1)); nav.pop(); assertEquals(0, shown)
        nav.pop(); assertEquals(1, shown); assertEquals(Route.Releases, nav.top); nav.pop(); assertEquals(1, shown)
        assertFalse("only a message", nav.leavePlaying { })
        // Left by the menu instead: Back later has nothing to do with it.
        nav.leavePlaying { nav.push(Route.ArtistPage("X")) }; nav.stack.clear(); nav.push(Route.ArtistPage("X")); nav.pop(); assertEquals(1, shown)
        // Already there: not twice.
        nav.push(Route.ArtistPage("Y")); assertTrue(nav.leavePlaying { nav.push(Route.ArtistPage("Y")) }); assertEquals(1, nav.stack.size); nav.pop(); assertEquals(2, shown)
        val r = Route.ReleasePage(Release("id", "T", "A", "EP", "2010-02", null, "https://c/1"))
        assertEquals(listOf(r), RouteText.read(RouteText.write(listOf(r))))
    }

    @Test fun theRightAlbumIsOpened() {
        val want = Release("1", "Discovery", "Daft Punk", "Album", "2001")
        fun hit(n: String, by: String) = Release("$n$by", n, by, "", "")
        assertEquals("Daft Punk", Artists.pick(want, listOf(hit("Discovery", "Mr. Probz"), hit("Discovery", "Daft Punk")))!!.artist)
        assertNull("another artist's album of that name", Artists.pick(want, listOf(hit("Discovery", "Mr. Probz"))))
        assertNotNull("the same artist in another script", Artists.pick(Release("2", "SUITES", "横田年昭", "Album", ""), listOf(hit("SUITES", "Toshiaki Yokota"))))
    }

    /** Nothing downloads by itself, and every menu is built with the same four quick actions. */
    @Test fun oneSetOfQuickActions() {
        val src = File("src/main/java/app/playa").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        assertTrue(src.none { (_, t) -> Regex("(?i)autoDownload|auto-download|auto_download").containsMatchIn(t) })
        val menus = src.getValue("Menus.kt"); assertEquals(Regex("[^l]MenuOf\\(").findAll(menus.replace("): MenuOf", "")).count(), Regex("quick = quickFour\\(").findAll(menus).count())
        assertTrue("icons come from one place", src.none { (_, t) -> "material.icons" in t })
    }

    /** The waveform slides evenly though the player's word comes in uneven steps, and glides when the song is moved. */
    @Test fun theWaveformGlides() {
        val ms = 1_000_000L; val g = Glide(0f); var now = 1L; g.heard(0f, now); g.resume(now)
        var last = 0f
        for (i in 1..250) {   // ten seconds, told every 250 ms or so, up to 90 ms late or early
            now += 40 * ms
            if (i % 6 == 0) g.heard(i * 40f + if (i % 12 == 0) 90f else -90f, now)
            assertFalse(g.step(now, true)); assertTrue("never back, never a leap: ${g.at - last}", g.at - last in 20f..60f); last = g.at
        }
        assertEquals(10_000f, g.at, 150f)
        g.heard(100_000f, now); var frames = 0
        while (g.step(now.also { now += 16 * ms }, true)) frames++
        assertTrue("$frames", frames in 5..40); assertEquals(100_000f, g.at, 2_000f)
        g.heard(5_000f, now); while (g.step(now, false)) { }; assertEquals("paused: exactly there", 5_000f, g.at, 0f)
    }
}
