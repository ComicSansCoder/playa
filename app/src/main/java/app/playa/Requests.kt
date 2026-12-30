package app.playa

import app.playa.playback.VlcPlayer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.util.UnstableApi
import app.playa.data.Owned
import app.playa.data.Track
import app.playa.online.Online
import app.playa.online.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Plays what other apps ask for as the phone's music player: a song by name, or an audio file. */
@UnstableApi
class Requests(private val app: PlayaApp) {
    /** Files other apps opened with Playa. Android lets Playa read each only for a while, so they aren't remembered. */
    private val opened = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun allowed(u: Uri) = u.toString() in opened

    /** Just started, the library takes a moment to read. */
    private suspend fun songs(): List<Track> {
        withTimeoutOrNull(6000) { app.library.library.first { it.loaded || it.noFolders } }
        return withTimeoutOrNull(1500) { app.songs.first { it.isNotEmpty() } } ?: app.library.library.value.songs
    }

    /**
     * Plays [q] from the library, or else the first match on YouTube Music. Returns null if
     * something plays, or why nothing does.
     */
    suspend fun play(q: SongQuery): String? {
        val p = app.player
        if (q.text.isBlank()) {
            if (p.mediaItemCount > 0) { p.play(); return null }
            val all = songs().ifEmpty { return "Nothing to play yet" }
            p.playTracks(all, all.indices.random(), shuffled = true, from = VlcPlayer.Origin("section:Library", "Library")); return null
        }
        val mine = songs().let { s -> withContext(Dispatchers.Default) { Incoming.find(q, s) } }
        if (mine.isNotEmpty()) { p.playTracks(mine, from = VlcPlayer.Origin("search", "Search: ${q.text}")); return null }
        if (app.settings.offlineOnly.value) return "\"${q.text}\" isn't in your library, and Playa is in offline mode."
        return try {
            val hits = withContext(Dispatchers.IO) { Online.search(q.text, Source.YT_MUSIC) }
            val t = hits.firstOrNull { q.title.isBlank() || Owned.norm(it.title) == Owned.norm(q.title) } ?: hits.firstOrNull() ?: return "Nothing found for \"${q.text}\""
            p.playTracks(listOf(t), exact = true, from = VlcPlayer.Origin("search", "Search: ${q.text}")); null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Online.explain(e) }
    }

    /** Plays the audio file at [uri]: the library's own copy if it's one of its files. Returns null, or why it can't. */
    suspend fun open(uri: Uri): String? {
        val cr = app.contentResolver
        val songs = songs()
        val t = withContext(Dispatchers.IO) {
            runCatching {
                val type = cr.getType(uri).orEmpty()
                require(type.startsWith("audio/") || type in setOf("application/ogg", "application/x-ogg", "application/octet-stream")) { "not audio" }
                val name = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                val r = MediaMetadataRetriever()
                try {
                    cr.openFileDescriptor(uri, "r")!!.use { r.setDataSource(it.fileDescriptor) }
                    fun tag(k: Int) = r.extractMetadata(k)?.trim()?.take(500)?.ifEmpty { null }
                    val ms = tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                    // The same file, found by its name and length: it then has its cover, star and history.
                    songs.filter { name != null && Uri.parse(it.uri).lastPathSegment?.substringAfterLast('/') == name && kotlin.math.abs(it.durationMs - ms) < 1500 }.singleOrNull()
                        ?: Track("$OPENED$uri", uri.toString(), tag(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: name?.substringBeforeLast('.') ?: "Audio file",
                            tag(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "Unknown artist", tag(MediaMetadataRetriever.METADATA_KEY_ALBUM), ms).also { opened += uri.toString() }
                } finally { r.release() }
            }.onFailure { android.util.Log.w("Playa", "couldn't open the file", it) }.getOrNull()
        } ?: return "Playa couldn't read that file"
        app.player.playTracks(listOf(t), from = VlcPlayer.Origin("file", "Another app"))
        return null
    }

    companion object {
        /** Starts the key of a file opened from another app: it plays, but can't be kept (no star, playlist or history). */
        const val OPENED = "file:"
    }
}
