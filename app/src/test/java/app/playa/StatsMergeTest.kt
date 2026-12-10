package app.playa

import app.playa.data.ArtistCount
import app.playa.data.PlayCount
import app.playa.data.Track
import app.playa.ui.mergeArtists
import app.playa.ui.mergeTracks
import org.junit.Assert.assertEquals
import org.junit.Test

class StatsMergeTest {
    @Test fun sameSongAsFileAndStreamCountsOnce() {
        val file = Track("local:a", "content://a", "Archangel", "Burial")
        val stream = Track.web("https://music.youtube.com/watch?v=x", "Archangel (Official Audio)", "Burial - Topic", 0, null)
        val other = Track("local:b", "content://b", "Near Dark", "Burial")
        val merged = mergeTracks(listOf(PlayCount(stream, 3, 300), PlayCount(file, 2, 200), PlayCount(other, 4, 400))) { it }
        assertEquals(listOf("local:a" to 5, "local:b" to 4), merged.map { it.track.key to it.plays })
    }

    @Test fun artistSpellingsCountOnce() {
        val merged = mergeArtists(listOf(ArtistCount("Burial - Topic", 5, 1), ArtistCount("Burial", 3, 1), ArtistCount("burial", 1, 1), ArtistCount("Four Tet", 6, 1)))
        assertEquals(listOf("Burial" to 9, "Four Tet" to 6), merged.map { it.artist to it.plays })
    }
}
