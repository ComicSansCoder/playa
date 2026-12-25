package app.playa

import app.playa.data.Heard
import app.playa.data.Track
import app.playa.playback.CachePlan
import app.playa.tagger.TagSet
import app.playa.tagger.taggingLine
import app.playa.tagger.tracksOn
import app.playa.ui.agoLabel
import app.playa.ui.feedGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V16Test {
    private fun e(n: String, size: Long, used: Long = 0) = CachePlan.Entry(n, size, used)

    @Test fun nothingGoesWhileItFits() = assertEquals(emptyList<String>(), CachePlan.evict(listOf(e("a", 40), e("b", 50)), listOf("a"), 100, room = 10))

    @Test fun unwantedGoFirstOldestFirst() =
        assertEquals(listOf("old", "new"), CachePlan.evict(listOf(e("w", 40), e("new", 30, 9), e("old", 30, 1)), listOf("w"), 100, room = 50))

    @Test fun thenTheLeastWanted() =
        assertEquals(listOf("x", "c"), CachePlan.evict(listOf(e("a", 40), e("b", 30), e("c", 20), e("x", 10)), listOf("a", "b", "c"), 100, room = 30))

    @Test fun neverForSomethingLessWanted() {
        val have = listOf(e("a", 50), e("b", 50))
        assertNull(CachePlan.evict(have, listOf("a", "b", "c"), 100, room = 10, rank = 2))
        assertEquals(listOf("b"), CachePlan.evict(have, listOf("a", "c", "b"), 100, room = 10, rank = 1))
        assertNull("bigger than the cache", CachePlan.evict(emptyList(), emptyList(), 100, room = 101))
    }

    @Test fun aSmallerLimitShrinksIt() = assertEquals(listOf("b"), CachePlan.evict(listOf(e("a", 50), e("b", 50)), listOf("a", "b"), 60))

    @Test fun rangesJoinInAnyOrder() {
        val r = CachePlan.Ranges()
        r.add(50, 80); r.add(0, 10); assertFalse(r.covers(100))
        r.add(80, 100); r.add(5, 40); assertFalse("a hole from 40 to 50", r.covers(100))
        r.add(30, 60); assertTrue(r.covers(100))
        r.add(20, 25); assertTrue(r.covers(100))
        assertFalse(CachePlan.Ranges().covers(0))
        // Every piece of a file in random order, some twice.
        val rnd = java.util.Random(7)
        repeat(50) { val q = CachePlan.Ranges(); val p = (0 until 40).shuffled(rnd); p.dropLast(1).forEach { q.add(it * 10L, it * 10L + 10 + rnd.nextInt(3)) }
            q.add(p.last() * 10L, p.last() * 10L + 10); assertTrue(q.covers(400)) }
    }

    @Test fun taggingLines() {
        assertEquals("Tagging 24/25 tracks from Kind of Blue", taggingLine("Kind of Blue", 24, 25))
        assertEquals("Tagging 3 tracks from Kind of Blue", taggingLine("Kind of Blue", 3, 0))
        assertEquals("Tagging 1/12 tracks from X", taggingLine("X", 1, 12))
        assertEquals("Tagging 1 track", taggingLine("", 1, 0))
        fun t(disc: Int?, total: Int?, discs: Int?) = TagSet(disc = disc, trackTotal = total, discTotal = discs)
        assertEquals(25, tracksOn(listOf(t(1, 12, 2), t(1, 12, 2), t(2, 13, 2))))
        assertEquals("a disc is missing", 0, tracksOn(listOf(t(1, 12, 2))))
        assertEquals(9, tracksOn(listOf(t(null, 9, null))))
        assertEquals(0, tracksOn(listOf(t(1, null, 1))))
    }

    private fun f(title: String, artist: String, album: String? = null, no: Int = 0) = Track("local:$artist$title", "content://x/$title", title, artist, album, trackNo = no)
    private val songs = listOf(f("Dancing Queen (Live)", "ABBA", "Live", 2), f("Dancing Queen", "ABBA", "Arrival", 2), f("Tiger", "ABBA", "Arrival", 4), f("When I Kissed the Teacher", "ABBA", "Arrival", 1), f("Archangel", "Burial", "Untrue", 2))
    private fun find(text: String = "", title: String = "", artist: String = "", album: String = "") = Incoming.find(Incoming.query(text, title, artist, album), songs).map { it.title }

    @Test fun findsWhatWasAskedFor() {
        assertEquals(listOf("Dancing Queen"), find(title = "Dancing Queen", artist = "ABBA"))
        assertEquals(listOf("Dancing Queen (Live)"), find(title = "Dancing Queen (Live)", artist = "ABBA"))
        assertEquals(emptyList<String>(), find(title = "Dancing Queen", artist = "Burial"))
        assertEquals(listOf("When I Kissed the Teacher", "Dancing Queen", "Tiger"), find(artist = "ABBA", album = "Arrival"))
        assertEquals(4, find(artist = "abba").size)
        assertEquals(listOf("Archangel"), find("archangel burial"))
        assertEquals(listOf("Archangel"), find("Archangel"))
        assertEquals(listOf("Archangel"), find("Burial"))
        assertEquals(emptyList<String>(), find("Something Else"))
        assertEquals(emptyList<String>(), find(""))
        assertEquals("Archangel Burial", Incoming.query("", "Archangel", "Burial", "").text)
    }

    @Test fun linksOfOurSites() {
        for (u in listOf("https://youtu.be/abc?si=1", "https://music.youtube.com/watch?v=abc&list=RD", "https://soundcloud.com/a/b", "https://on.soundcloud.com/xyz", "https://someone.bandcamp.com/track/x"))
            assertEquals(u, Incoming.playableLink("Listen: $u"))
        assertEquals("https://youtu.be/abc", Incoming.playableLink("(https://youtu.be/abc)"))
        for (u in listOf("https://open.spotify.com/playlist/1", "https://youtube.com.evil.example/watch?v=1", "https://evilbandcamp.com/track/1", "https://example.com/?u=youtube.com", "nothing"))
            assertNull(u, Incoming.playableLink(u))
    }

    @Test fun lastHeardArtistsFirst() {
        val s = listOf(f("One", "Abba"), f("Two", "Burial"), f("Three", "Zola"), Track.web("https://y/1", "Four", "Caribou - Topic", 1, null))
        val heard = listOf(Heard(s[1].key, "Burial", 100), Heard("web:elsewhere", "zola", 200), Heard(s[3].key, "Caribou - Topic", 300))
        assertEquals(listOf("Caribou", "Zola", "Burial", "Abba"), feedGroups(emptyList(), s, false, emptySet(), "Played", heard).map { it.first })
        assertEquals(listOf("Abba", "Burial", "Caribou", "Zola"), feedGroups(emptyList(), s, false, emptySet(), "A–Z").map { it.first })
        val stars = s.map { "t:${it.key}" }.toSet()
        assertEquals(listOf("Four", "Three", "Two", "One"), feedGroups(emptyList(), s, true, stars, "Played", heard).single().second.loose.map { it.title })
    }

    @Test fun howLongAgo() {
        val d = 24 * 3600_000L; val now = 1000 * d
        assertEquals(listOf("–", "24h", "7d", "30d", "3m", "1y", "1y+"), listOf(0L, now - 1, now - 2 * d, now - 8 * d, now - 31 * d, now - 100 * d, now - 400 * d).map { agoLabel(it, now) })
    }
}
