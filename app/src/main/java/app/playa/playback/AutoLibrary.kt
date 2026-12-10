package app.playa.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import app.playa.PlayaApp
import app.playa.data.Track
import app.playa.importer.SharedSync.Companion.serviceName
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.guava.future

/**
 * What Android Auto (and other trusted car or watch screens) can browse: Playlists, Starred,
 * Most played, Albums and Sync, each opening to its tracks. Picking a track plays its whole list
 * from there. Only Playa's own items can be played this way: an id names a list and a track in
 * it, and everything played is looked up again here, never taken from the caller.
 */
@UnstableApi
class AutoLibrary(private val app: PlayaApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dao get() = app.db.dao()

    companion object {
        const val ROOT = "root"
        private val TOP = listOf("lists" to "Playlists", "starred" to "Starred", "most" to "Most played", "albums" to "Albums", "sync" to "Sync")
        /** A track inside a list: "<list>|<track key>". */
        fun trackId(list: String, key: String) = "$list|$key"
    }

    private fun folder(id: String, title: String, sub: String? = null, art: Uri? = null) = MediaItem.Builder().setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setSubtitle(sub).setArtworkUri(art)
            .setIsBrowsable(true).setIsPlayable(false).setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST).build()).build()

    /** Car screens can't open the phone's own files, so only pictures from the web go with them. */
    private fun art(t: Track) = t.artUri?.takeIf { it.startsWith("http") }?.let(Uri::parse)

    private fun playable(list: String, t: Track) = MediaItem.Builder().setMediaId(trackId(list, t.key))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).setAlbumTitle(t.album)
            .setArtworkUri(art(t)).setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()

    private val offline get() = app.settings.offlineOnly.value
    private fun usable(l: List<Track>) = l.map { if (it.isOnline) app.library.owned(it) ?: it else it }.filter { !offline || !it.isOnline }

    /** The tracks of a list id ("pl:12", "sh:3", "al:99", "starred", "most"). */
    private suspend fun tracksOf(list: String): List<Track> = usable(when {
        list.startsWith("pl:") -> list.removePrefix("pl:").toLongOrNull()?.let { dao.playlistTracksOnce(it) }.orEmpty()
        list.startsWith("sh:") -> list.removePrefix("sh:").toLongOrNull()?.let { dao.sharedTracksOnce(it) }.orEmpty()
        list.startsWith("al:") -> app.library.library.value.albums.firstOrNull { it.id.toString() == list.removePrefix("al:") }?.tracks.orEmpty()
        list == "starred" -> { val stars = dao.starKeysOnce().toSet(); app.songs.value.filter { "t:${it.key}" in stars } }
        list == "most" -> dao.mostPlayedOnce(50)
        else -> emptyList()
    })

    private suspend fun children(id: String): List<MediaItem> = when (id) {
        ROOT -> TOP.filter { (k, _) -> k != "sync" || !offline }.map { (k, n) -> folder(k, n) }
        "lists" -> dao.allPlaylists().filter { !offline || !it.online }.map { folder("pl:${it.id}", it.name, if (it.online) "Online playlist" else "Library playlist") }
        "albums" -> app.library.library.value.albums.filterNot { it.partial }.sortedBy { it.artist.lowercase() }.take(500)
            .map { folder("al:${it.id}", it.name, it.artist) }
        "sync" -> dao.sharedListsOnce().sortedByDescending { maxOf(it.playedAt, it.createdAt) }.map { folder("sh:${it.id}", it.name, serviceName(it.service)) }
        else -> tracksOf(id).take(500).map { playable(id, it) }
    }

    fun root(): ListenableFuture<LibraryResult<MediaItem>> =
        com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Playa"), LibraryParams.Builder().build()))

    fun children(id: String, page: Int, size: Int): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val all = children(id)
        val from = (page * size).coerceAtMost(all.size); val to = (from + size).coerceAtMost(all.size)
        LibraryResult.ofItemList(all.subList(from, to), null)
    }

    fun item(id: String): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
        val found = if ('|' in id) { val (list, key) = id.split('|', limit = 2); tracksOf(list).firstOrNull { it.key == key }?.let { playable(list, it) } }
            else folder(id, id)
        if (found != null) LibraryResult.ofItem(found, null) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
    }

    /** The list a picked track belongs to, as the queue, starting at that track. */
    fun resolve(items: List<MediaItem>, start: Int): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
        val picked = items.getOrNull(start.coerceAtLeast(0)) ?: items.first()
        val id = picked.mediaId
        val (list, key) = if ('|' in id) id.split('|', limit = 2).let { it[0] to it[1] } else id to null
        val tracks = tracksOf(list)
        if (tracks.isEmpty()) throw IllegalArgumentException("Nothing to play")
        val at = key?.let { k -> tracks.indexOfFirst { it.key == k } }?.coerceAtLeast(0) ?: 0
        val player = app.player
        MediaSession.MediaItemsWithStartPosition(tracks.map { with(player) { it.toItem() } }, at, 0)
    }
}
