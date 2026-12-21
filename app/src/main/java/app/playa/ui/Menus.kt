package app.playa.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import kotlinx.coroutines.launch

val MenuGrey get() = P.raised

/** A grey, square drop-down. The [active] item is inverted: white on black. */
@Composable
fun GreyMenu(open: Boolean, onDismiss: () -> Unit, items: List<Pair<String, () -> Unit>>, active: String? = null, offset: DpOffset = DpOffset(0.dp, 0.dp)) {
    DropdownMenu(open, onDismiss, shape = RectangleShape, containerColor = MenuGrey, offset = offset,
        shadowElevation = 0.dp, tonalElevation = 0.dp, modifier = Modifier.widthIn(min = 210.dp).nightLight()) {
        items.forEach { (label, run) ->
            val on = label == active
            Text(label, style = Type.body.copy(color = if (on) P.paper else P.ink),
                modifier = Modifier.fillMaxWidth().background(if (on) P.ink else Color.Transparent)
                    .tap { onDismiss(); run() }.padding(horizontal = 18.dp, vertical = 12.dp))
        }
    }
}

/** Everything that can be done to the current selection, for the ⋮ menu. */
@UnstableApi
@Composable
fun selectionItems(): List<Pair<String, () -> Unit>> {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    val picks = a.selection.picks.values.toList()
    fun run(f: suspend (List<Track>) -> Unit): () -> Unit = {
        scope.launch { val t = picks.flatMap { it.tracks() }; a.selection.clear(); f(t) }
    }
    val playlists = picks.mapNotNull { it.playlistId }
    val rows = picks.filter { it.inPlaylist != null }
    return buildList {
        add("Play" to run { if (it.isNotEmpty()) a.player.playTracks(it) })
        add("Shuffle" to run { if (it.isNotEmpty()) a.player.playTracks(it, it.indices.random(), shuffled = true) })
        add("Play next" to run { a.playNext(it) })
        add("Add to queue" to run { a.enqueue(it) })
        // One way in for both: the playlists open, where a stream can also be downloaded.
        val outside = picks.any { it.starKey == null && it.playlistId == null }
        add((if (outside) "Add to library" else "Add to playlist") to run { a.addToPlaylist = it })
        val stars = picks.mapNotNull { it.starKey }
        if (stars.isNotEmpty()) {
            if (stars.all { it in a.stars }) add("Unstar" to { a.selection.clear(); a.setStar(stars, false) })
            else add("Star" to { a.selection.clear(); a.setStar(stars, true) })
        }
        if (picks.size == 1 && picks[0].stream && picks[0].starKey != null) add("Rename" to run { it.firstOrNull()?.let { t -> a.renaming = t } })
        // Files on the phone: songs (not streams) and albums. Playlists and other lists can hold streams.
        fun onPhone(p: Pick) = (p.starKey?.startsWith("t:") == true && !p.stream) || p.starKey?.startsWith("al:") == true
        val anyFiles = picks.any(::onPhone); val allFiles = picks.all(::onPhone)
        if (anyFiles) add("Tag with MusicBrainz" to run { a.tag(it) })
        if (anyFiles) add("Replace with stream" to run { a.replaceWithStream(it) })
        if (rows.isNotEmpty() && rows.size == picks.size) add("Remove from playlist" to {
            val byList = rows.groupBy { it.inPlaylist!! }; a.selection.clear()
            scope.launch { byList.forEach { (id, r) -> a.removeFromPlaylist(id, r.mapNotNull { it.position }) } }
        })
        if (allFiles) add("Delete files" to run { a.trash(it) })
        val lists = picks.mapNotNull { it.listKey }
        if (lists.isNotEmpty() && lists.size == picks.size) {
            val pinned = a.app.settings.pinned.value
            val pin = !lists.all { it in pinned }
            add((if (pin) "Pin to the front" else "Unpin") to { a.selection.clear(); a.app.settings.setPinned(lists, pin) })
            add("New art" to { a.selection.clear(); a.app.settings.newArt(lists) })
        }
        if (playlists.isNotEmpty() && playlists.size == picks.size) add((if (playlists.size == 1) "Delete playlist" else "Delete playlists") to {
            a.selection.clear()
            a.confirm(if (playlists.size == 1) "Delete this playlist? Its songs stay in your library." else "Delete ${playlists.size} playlists? Their songs stay in your library.", "Delete") {
                scope.launch { a.dao.deletePlaylists(playlists); a.snack(if (playlists.size == 1) "Playlist deleted" else "${playlists.size} playlists deleted") }
            }
        })
        // Songs picked on a playlist's own page: the playlist itself can go too.
        a.pagePlaylist?.takeIf { id -> rows.isNotEmpty() && rows.all { it.inPlaylist == id } }?.let { id -> add("Delete this playlist" to {
            a.selection.clear()
            a.confirm("Delete this whole playlist? Its songs stay in your library.", "Delete") {
                a.app.scope.launch { a.dao.deletePlaylists(listOf(id)); a.snack("Playlist deleted") }; if (a.nav.top == Route.PlaylistPage(id)) a.nav.pop()
            }
        }) }
    }
}
