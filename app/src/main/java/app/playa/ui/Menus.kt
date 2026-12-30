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
    // The app's scope: this menu goes as soon as nothing is selected, and would take its work with it.
    val scope = a.app.scope
    val picks = a.selection.picks.values.toList()
    fun run(f: suspend (List<Track>) -> Unit): () -> Unit = {
        scope.launch { val t = picks.flatMap { it.tracks() }; a.selection.clear(); f(t) }
    }
    val playlists = picks.mapNotNull { it.playlistId }
    val rows = picks.filter { it.inPlaylist != null }
    return buildList {
        val one = picks.singleOrNull()
        val song = one?.takeIf { it.id.startsWith("t:") }
        add("Play" to run { if (it.isNotEmpty()) a.player.playTracks(it) })
        add("Shuffle" to run { if (it.isNotEmpty()) a.player.playTracks(it, it.indices.random(), shuffled = true) })
        add("Play next" to run { a.playNext(it) })
        add("Add to queue" to run { a.enqueue(it) })
        // One way in for both: the playlists open, where a stream can also be downloaded.
        val outside = picks.any { it.outside || (it.starKey == null && it.playlistId == null) }
        add((if (outside) "Add to library" else "Add to playlist") to run { a.addToPlaylist = it })
        val stars = picks.mapNotNull { it.starKey }
        if (stars.isNotEmpty()) {
            if (stars.all { it in a.stars }) add("Unstar" to { a.selection.clear(); a.setStar(stars, false) })
            else add("Star" to {
                a.selection.clear()
                // On the app's scope: this menu is gone once nothing is selected.
                a.app.scope.launch {
                    a.dao.keepTracks(picks.filter { it.stream }.flatMap { it.tracks() }.filter { it.isOnline })
                    a.setStar(stars, true)
                }
            })
        }
        // A stream: onto the phone. Playlists too: whatever in them is a stream.
        if (picks.any { it.stream || it.playlistId != null || it.listKey?.startsWith("sh:") == true || it.listKey == "auto:starred" })
            add("Download" to run { t -> val s = t.filter { !a.isLocal(it) }; if (s.isEmpty()) a.snack("All of it is on the phone already.") else a.download(s) })
        if (song != null) {
            add("Info" to run { it.firstOrNull()?.let { t -> a.nav.push(Route.TrackInfo(t)) } })
            add("Artist" to run { it.firstOrNull()?.let { t -> a.openArtist(t) } })
            if (!song.stream) add("Album" to run { it.firstOrNull()?.let { t -> a.openAlbum(t) } })
            if (song.stream) add("Link" to run { it.firstOrNull()?.let { t -> a.copyLink(t) } })
        }
        if (picks.size == 1 && picks[0].stream && !picks[0].outside) add("Rename" to run { it.firstOrNull()?.let { t -> a.renaming = t } })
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
            add((if (pin) "Pin" else "Unpin") to { a.selection.clear(); a.app.settings.setPinned(lists, pin) })
            if (lists.none { it.startsWith("sh:") }) add("Redraw" to { a.selection.clear(); a.app.settings.newArt(lists) })
        }
        if (playlists.isNotEmpty() && playlists.size == picks.size) add("Delete" to {
            a.selection.clear(); a.deletePlaylists(playlists)
        })
        // Songs picked on a playlist's own page: the playlist itself can go too.
        a.pagePlaylist?.takeIf { id -> rows.isNotEmpty() && rows.all { it.inPlaylist == id } }?.let { id -> add("Delete playlist" to {
            a.selection.clear(); a.deletePlaylists(listOf(id))
        }) }
    }
}

/**
 * What a list's page offers under ⋮, in the same order on every page: hearing it, keeping it, how it
 * looks, then what takes it away. [more] go before Pin, [last] at the end.
 */
@UnstableApi
fun listItems(a: Actions, key: String, name: String, tracks: List<Track>, pinned: Boolean, autoDownload: Boolean? = null,
              more: List<Pair<String, () -> Unit>> = emptyList(), last: List<Pair<String, () -> Unit>> = emptyList()): List<Pair<String, () -> Unit>> = buildList {
    if (tracks.isNotEmpty()) {
        add("Next" to { a.playNext(tracks) })
        add("Queue" to { a.enqueue(tracks) })
        add("Copy" to {
            a.app.scope.launch {
                val called = a.app.settings.prefixed(name)
                val id = a.dao.createWith(called, tracks.distinctBy { it.key }, online = tracks.any { it.isOnline })
                a.offer("Copied as $called", "Open") { a.nav.push(Route.PlaylistPage(id)) }
            }
        })
        val streams = tracks.filter { !a.isLocal(it) }
        if (streams.isNotEmpty()) add("Download" to { a.download(streams) })
    }
    if (autoDownload != null) add((if (autoDownload) "✓ Auto-download" else "Auto-download") to {
        a.app.settings.setAutoDownload(key, !autoDownload)
        a.snack(if (autoDownload) "New songs here won't be downloaded" else "New songs here are downloaded as they come")
    })
    addAll(more)
    add((if (pinned) "Unpin" else "Pin") to { a.app.settings.setPinned(key, !pinned) })
    if (!key.startsWith("sh:")) add("Redraw" to { a.app.settings.newArt(key) })
    addAll(last)
}

/** What one song offers under ⋮ or +, in the order every menu has. [here]: things only that place can do, at the end. */
@UnstableApi
fun songItems(a: Actions, t: Track, info: Boolean = false, here: List<Pair<String, () -> Unit>> = emptyList(), go: () -> Unit = {}): List<Pair<String, () -> Unit>> = buildList {
    val local = a.isLocal(t); val saved = a.inLibrary(t)
    add("Next" to { a.playNext(listOf(t)) })
    add("Queue" to { a.enqueue(listOf(t)) })
    add((if (saved) "+ Playlist" else "+ Library") to { a.addToPlaylist = listOf(t) })
    if (!local) add("Download" to { a.download(listOf(t)) })
    add((if (a.starred(t)) "Unstar" else "Star") to { a.toggleStar(t) })
    if (info) add("Info" to { go(); a.nav.push(Route.TrackInfo(t)) })
    add("Artist" to { go(); a.openArtist(t) })
    add("Album" to { go(); a.openAlbum(t) })
    if (t.isOnline) add("Link" to { a.copyLink(t) })
    if (local) { add("Tag" to { go(); a.tag(listOf(t)) }); add("Swap" to { a.replaceWithStream(listOf(t)) }) }
    else if (saved) add("Rename" to { a.renaming = t })
    addAll(here)
}
