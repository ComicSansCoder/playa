package app.playa

import app.playa.data.Owned
import app.playa.data.Script
import app.playa.data.Track
import app.playa.importer.SongSearch
import app.playa.online.About
import app.playa.online.Source
import org.junit.Assert.*
import org.junit.Test

/** Songs in any writing system, as the services and YouTube Music spell them. */
class ScriptTest {
    private fun song(title: String, artist: String, ms: Long = 200_000) = Track("web:x:$title$artist", "", title, artist, null, ms)
    private fun same(a: Track, b: Track, searched: Boolean = false) = Owned.match(a, Owned.index(listOf(b)), searched) != null

    @Test fun sameSongWrittenAnotherWay() {
        for ((a, b) in listOf(
            song("Déjà Vu", "Beyoncé") to song("Deja Vu", "Beyonce"),
            song("Señorita", "Rosalía") to song("Sen\u0303orita", "ROSALIA"),
            song("Für immer", "Die Ärzte") to song("FÜR IMMER", "Die Arzte"),
            song("Öppna landskap", "Ulf Lundell") to song("Oppna Landskap", "Ulf Lundell - Topic"),
            song("Żółty", "Myslovitz") to song("Zolty", "Myslovitz"),
            song("夜に駆ける", "YOASOBI") to song("YOASOBI「夜に駆ける」 Official Music Video", "Ayase / YOASOBI"),
            song("夜に駆ける", "YOASOBI") to song("夜に 駆ける （Racing into the Night）", "ＹＯＡＳＯＢＩ"),
            song("Electrum", "Akira Ishikawa & Count Buffalos") to song("エレクトラム - ELECTRUM", "AKIRA ISHIKAWA & COUNT BUFFALOS"),
            song("Lover Come Back to Me", "奥田宗宏とブルースカイ・ダンス・オーケストラ") to song("恋人よ我に帰れ(スロー・フォックス・トロット)/LOVER COME BACK TO ME", "奥田宗宏とブルースカイ・ダンス・オーケストラ"),
            song("ﾗｲﾗｯｸ", "Mrs. GREEN APPLE") to song("ライラック", "Mrs. GREEN APPLE"),
            song("좋은 날", "아이유") to song("좋은날 [MV]", "아이유 - Topic"),
            song("Good Day (좋은 날)", "IU (아이유)") to song("좋은 날", "아이유"),
            song("红豆", "王菲") to song("红豆 (Official Video)", "王菲 Faye Wong"),
            song("Звезда по имени Солнце", "Кино") to song("ЗВЕЗДА ПО ИМЕНИ СОЛНЦЕ", "КИНО - Topic"),
            song("Ёлка", "Кино") to song("Елка", "Кино"),
            song("أنت عمري", "أم كلثوم") to song("انت عمرى", "ام كلثوم"),
            song("Ζεϊμπέκικο", "Χάρις Αλεξίου") to song("ΖΕΪΜΠΕΚΙΚΟ", "Χαρις Αλεξιου"),
            song("तुम ही हो", "अरिजीत सिंह") to song("तुम ही हो (Full Song)", "अरिजीत सिंह - Topic"),
            song("ลาออก", "บอดี้สแลม") to song("ลาออก [Official MV]", "บอดี้สแลม"),
            song("夜に駆ける (ライブ)", "YOASOBI") to song("夜に駆ける (Live)", "YOASOBI"),
        )) { assertTrue("${a.title} / ${b.title}", same(a, b)); assertTrue("${b.title} / ${a.title}", same(b, a)) }
    }

    @Test fun otherSongsStayApart() {
        for ((a, b) in listOf(
            // Only the vowel signs differ: they used to be thrown away.
            song("की", "अरिजीत सिंह") to song("का", "अरिजीत सिंह"),
            song("か", "嵐") to song("が", "嵐"),
            song("夜に駆ける", "YOASOBI") to song("夜に駆ける (ライブ)", "YOASOBI"),
            song("红豆", "王菲") to song("红豆 (现场)", "王菲"),
            song("좋은 날", "아이유") to song("좋은 날 (라이브)", "아이유"),
            song("Déjà", "Someone") to song("Déjà - Vu", "Someone"),
            song("La Bachata", "Manuel Turizo") to song("La Bachata (En Vivo)", "Manuel Turizo"),
            song("红豆", "王菲") to song("红豆", "方大同"),
            song("Intro", "米津玄師") to song("Intro", "M83"),
            song("夜に駆ける", "YOASOBI") to song("夜に駆ける", "YOASOBI", 260_000),
        )) { assertFalse("${a.title} / ${b.title}", same(a, b)); assertFalse("${b.title} / ${a.title}", same(b, a)) }
    }

    /** Found by searching for the song and its artist, an artist in other letters is no reason to drop it; one in the same letters is. */
    @Test fun artistInOtherLetters() {
        assertTrue(same(song("Lemon", "Kenshi Yonezu", 255_000), song("Lemon", "米津玄師", 256_000), searched = true))
        assertFalse(same(song("Lemon", "Kenshi Yonezu", 255_000), song("Lemon", "米津玄師", 262_000), searched = true))
        assertFalse(same(song("Lemon", "U2", 255_000), song("Lemon", "Kenshi Yonezu", 256_000), searched = true))
    }

    @Test fun soundsTheSame() {
        val was = Script.romanise
        Script.romanise = { mapOf("кино" to "kino", "группа крови" to "gruppa krovi")[it] }
        try {
            assertTrue(same(song("Gruppa krovi", "Kino"), song("Группа крови", "Кино")))
            assertFalse("another length", same(song("Gruppa krovi", "Kino"), song("Группа крови", "Кино", 206_000)))
            assertFalse(same(song("Gruppa krovi", "Kino"), song("Группа крови", "Metallica")))
        } finally { Script.romanise = was }
    }

    @Test fun searchesUntilSomethingFits() {
        val asked = mutableListOf<String>()
        val hit = song("Lemon", "Kenshi Yonezu", 255_500)
        val found = SongSearch.find(song("Lemon", "米津玄師", 256_000)) { q -> asked += q; if (q == "Lemon") listOf(song("Lemon", "U2", 300_000), hit) else emptyList() }
        assertEquals(hit, found); assertEquals(listOf("米津玄師 Lemon", "Lemon"), asked)
        assertEquals(listOf("周杰倫、費玉清 千里之外", "周杰倫 千里之外", "千里之外"), SongSearch.queries("千里之外", "周杰倫、費玉清"))
        assertEquals("English songs search as before", listOf("Drake, Wizkid, Kyla One Dance", "Drake One Dance"), SongSearch.queries("One Dance", "Drake, Wizkid, Kyla"))
    }

    @Test fun plainNamesAreUnchanged() {
        assertEquals("song", Owned.norm("Song (Official Video) [HD] feat. X")); assertEquals("so what", Owned.norm("So What?"))
        assertEquals("", Owned.norm("(Intro)")); assertEquals(setOf("live"), Owned.version("X (Live at Y)"))
    }

    /** A song YouTube keeps for adults plays from another copy: the same recording, or none. */
    @Test fun ageRestrictedSongsPlayFromElsewhere() {
        fun yt(id: String, title: String, artist: String, ms: Long) = Track.web(id, title, artist, ms, null)
        val adult = org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException("Got error LOGIN_REQUIRED: \"Sign in to confirm your age\"")
        val opened = mutableListOf<String>(); val told = mutableListOf<Source>()
        val open = { u: String -> opened += u; if (u.startsWith("18:")) throw adult; "audio of $u" }
        app.playa.online.OtherCopy.onFound = { _, s -> told += s }
        try {
            val song = yt("18:a", "Justice - Stress (Official Video)", "JusticeVEVO", 298_000)
            val sites = mapOf(
                Source.YT_MUSIC to listOf(yt("18:b", "Stress", "Justice", 298_500), yt("live", "Stress (Live)", "Justice", 298_000), yt("other", "Stress", "Someone Else", 298_000)),
                Source.SOUNDCLOUD to listOf(yt("long", "Stress", "Justice", 360_000), yt("sc", "Stress", "Justice", 299_000)))
            var searches = 0
            val search = { _: String, s: Source -> searches++; if (s == Source.BANDCAMP) throw java.io.IOException() else sites[s].orEmpty() }
            assertEquals("audio of sc", app.playa.online.OtherCopy.of(song, search, open))
            assertEquals(listOf("18:a", "18:b", "sc"), opened); assertEquals(listOf(Source.SOUNDCLOUD), told)
            assertEquals("audio of sc", app.playa.online.OtherCopy.of(song, search, open)); assertEquals("found once, remembered", 3, searches)
            val lost = yt("18:z", "Nowhere Else", "Nobody", 100_000); searches = 0
            val why = runCatching { app.playa.online.OtherCopy.of(lost, { _, _ -> searches++; emptyList() }, open) }.exceptionOrNull()!!
            assertTrue(app.playa.online.Online.explain(why).contains("over 18")); assertEquals(4, searches)
            runCatching { app.playa.online.OtherCopy.of(lost, { _, _ -> searches++; emptyList() }, open) }; assertEquals("not at every skip", 4, searches)
            assertFalse("gone is gone", app.playa.online.OtherCopy.isAge(org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException("Video unavailable")))
            val video = yt("18:v", "Justice - Stress (Official Video)", "Justice", 330_000)
            assertEquals("a video's song, a little shorter", "audio of sc", app.playa.online.OtherCopy.of(video, { _, x -> sites[x].orEmpty().filter { it.uri != "long" } }, open))
            for (x in listOf("Zack Fox - shut the f*ck up talking to me | Official Audio", "SHUT THE F*** UP TALKING TO ME", "shut the fuck up talking to me"))
                assertEquals(x, "shut the fuck up talking to me", Owned.norm(app.playa.online.OtherCopy.plain(x, "shut the fuck up talking to me").substringAfter(" - ")))
            assertEquals("Song - Live", app.playa.online.OtherCopy.plain("Song - Live", "Song")); assertEquals("A * B", app.playa.online.OtherCopy.plain("A * B", "A x B"))
            assertEquals("others are left alone", "audio of ok", app.playa.online.OtherCopy.of(yt("ok", "x", "y", 1), search, open))
        } finally { app.playa.online.OtherCopy.onFound = { _, _ -> } }
    }

    @Test fun limitedIsNotOutOfDate() {
        val e = org.schabi.newpipe.extractor.exceptions.ParsingException("Got HTML document, expected JSON response (latest url was: \"x\")")
        assertTrue(app.playa.online.Online.explain(e).contains("limiting")); assertTrue(app.playa.online.Online.explain(org.schabi.newpipe.extractor.exceptions.ParsingException("no key")).contains("out of date"))
    }

    @Test fun chaptersInDescriptions() {
        val hour = 3_600_000L
        val text = "My mix\n0:00 Intro\n(4:05) Artist – Song\n1:02:03 - Last one\nScore 3:2, id 12:34:56:78, v1.2:30"
        assertEquals(listOf("Intro" to 0L, "Artist – Song" to 245_000L, "Last one" to 3_723_000L), About.chapters(text, 2 * hour).map { it.title to it.ms })
        assertEquals("not past the end", 2, About.times(text, hour).size)
        assertEquals("1:02:03", About.times(text, 2 * hour).last().first.let { text.substring(it) })
        for (t in listOf("", "Doors 7:30", "5:00 b\n1:00 a\n2:00 c")) assertEquals(t, emptyList<Any>(), About.chapters(t, hour))
        assertTrue(About.has("https://www.youtube.com/watch?v=x")); assertTrue(About.has("https://music.youtube.com/watch?v=x"))
        assertFalse(About.has("https://notyoutube.com/x")); assertFalse(About.has("https://soundcloud.com/x"))
    }
}
