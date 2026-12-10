package app.playa

import app.playa.lyrics.LyricsFinder
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsTidyTest {
    @Test fun topicChannel() = assertEquals("Burial" to "Archangel", LyricsFinder.tidy("Burial - Topic", "Archangel"))
    @Test fun artistInTitle() = assertEquals("Burial" to "Archangel", LyricsFinder.tidy("BurialVEVO", "Burial - Archangel (Official Audio)"))
    @Test fun noArtist() = assertEquals("Four Tet" to "Locked", LyricsFinder.tidy("", "Four Tet - Locked [HD]"))
    @Test fun featuring() = assertEquals("Erykah Badu" to "Time's A Wastin", LyricsFinder.tidy("Erykah Badu", "Time's A Wastin feat. Someone"))
    @Test fun dashInSongKept() = assertEquals("Daphni" to "Ye Ye - Edit", LyricsFinder.tidy("Daphni", "Ye Ye - Edit"))
}
