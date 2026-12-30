package app.playa.importer

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import app.playa.data.MusicDao
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit

data class ImportResult(val playlists: Int, val tracks: Int, val skipped: List<String>, val note: String? = null)

/**
 * Imports playlists from a NewPipe backup (NewPipe → Settings → Backup and restore → Export database).
 * Local playlists come straight from the backup's newpipe.db. Bookmarked remote playlists are
 * fetched online, unless offline-only mode is on.
 */
class NewPipeImport(private val ctx: Context, private val dao: MusicDao) {
    /** Applies the user's playlist prefix (set by the app). */
    var named: (String) -> String = { it }

    /**
     * Turns text full of links (NewPipe's shared or exported playlist, one URL per line, or
     * YouTube's watch_videos?video_ids=a,b,c) into a playlist. Each link is looked up online
     * for its title and artist; links that fail are listed as skipped.
     */
    suspend fun importLinks(text: String, name: String, progress: (Int, Int) -> Unit): ImportResult = kotlinx.coroutines.coroutineScope {
        val urls = links(text)
        if (urls.isEmpty()) error("There are no links to songs in that text. Paste links from YouTube, SoundCloud, Bandcamp or Apple Music.")
        NetGate.check()
        val done = java.util.concurrent.atomic.AtomicInteger()
        val gate = kotlinx.coroutines.sync.Semaphore(4)
        val found = urls.map { u ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                gate.withPermit {
                    val r = runCatching { (Online.openUrl(u) as? app.playa.online.UrlResult.Single)?.track }.getOrNull()
                    progress(done.incrementAndGet(), urls.size)
                    u to r
                }
            }
        }.awaitAll()
        val tracks = found.mapNotNull { it.second }
        if (tracks.isNotEmpty()) dao.createWith(named(name), tracks)
        ImportResult(if (tracks.isEmpty()) 0 else 1, tracks.size, found.filter { it.second == null }.map { it.first })
    }

    companion object {
        /** Every distinct track link in [text], in order; video_ids lists become one link per video. */
        fun links(text: String): List<String> {
            val out = LinkedHashSet<String>()
            Regex("https?://[^\\s\"'<>]+").findAll(text).forEach { m ->
                val u = m.value.trimEnd(',', '.', ')', ']', ';')
                val ids = Regex("[?&]video_ids=([^&#]+)").find(u)?.groupValues?.get(1)
                if (ids != null) java.net.URLDecoder.decode(ids, "UTF-8").split(',').filter { it.isNotBlank() }
                    .forEach { out += "https://www.youtube.com/watch?v=${it.trim()}" }
                else out += u
            }
            return out.toList()
        }
    }

    suspend fun import(zip: Uri, includeBookmarked: Boolean): ImportResult {
        val db = File(ctx.cacheDir, "newpipe-import.db")
        db.delete()
        ctx.contentResolver.openInputStream(zip)!!.use { raw ->
            ZipInputStream(raw).use { z ->
                var found = false
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.name.substringAfterLast('/') == "newpipe.db") {
                        db.outputStream().use { app.playa.data.Limits.copy(z, it, app.playa.data.Limits.NEWPIPE_DB, "That backup's database") }
                        found = true; break
                    }
                }
                if (!found) error("That zip has no newpipe.db. Export it from NewPipe → Settings → Backup and restore.")
            }
        }
        var playlists = 0; var tracks = 0
        val skipped = mutableListOf<String>()
        val local = mutableListOf<Pair<String, List<Track>>>()
        val remote = mutableListOf<Pair<String, String>>()
        try { SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { s ->
            s.rawQuery("SELECT uid, name FROM playlists ORDER BY name", null).use { p ->
                while (p.moveToNext()) {
                    val items = mutableListOf<Track>()
                    s.rawQuery(
                        """SELECT st.url, st.title, st.uploader, st.duration, st.thumbnail_url
                           FROM playlist_stream_join j JOIN streams st ON st.uid = j.stream_id
                           WHERE j.playlist_id = ? ORDER BY j.join_index""", arrayOf(p.getLong(0).toString())
                    ).use { c ->
                        while (c.moveToNext()) items += Track.web(c.getString(0), c.getString(1) ?: "Unknown",
                            c.getString(2) ?: "", c.getLong(3) * 1000, c.getString(4))
                    }
                    local += (p.getString(1) ?: "NewPipe playlist") to items
                }
            }
            if (includeBookmarked) runCatching {
                s.rawQuery("SELECT name, url FROM remote_playlists ORDER BY name", null).use { c ->
                    while (c.moveToNext()) remote += (c.getString(0) ?: "Playlist") to c.getString(1)
                }
            }
        } } finally { db.delete(); java.io.File(db.path + "-journal").delete() }
        for ((name, items) in local) { dao.createWith(named(name), items); playlists++; tracks += items.size }
        for ((name, url) in remote) {
            if (NetGate.offline) { skipped += "$name (offline-only mode is on)"; continue }
            try {
                val list = Online.playlist(url)
                dao.createWith(named(name), list.tracks); playlists++; tracks += list.tracks.size
            } catch (e: Exception) { skipped += "$name (${e.message ?: "couldn't load"})" }
        }
        return ImportResult(playlists, tracks, skipped)
    }
}
