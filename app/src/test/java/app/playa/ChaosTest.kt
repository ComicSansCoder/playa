package app.playa

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.playa.data.Backup
import app.playa.data.MusicDao
import app.playa.data.Playlist
import app.playa.data.PlaylistTrash
import app.playa.data.STARTS_OVER
import app.playa.data.Settings
import app.playa.data.SettingsSchema
import app.playa.data.Track
import app.playa.importer.SharedSites
import app.playa.playback.QueueStore
import app.playa.playback.StreamRelay
import app.playa.tagger.PicardScript
import app.playa.tagger.Rescue
import app.playa.tagger.TagSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Just enough of a phone for the classes that only need a folder to keep files in. */
class FolderContext(private val dir: File) : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = dir
    override fun getCacheDir(): File = dir
}

private val CHAOS = listOf("", " ", "\u0000", "🎧".repeat(200), "漢字".repeat(200), "a".repeat(10_000), "👨‍👩‍👧‍👦 e\u0301", "'; DROP TABLE tracks;--", "%s %n \$left(", "\ud83c", "...And You Will Know Us", "../../x", "\n\r\t", "‮txt.3pm")

/** Settings must open whatever a backup, a crash or a full disk left in the file: they're read before anything shows. */
class SettingsChaosTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scopes = mutableListOf<CoroutineScope>()
    /** Playa starting: the file as it is on disk, read afresh. */
    private fun open(): Settings {
        close()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return Settings(PreferenceDataStoreFactory.create(STARTS_OVER, scope = scope) { File(tmp.root, "s.preferences_pb") }, CoroutineScope(scope.coroutineContext + Dispatchers.Unconfined))
    }
    @org.junit.After fun close() = runBlocking { scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }; scopes.clear() }
    private fun saved(what: () -> Boolean) { val end = System.currentTimeMillis() + 5000; while (!what() && System.currentTimeMillis() < end) Thread.sleep(20) }
    private fun type(t: String, v: Any) = JSONObject().put(t, v)

    /** Before: `accent` restored as a number crashed Playa on that launch and on every one after it. */
    @Test fun backupWithWrongTypes() {
        val s = open()
        s.importJson(JSONObject().put("accent", type("i", 5)).put("offline_only", type("s", "yes")).put("cache_mb", type("b", true))
            .put("pinned_playlists", type("s", "x")).put("theme", type("set", org.json.JSONArray(listOf("a")))))
        assertEquals("red", s.accent.value); assertFalse(s.offlineOnly.value); assertEquals(1024, s.cacheMb.value); assertEquals("Dark", s.theme.value)
    }

    /** Before: values the screens can't produce (a 0-second fade, 9,000 minutes) went straight in. */
    @Test fun backupOutOfRange() {
        val s = open()
        s.importJson(JSONObject().put("sheen_fade_s", type("i", -4)).put("night_kelvin", type("i", 0)).put("cache_mb", type("i", -1))
            .put("release_weeks", type("i", 900)).put("night_from", type("i", 99_999)))
        assertTrue(s.sheenFade.value in 2..120); assertTrue(s.nightKelvin.value in 1000..3400); assertTrue(s.cacheMb.value >= 0)
        assertTrue(s.releaseWeeks.value in 1..4); assertTrue(s.nightFrom.value in 0 until 24 * 60)
    }

    /** Before: one malformed value threw, losing every other setting in the backup. */
    @Test fun backupMalformedValue() {
        val s = open()
        s.importJson(JSONObject().put("cache_mb", type("i", "lots")).put("eq_on", type("b", "perhaps")).put("folder_playlists", type("set", "no")).put("accent", type("s", "blue")))
        assertEquals("blue", s.accent.value); assertEquals(1024, s.cacheMb.value)
    }

    /** Before: a settings file cut short by a crash made every launch crash. */
    @Test fun corruptFile() {
        File(tmp.root, "s.preferences_pb").writeBytes(ByteArray(300) { (it * 7 + 0xF3).toByte() })
        assertEquals("red", open().accent.value)
    }

    /** Before: a value of the wrong type already on disk (from an older restore) crashed every launch. */
    @Test fun poisonedOnDisk() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        runBlocking {
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }.edit { it[intPreferencesKey("accent")] = 5; it[stringPreferencesKey("pinned_playlists")] = "x"; it[stringPreferencesKey("theme")] = "Light" }
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
        val s = open()
        assertEquals("red", s.accent.value); assertEquals("Light", s.theme.value)
        s.setPinned("pl:3", true); assertEquals(listOf("pl:3"), s.pinned.value)
    }

    /** Before: half an emoji in one setting lost every setting saved along with it, without a word. */
    @Test fun halfAnEmojiIsSaved() {
        open().run { setPlaylistPrefix("x\ud83c"); setAccent("blue"); rememberSearch("y\ud83c") }
        val file = File(tmp.root, "s.preferences_pb")
        saved { file.exists() && "blue" in file.readText(Charsets.ISO_8859_1) }
        val s = open()
        assertEquals("blue", s.accent.value); assertEquals("x", s.playlistPrefix.value)
    }

    /** Every setting Playa has is one a backup may bring back. */
    @Test fun schemaKnowsEverySetting() {
        val src = File("src/main/java/app/playa/data/Settings.kt").readText()
        val names = Regex("""PreferencesKey\("([a-z_]+)"\)""").findAll(src).map { it.groupValues[1] }.toSet()
        assertTrue(names.size > 60); assertEquals(emptySet<String>(), names - SettingsSchema.names)
    }

    /** Before: "pl:12" was put back as it was, though number 12 may be a different playlist here. */
    @Test fun restoredIdsFollowTheirPlaylists() {
        val b = JSONObject().put("pinned_order", type("s", "pl:12\nauto:most\npl:99")).put("auto_download_lists", type("set", org.json.JSONArray(listOf("pl:12", "sh:7", "sh:8")))).put("art_seeds", type("s", "pl:12=3\nauto:most=1"))
        val s = open(); s.setAutoDownload("pl:1", true)
        s.importJson(b)
        assertEquals("a backup that doesn't say which is which changes nothing", setOf("pl:1"), s.autoDownload.value)
        s.importJson(b, mapOf("pl:12" to "pl:40", "sh:7" to "sh:2"))
        assertEquals(listOf("pl:40", "auto:most"), s.pinned.value); assertEquals(setOf("pl:40", "sh:2"), s.autoDownload.value); assertEquals(mapOf("pl:40" to 3, "auto:most" to 1), s.artSeeds.value)
    }

    @Test fun chaosStrings() {
        val s = open()
        for (c in CHAOS) { s.setPlaylistPrefix(c); s.rememberSearch(c); s.setScript(c); s.setMbContact(c); s.setEqBands(floatArrayOf(Float.NaN)); s.prefixed(c) }
        assertTrue(s.searchHistory.value.none { it.isBlank() || '\n' in it }); assertTrue(s.searchHistory.value.size <= 30)
    }
}

class QueueChaosTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun t(i: Int, title: String = "t$i") = Track.web("https://x/$i", title, "a", 1000, null)

    /** Before: saves running together wrote the same temporary file, so the queue could be lost. */
    @Test(timeout = 60_000) fun savesTogether() {
        val store = QueueStore(FolderContext(tmp.root))
        repeat(40) { round ->
            val go = CountDownLatch(1)
            (1..8).map { n -> thread { go.await(); runCatching { store.save(QueueStore.Saved((0 until n * 150).map { t(it) }, 0, n.toLong(), 0, false)) } } }
                .also { go.countDown() }.forEach { it.join() }
            val got = store.load()
            assertNotNull("round $round: the saved queue can't be read back", got)
            assertEquals("round $round: half of one save, half of another", got!!.positionMs * 150, got.tracks.size.toLong())
        }
    }

    /** A save that was overtaken doesn't put the older queue back. */
    @Test fun newestWins() {
        val store = QueueStore(FolderContext(tmp.root))
        val early = store.order(); val late = store.order()
        store.save(QueueStore.Saved(listOf(t(2)), 0, 0, 0, false), late); store.save(QueueStore.Saved(listOf(t(1)), 0, 0, 0, false), early)
        assertEquals("t2", store.load()!!.tracks.single().title)
    }

    @Test fun chaosTitlesSurvive() {
        val store = QueueStore(FolderContext(tmp.root))
        val list = CHAOS.filter { it != "\ud83c" }.mapIndexed { i, c -> t(i, c) }
        store.save(QueueStore.Saved(list, 3, 5, 0, true))
        assertEquals(list.map { it.title }, store.load()!!.tracks.map { it.title })
    }

    @Test fun malformedFiles() {
        for (bad in listOf("", "{", "[]", "null", "{\"tracks\":5}", "{\"tracks\":[{}]}")) {
            File(tmp.root, "queue.json").writeText(bad); File(tmp.root, "deleted-playlists.json").writeText(bad)
            QueueStore(FolderContext(tmp.root)).load(); PlaylistTrash(tmp.root).items.value
        }
    }
}

class NamingChaosTest {
    private val base = TagSet(title = "So What", artist = "Miles Davis", album = "Kind of Blue", albumArtist = "Miles Davis", date = "1959", track = 1)

    /** Before: 150 characters of Japanese or emoji is up to 600 bytes; storage takes 255, so the rename failed. */
    @Test fun namesFitStorage() {
        for (c in CHAOS) {
            val out = PicardScript.render(Settings.DEFAULT_SCRIPT, base.copy(title = c, album = c, albumArtist = c))
            for (seg in out.split('/')) {
                assertTrue("${seg.toByteArray().size} bytes", seg.toByteArray().size <= 245)
                assertFalse("half an emoji at the end", seg.isNotEmpty() && seg.last().isHighSurrogate())
            }
        }
    }

    /** Before: "...And You Will Know Us" became a hidden folder, which the library then skipped: the songs vanished. */
    @Test fun notHidden() {
        val out = PicardScript.render("%albumartist%/%album%/%title%", base.copy(title = ".x", album = "...And You Will Know Us", albumArtist = ".38 Special"))
        assertTrue(out, out.split('/').none { it.startsWith(".") })
    }

    /** Before: each nested ${'$'}num worked its argument out twice, so 28 levels took minutes, on the main thread. */
    @Test(timeout = 5_000) fun nestedNum() {
        PicardScript.render("\$num(".repeat(28) + "%title%" + ",2)".repeat(28), base)
    }

    @Test(timeout = 20_000) fun deepNesting() {
        PicardScript.render("\$upper(".repeat(5_000) + "x" + ")".repeat(5_000), base)
    }
}

class SiteChaosTest {
    /** Before: a page without its track list read as "an empty playlist", and the copy in Playa was emptied to match. */
    @Test fun spotifyWithoutTracks() {
        assertTrue("an unreadable page must be an error", runCatching { SharedSites.parseSpotifyEmbed(JSONObject("{\"name\":\"x\"}")) }.isFailure)
    }

    /** Before: any empty answer was followed. A list that really is new and empty still can be. */
    @Test fun emptyAnswersAreDoubted() {
        assertNotNull(SharedSites.doubt(0, 0, 40)); assertNotNull(SharedSites.doubt(0, 90, 0))
        assertEquals(null, SharedSites.doubt(0, 0, 0)); assertEquals(null, SharedSites.doubt(3, 3, 40))
    }

    @get:Rule val tmp = TemporaryFolder()
    /** Before: a server error was kept as "no lyrics" for a week. */
    @Test(timeout = 60_000) fun lyricsServerTrouble() {
        val ctx = FolderContext(tmp.root); val song = Track.web("https://x/1", "So What", "Miles Davis", 1000, null)
        fun find(answer: String) = site { answer }.let { s -> runBlocking { app.playa.lyrics.LyricsFinder(ctx, app.playa.tagger.TagWriter(ctx), "http://127.0.0.1:${s.localPort}").find(song) }.also { s.close() } }
        fun ok(b: String) = "HTTP/1.1 200 OK\r\nContent-Length: ${b.length}\r\nConnection: close\r\n\r\n$b"
        assertEquals(null, find("HTTP/1.1 500 Oops\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
        assertEquals(null, find(ok("<html>not json")))
        assertEquals("la la", find(ok("""{"plainLyrics":"la la"}"""))?.plain)
    }

    /** Once a day, never offline, and "Later" and "Skip" mean it. */
    @Test(timeout = 60_000) fun updatesAreOfferedOnceADay() = runBlocking {
        var asked = 0; var tag = "v1.9.3"; var clock = 1_800_000_000_000L; val hour = 3_600_000L
        val s = site { asked++; val b = """{"tag_name":"$tag"}"""; "HTTP/1.1 200 OK\r\nContent-Length: ${b.length}\r\nConnection: close\r\n\r\n$b" }
        fun open() = app.playa.online.UpdateCheck(tmp.root, "1.9.2", "http://127.0.0.1:${s.localPort}") { clock }
        var u = open()
        u.checkIfDue(); assertEquals("1.9.3", u.offer.value); assertEquals(1, asked)
        clock += 23 * hour; u = open(); u.checkIfDue(); assertEquals("asked again within a day", 1, asked); assertEquals("1.9.3", u.offer.value)
        u.later(); assertEquals(null, u.offer.value); assertEquals("1.9.3", u.newer.value)
        clock += 23 * hour; u = open(); u.checkIfDue(); assertEquals(2, asked); assertEquals(null, u.offer.value)
        clock += 2 * hour; u.checkIfDue(); assertEquals("1.9.3", u.offer.value)
        u.skip(); clock += 48 * hour; u = open(); u.checkIfDue(); assertEquals(null, u.offer.value)
        tag = "v2.0"; clock += 25 * hour; u.checkIfDue(); assertEquals("2.0", u.offer.value)
        for (t in listOf("v1.9.2", "v1.6", "nonsense")) { tag = t; clock += 25 * hour; u.checkIfDue(); assertEquals(t, null, u.offer.value) }
        val before = asked; clock += 25 * hour
        app.playa.online.NetGate.offline = true
        try { u.checkIfDue(); assertEquals("asked while offline", before, asked) } finally { app.playa.online.NetGate.offline = false }
        val offline = kotlinx.coroutines.flow.MutableStateFlow(true)
        val job = u.start(this, offline); kotlinx.coroutines.delay(200); assertEquals(before, asked)
        tag = "v3.0"; offline.value = false
        kotlinx.coroutines.withTimeout(10_000) { while (u.offer.value != "3.0") kotlinx.coroutines.delay(20) }
        offline.value = true; kotlinx.coroutines.delay(200); assertEquals("no prompt once offline", null, u.offer.value)
        job.cancel(); s.close()
    }

    private fun site(answer: (Int) -> String): ServerSocket {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        var n = 0
        thread(isDaemon = true) {
            while (true) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                val k = n++
                thread(isDaemon = true) { runCatching { c.use { val i = it.getInputStream().bufferedReader(); while (!i.readLine().isNullOrEmpty()) { }; it.getOutputStream().write(answer(k).toByteArray()) } } }
            }
        }
        return s
    }
    private fun status(address: String) = (java.net.URI(address).toURL().openConnection() as java.net.HttpURLConnection).run { readTimeout = 40_000; runCatching { responseCode }.getOrDefault(-1) }

    @Test(timeout = 90_000) fun relayAgainstBrokenSites() {
        for (a in listOf("HTTP/1.1 500 Oops\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", "HTTP/1.1 206 P\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            "HTTP/1.1 206 P\r\nContent-Range: bytes nonsense\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", "garbage\r\n\r\n", "")) {
            val s = site { a }
            val code = status(StreamRelay.address("http://127.0.0.1:${s.localPort}/x"))
            assertTrue("answered $code to: ${a.take(20)}", code == 502 || code == -1)
            s.close()
        }
    }

    /** Before: an Error (not an Exception) while looking the address up again ended the app. */
    @Test(timeout = 60_000) fun relayRenewError() {
        val s = site { "HTTP/1.1 403 No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" }
        var uncaught: Throwable? = null
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught = e }
        try { status(StreamRelay.address("http://127.0.0.1:${s.localPort}/x") { throw StackOverflowError("Rhino") }); Thread.sleep(300) }
        finally { Thread.setDefaultUncaughtExceptionHandler(old); s.close() }
        assertEquals(null, uncaught)
    }
}

class BackupChaosTest {
    /** A library in memory: only what backing up and restoring ask of it. */
    private class Shelf(var next: Long) {
        val lists = LinkedHashMap<Long, Pair<String, List<Track>>>()
        val dao = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MusicDao::class.java)) { _, m, args ->
            when (m.name) {
                "allPlaylists" -> lists.map { Playlist(it.key, it.value.first) }
                "playlistTracksOnce" -> lists[args[0] as Long]!!.second
                "createWith" -> { val id = next++; @Suppress("UNCHECKED_CAST") lists.put(id, (args[0] as String) to (args[1] as List<Track>)); id }
                "starredStreams" -> kotlinx.coroutines.flow.flowOf(emptyList<Track>())
                "insertPlays", "star", "keepTracks", "upsertTracks", "putRename" -> Unit
                else -> if (m.returnType == Any::class.java) emptyList<Any>() else error(m.name)
            }
        } as MusicDao
    }
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private fun settings(n: String) = Settings(PreferenceDataStoreFactory.create(STARTS_OVER, scope = scope) { File(tmp.root, "$n.preferences_pb") }, CoroutineScope(scope.coroutineContext + Dispatchers.Unconfined))
    @org.junit.After fun close() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }

    /** To another phone and back: names of any kind, and the pin lands on the right playlist. */
    @Test fun thereAndBack() = runBlocking {
        val old = Shelf(12); val s = settings("a")
        val names = CHAOS.filter { it != "\ud83c" }
        for ((i, n) in names.withIndex()) old.lists[12L + i] = n to listOf(Track.web("https://x/$i", n, n, 1, null))
        s.setPinned("pl:14", true)
        for (password in listOf(null, "🔑漢")) {
            val here = Shelf(500).also { it.lists[12] = "Something else" to emptyList() }; val t = settings("b$password".hashCode().toString())
            val r = Backup.importAll(here.dao, t, Backup.exportAll(old.dao, s, password), password, true) { it }
            assertEquals(names.size, r.playlists); assertEquals(names, here.lists.values.map { it.first }.drop(1))
            assertEquals(listOf("pl:502"), t.pinned.value)
            // The same file again: nothing twice.
            assertEquals(0, Backup.importAll(here.dao, t, Backup.exportAll(old.dao, s, password), password, true) { it }.playlists)
        }
    }

    /** Files that aren't backups fail as an exception that's shown, never an Error or a hang. */
    @Test(timeout = 30_000) fun brokenFiles() = runBlocking {
        for (bad in listOf("", "{", "[]", "null", "{}", "{\"app\":\"Playa\",\"playlists\":[{}]}", "{\"app\":\"Playa\",\"playlists\":[{\"name\":\"x\",\"tracks\":[1]}]}", "{\"sealed\":true}", "{\"app\":\"Playa\",\"sealed\":true,\"salt\":\"!\"}")) {
            val e = runCatching { Backup.importAll(Shelf(1).dao, settings("c" + bad.hashCode()), bad, "p", true) { it } }.exceptionOrNull()
            assertTrue("$bad gave $e", e is Exception)
        }
    }
}

class RescueTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir get() = File(tmp.root, "rescue")
    private fun tagged(s: String) = File(tmp.root, "t").apply { writeText(s) }

    /** Before: the tagged copy was deleted whatever happened, and with it the last whole copy of the song. */
    @Test fun cutShortThenFinished() {
        val song = File(tmp.root, "song.flac").apply { writeText("the song") }
        assertTrue(runCatching { Rescue(dir).keeping("a", tagged("the song, tagged")) { song.writeText("the"); throw java.io.IOException("No space left") } }.isFailure)
        assertEquals(0, Rescue(dir).recover { _, _ -> throw java.io.IOException("still full") })
        assertEquals(1, Rescue(dir).recover { to, copy -> assertEquals("a", to); copy.copyTo(song, true); true })
        assertEquals("the song, tagged", song.readText()); assertEquals(0, dir.listFiles()!!.size)
    }

    /** A song deleted since: its copy doesn't take up room for ever. */
    @Test fun givesUpAfterAMonth() {
        runCatching { Rescue(dir).keeping("a", tagged("x")) { throw java.io.IOException() } }
        dir.listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 40 * 86_400_000L) }
        assertEquals(0, Rescue(dir).recover { _, _ -> throw java.io.FileNotFoundException() }); assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun nothingLeftAfterSuccess() {
        Rescue(dir).keeping("a", tagged("x")) { assertEquals("x", it.readText()) }
        assertEquals(0, dir.listFiles()!!.size)
        File(dir, "orphan").writeText("x"); File(dir, "gone.to").writeText("a")
        assertEquals(0, Rescue(dir).recover { _, _ -> error("nothing to do") }); assertEquals(0, dir.listFiles()!!.size)
    }
}

class NavChaosTest {
    /** Rows of any height: the held one takes the place it's over, and holding still never makes two rows swap back and forth. */
    @Test fun draggedRowsOfAnyHeight() {
        val h = listOf(100, 300, 100, 200)
        fun go(at: Int, by: Float) = app.playa.ui.passed(at, by, h.size) { h[it] }
        assertEquals(0 to 149f, go(0, 149f)); assertEquals(1 to -149f, go(0, 151f)); assertEquals(3 to 100f, go(0, 700f))
        assertEquals(0 to 0f, go(3, -500f)); assertEquals(0 to -90f, go(0, -90f))
        for (at in h.indices) for (d in -900..900 step 7) {
            val (to, left) = go(at, d.toFloat())
            val now = h.toMutableList().also { it.add(to, it.removeAt(at)) }
            assertEquals(to to left, app.playa.ui.passed(to, left, now.size) { now[it] })
        }
        assertEquals("not past what isn't on screen", 1 to 600f, app.playa.ui.passed(0, 900f, 4) { if (it < 2) h[it] else null })
    }

    @Test fun backStackSurvives() {
        val t = Track("local:content://x", "content://x", "🎧 \"quoted\"", "", null, 5, null, "Music/a", -7, 1959, 0, 3, 1)
        val stack = listOf(app.playa.ui.Route.AlbumPage(-5), app.playa.ui.Route.ArtistPage("漢字"), app.playa.ui.Route.Search, app.playa.ui.Route.TrackInfo(t), app.playa.ui.Route.BulkTag)
        assertEquals(stack - app.playa.ui.Route.Search, app.playa.ui.RouteText.read(app.playa.ui.RouteText.write(stack)))
        for (bad in listOf(null, "", "{", "[1]", "[{\"t\":\"nope\"}]")) assertEquals(emptyList<Any>(), app.playa.ui.RouteText.read(bad))
    }

    /** Before: the page's key held every track as text, and Android closes an app that saves over about 1 MB. */
    @Test fun taggingThousands() {
        val many = (0 until 5000).map { Track("local:$it", "content://x/$it", "t".repeat(100), "a") }
        assertTrue(app.playa.ui.Route.Tagger(many).toString().length > 1_000_000)
        assertTrue(app.playa.ui.pageKey(app.playa.ui.Route.Tagger(many)).length < 100)
        assertTrue(app.playa.ui.RouteText.write(listOf(app.playa.ui.Route.Tagger(many))).length < 100)
    }

    @Test fun relinkFindsMovedFiles() {
        val here = listOf(Track("local:new", "new", "So What", "Miles Davis", durationMs = 545_000))
        val r = app.playa.data.Relink(here)
        assertEquals("local:new", r.find(Track("local:old", "old", "so what", "MILES DAVIS", durationMs = 546_000)).key)
        assertEquals("local:old", r.find(Track("local:old", "old", "So What", "Miles Davis", durationMs = 300_000)).key)
    }
}
