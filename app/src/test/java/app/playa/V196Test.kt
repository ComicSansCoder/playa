package app.playa

import app.playa.data.SettingsSchema
import app.playa.data.Track
import app.playa.tagger.ReleaseTrack
import app.playa.tagger.TagSet
import app.playa.ui.AlbumGaps
import app.playa.ui.artSeed
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** What 1.9.6 decides without the screen. */
class V196Test {
    /** The name alone draws the picture: no list's number, no "Redraw". */
    @Test fun aNameIsAPicture() {
        assertEquals(artSeed("NIGHT BUS"), artSeed("NIGHT BUS")); assertEquals("a stray space isn't another name", artSeed("NIGHT BUS"), artSeed("NIGHT BUS "))
        val names = (1..2000).map { "Playlist $it" } + listOf("", "a", "b", "ab", "ba", "Ünïcode", "夜", "🎄")
        assertEquals("different names, different pictures", names.size, names.map(::artSeed).toSet().size)
        // Alike names don't start alike either: what's drawn comes from the generator's first numbers.
        val first = (1..200).map { java.util.Random(artSeed("Mix $it")).nextFloat() }; assertTrue(first.max() - first.min() > 0.9f); assertTrue(first.zipWithNext().count { (a, b) -> kotlin.math.abs(a - b) < 0.02f } < 20)
    }

    private fun file(title: String, no: Int = 0) = Track("local:$title", title, title, "2Pac", "All Eyez on Me", 200_000, albumId = 1, trackNo = no)
    private fun on(title: String, disc: Int, no: Int) = ReleaseTrack(TagSet(title = title, artist = "2Pac", album = "All Eyez on Me", date = "1996-02-13", disc = disc, track = no, trackTotal = 14, discTotal = 2), 200_000)

    /** Playa's own downloads, before they were numbered: what's missing, and where the rest belong. */
    @Test fun anUnnumberedAlbumFindsItsPlace() {
        val album = listOf(on("Ambitionz az a Ridah", 1, 1), on("All Bout U", 1, 2), on("Skandalouz", 1, 3), on("Got My Mind Made Up", 1, 4), on("Can’t C Me", 2, 1), on("Holla at Me", 2, 2))
        val mine = listOf(file("Ambitionz Az A Ridah"), file("Can't C Me"), file("Holla At Me"))
        val g = AlbumGaps.compare(mine, album)!!
        assertEquals(listOf("All Bout U", "Skandalouz", "Got My Mind Made Up"), g.absent.map { it.tags.title })
        assertEquals(2 to 1, g.place.getValue("local:Can't C Me").let { it.disc to it.track }); assertEquals("1996-02-13", g.date)
        val numbered = AlbumGaps.compare(listOf(file("Holla at Me", 2)), album)!!; assertTrue("a file's own number stands", numbered.place.isEmpty()); assertNull(numbered.date)
    }

    @Test fun tagsSurviveARestart() {
        val t = on("Skandalouz", 1, 3).tags.copy(mbReleaseId = "x-1", genre = "Hip Hop", albumArtist = "2Pac")
        assertEquals(t, TagSet.from(JSONObject(t.toJson().toString()))); assertEquals(TagSet(title = "A"), TagSet.from(JSONObject(TagSet(title = "A").toJson().toString())))
    }

    /** A report says where it went wrong, never with what song or file. */
    @Test fun reportsHoldNoNames() {
        val e = IllegalStateException("couldn't open /Music/My Secret Mix.mp3", java.io.IOException("My Secret Mix"))
        val r = Report.trace(e, "main"); assertFalse("Secret" in r); assertTrue("IllegalStateException" in r && "Caused by: java.io.IOException" in r && "V196Test" in r); assertTrue(r.length <= 6_000)
        assertTrue(Report.body(r).let { "What went wrong" in it && "Android" in it && r in it })
    }

    @Test fun oldSettingsAreCleared() {
        for (x in listOf("quick_actions", "auto_download_lists", "art_seeds")) assertNull(SettingsSchema.clean(x, "anything")); assertEquals("blue", SettingsSchema.clean("accent", "blue"))
    }
}
