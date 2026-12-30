package app.playa

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.playa.data.STARTS_OVER
import app.playa.data.Settings
import app.playa.data.Track
import app.playa.importer.SongSearch
import app.playa.ui.brief
import app.playa.ui.mainArtist
import app.playa.ui.oneOfEach
import app.playa.ui.span
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime

/** What 1.9.3 changed under the interface. */
class DesignTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @org.junit.After fun close() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
    private fun settings() = Settings(PreferenceDataStoreFactory.create(STARTS_OVER, scope = scope) { File(tmp.root, "s.preferences_pb") }, CoroutineScope(scope.coroutineContext + Dispatchers.Unconfined))
    private fun song(title: String, artist: String, ms: Long) = Track.web("https://x/$title/$artist/$ms", title, artist, ms, null)

    /** Before: the first result was taken for any song of about its length. */
    @Test fun anotherSongIsNotTakenForIt() {
        val s = song("SWEET GEORGIA BROWN", "The Swing Group", 206_000)
        val wrong = song("Sweet Georgia Brown", "Erich Kunzel", 205_000)
        assertNull(SongSearch.find(s) { listOf(wrong) }); assertFalse("one found before is let go of too", SongSearch.holds(s, wrong))
        assertNull(SongSearch.find(song("Kiso-Bushi", "King Salon Orchestra", 170_000)) { listOf(song("Kiso-Bushi", "Koichi Sugii", 170_000)) })
        assertNull(SongSearch.find(song("Intro", "Marvin", 60_000)) { listOf(song("Intro", "Martin", 60_000), song("Intro", "Maroon 5", 60_000)) }?.takeIf { it.artist != "Martin" })
        assertNull(SongSearch.find(song("Night", "Benga, Coki", 200_000)) { listOf(song("Day", "Benga", 201_000)) })
        // The same song, written a little differently: these still count.
        for ((a, b) in listOf(
            song("Blue Soul", "NOBUO HARA AND SHARPS & FLATS", 314_000) to song("Blue Soul", "Nobuo Hara and His Sharps & Flats", 315_000),
            song("SIX JOES ROCK", "Shin Watanabe & Six Joes", 187_000) to song("SIX JOES ROCK", "SHIN WATANABE AND HIS SIX JOES", 187_000),
            song("Dance (pt 1) - Remastered 2009", "The Rolling Stones", 264_000) to song("Dance Pt. 1", "The Rolling Stones", 263_000),
            song("Ringo Oiwake", "Junko Onishi", 1_230_000) to song("Ringo Oiwake (Live)", "Junko Onishi", 1_230_000),
            song("Sini Aan Sini", "Fairouz", 187_000) to song("Sini Aan Sini (feat. Nasri Shamseddine & Baalbek Group)", "Fairuz", 187_000),
            song("Enta Omri", "Oum Kalthoum", 3_500_000) to song("Enta Omry", "Umm Kalsoum", 3_501_000),
            song("Gruppa krovi", "Viktor Tsoy", 285_000) to song("Gruppa krovi", "Victor Tsoi", 285_000),
            song("SUITES", "横田年昭とビート・ジェネレーション", 429_000) to song("SUITES", "TOSHIAKI YOKOTA AND THE BEAT GENERATION", 429_000),
        )) { assertEquals(b, SongSearch.find(a) { listOf(b) }); assertTrue(SongSearch.holds(a, b)) }
        assertNull("too long", SongSearch.find(song("Blue Soul", "Sharps & Flats", 300_000)) { listOf(song("Blue Soul (Live)", "Sharps & Flats", 340_000)) })
    }

    /** Night mode is a switch: it never touches the theme, and a routine outlives it. */
    @Test fun nightIsASwitch() {
        val s = settings(); val m = LocalDateTime.now().let { it.hour * 60 + it.minute }
        s.setTheme("Light")
        assertFalse(s.nightOn()); s.toggleNight(); assertTrue(s.nightOn()); s.toggleNight(); assertFalse(s.nightOn()); assertEquals("Off", s.nightLight.value)
        // In a routine's hours: off until they end, on again by the same switch.
        s.setNightLight("Routine"); s.setNightFrom(m - 60); s.setNightTo(m + 120)
        assertTrue(s.nightOn()); s.toggleNight(); assertFalse(s.nightOn()); assertEquals("Routine", s.nightLight.value)
        s.toggleNight(); assertTrue(s.nightOn()); assertEquals("Routine", s.nightLight.value)
        // Outside them: on by hand, and once off the routine still comes this evening.
        s.setNightFrom(m + 60); s.setNightTo(m + 180); assertFalse(s.nightOn())
        s.toggleNight(); assertTrue(s.nightOn()); s.toggleNight(); assertFalse(s.nightOn())
        assertEquals("Routine", s.nightLight.value); assertEquals(0L, s.nightSnooze.value)
        assertEquals("Light", s.theme.value)
    }

    @Test fun resetCanBeTakenBack() {
        val s = settings(); s.setPinned("pl:7", true); s.setAccent("blue"); s.setTip("gear")
        val before = s.exportJson(); assertFalse(before.has("tips"))
        s.resetToDefaults(); assertEquals("red", s.accent.value); assertTrue(s.pinned.value.isEmpty()); assertEquals("hints aren't shown again", setOf("gear"), s.tips.value)
        s.undoReset(before); assertEquals("blue", s.accent.value); assertEquals(listOf("pl:7"), s.pinned.value)
    }

    /** Two copies of an album are listed once: the starred, then the lossless one; other versions stay. */
    @Test fun copiesAreListedOnce() {
        fun f(uri: String, title: String, no: Int, ms: Long) = Track("local:$uri", uri, title, "Daft Punk", "Discovery", ms, trackNo = no, discNo = 1)
        val a = f("a.flac", "One More Time", 1, 320_000); val b = f("b.mp3", "One More Time", 1, 317_000)
        val c = f("c.mp3", "Aerodynamic", 2, 209_000); val d = f("d.flac", "Aerodynamic", 2, 212_000)
        val live = f("e.mp3", "Aerodynamic (Live)", 2, 210_000); val other = f("f.mp3", "Digital Love", 3, 301_000)
        val (once, copies) = oneOfEach(listOf(a, b, c, d, live, other), setOf("t:local:c.mp3"))
        assertEquals(listOf(a, c, live, other), once); assertEquals(mapOf(a.key to 2, c.key to 2), copies)
    }

    @Test fun words() {
        assertEquals("Daft Punk", mainArtist("Daft Punk feat. Panda Bear")); assertEquals("Daft Punk", mainArtist("Daft Punk - Topic")); assertEquals("Daft Punk", mainArtist("Daft Punk (ft. X)"))
        assertEquals("Featherweight", mainArtist("Featherweight")); assertEquals("Little Feat", mainArtist("Little Feat"))
        assertEquals("45 min", span(45 * 60_000L)); assertEquals("2 h 1 min", span(121 * 60_000L)); assertEquals("1 h", span(3_600_000L))
        // Words on buttons are single, but for the + in front of a place.
        for (x in listOf("Play next", "Add to queue", "Add to playlist", "Add to library", "Tag with MusicBrainz", "Replace with stream", "Remove from playlist", "Delete files"))
            assertFalse(x, ' ' in brief(x).removePrefix("+ "))
    }

    /** Every message that says something didn't work has a button that does something about it. */
    @Test fun noDeadEnds() {
        val ui = File("src/main/java/app/playa").walk().filter { it.extension == "kt" }
        val bad = Regex("""snack\("(Couldn't|Can't|No |Nothing|Offline|Wrong|Not |That |Failed|Only )""")
        val hits = ui.flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> if (bad.containsMatchIn(l) && "Nothing changed on" !in l) "${f.name}:${i + 1} ${l.trim().take(100)}" else null } }.toList()
        assertEquals(emptyList<String>(), hits)
    }
}
