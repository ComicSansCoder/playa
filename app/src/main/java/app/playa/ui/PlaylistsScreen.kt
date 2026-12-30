package app.playa.ui

import androidx.compose.material.icons.sharp.Check
import androidx.compose.material.icons.Icons
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import app.playa.data.Track
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.importer.ImportResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun NamePopup(title: String, initial: String, done: (String?) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    Popup({ done(null) }) {
        Text(title, style = Type.kicker)
        Field(name, { name = it }, "Name", onSubmit = { if (name.isNotBlank()) done(name.trim()) })
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { done(null) }
            LinkText("Save", enabled = name.isNotBlank()) { done(name.trim()) }
        }
    }
}

/** How a playlist page can be ordered. "Custom" is the playlist's own order (and "Added" follows it: tracks are added at the end). */
val PLAYLIST_TRACK_SORTS = listOf("Custom", "Added", "Released", "Title", "Artist", "Album", "Duration")

/** The same for a synced playlist, whose own order is the site's. */
val SYNC_TRACK_SORTS = PLAYLIST_TRACK_SORTS - "Added"

/** [tracks] ordered by [sort], ascending unless [down]; returns indices into [tracks]. */
fun sortedIndices(tracks: List<Track>, idx: List<Int>, sort: String, down: Boolean): List<Int> {
    val c: Comparator<Int> = when (sort) {
        "Released" -> compareBy<Int>({ tracks[it].year.takeIf { y -> y > 0 } ?: 9999 }, { tracks[it].album?.lowercase() ?: "" }, { tracks[it].discNo }, { tracks[it].trackNo })
        "Title" -> compareBy { tracks[it].title.lowercase() }
        "Artist" -> compareBy({ tracks[it].artist.lowercase() }, { tracks[it].album?.lowercase() ?: "" }, { tracks[it].trackNo })
        "Album" -> compareBy({ tracks[it].album?.lowercase() ?: "\uffff" }, { tracks[it].discNo }, { tracks[it].trackNo })
        "Duration" -> compareBy { tracks[it].durationMs }
        else -> compareBy { it }
    }
    // "Added" newest first reads as ↓; the playlist's own order is ↑.
    return idx.sortedWith(if (down) c.reversed() else c)
}

/** "12 tracks · 3 streams" (tracks are on the phone, streams online only). */
fun trackStreamCount(tracks: Int, streams: Int, offline: Boolean = false): String {
    val t = if (tracks == 1) "1 track" else "$tracks tracks"
    if (streams == 0) return t
    val st = if (streams == 1) "1 stream" else "$streams streams"
    return if (offline) "$t · $st hidden offline" else if (tracks == 0) st else "$t · $st"
}

/**
 * A playlist. The order is one word to tap; shuffle and everything else sit beside it. Edit (under ⋮)
 * turns the title into a box and shows ≡ handles to drag songs by. Offline, only what's on the phone shows.
 */
@UnstableApi
@Composable
fun PlaylistPage(id: Long, ui: PlayerUi) {
    val a = LocalActions.current
    val lists by remember { a.dao.playlists() }.collectAsStateWithLifecycle(null)
    DisposableEffect(id) { a.pagePlaylist = id; onDispose { if (a.pagePlaylist == id) a.pagePlaylist = null } }
    val summary = lists?.firstOrNull { it.id == id }
    if (summary == null) {
        // Deleted while its page was open (from the widget, or with Undo gone): not a blank page.
        if (lists != null) Empty("This playlist was deleted. History keeps it, if you want it back.", "History") { a.section("History & Stats") }
        return
    }
    val stored by remember(id) { a.dao.playlistTracks(id) }.collectAsStateWithLifecycle(emptyList())
    // The app's scope: a new order or name is saved even if the page is left at once.
    val scope = a.app.scope
    val haptic = LocalHapticFeedback.current
    var sort by rememberSaveable(id) { mutableStateOf("Custom") }
    var down by rememberSaveable(id) { mutableStateOf(false) }
    var editing by remember(id) { mutableStateOf(false) }
    // While editing, the order lives here and is written back when a drag ends.
    val order = remember(id) { mutableStateListOf<Track>() }
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    val pinned by a.app.settings.pinned.collectAsStateWithLifecycle()
    // Offline only, a cached stream shows like a file; the rest are hidden.
    val localCount = order.count { if (offline) a.app.cache.offline(it) else a.isLocal(it) }
    val streamCount = order.size - localCount
    // Positions in the stored order, sorted for display (removing a row needs its stored position).
    // While editing every row shows, in the playlist's own order: that's what's being changed.
    val idx = if (editing) order.indices.toList() else sortedIndices(order, order.indices.filter { !offline || a.app.cache.offline(order[it]) }, sort, down)
    val shown = idx.map { order[it] }
    // Edit: the title is a box to type in, and tracks have handles; ✓ (or Back) keeps it.
    var nameEdit by remember(id, editing) { mutableStateOf(summary.name) }
    fun keepName() { val n = nameEdit.trim(); if (n.isNotEmpty() && n != summary.name) scope.launch { a.dao.rename(id, n) } }
    // The name first: once editing is over, the box (and what was typed) is gone.
    fun finish() { keepName(); editing = false }
    val leave by rememberUpdatedState { if (editing) keepName() }
    // Left for another page without ✓: that keeps it too.
    DisposableEffect(id) { onDispose { leave() } }
    androidx.activity.compose.BackHandler(editing) { finish() }

    // Keys that stay with a track as it moves, so the row being dragged keeps its gesture.
    val seen = HashMap<String, Int>()
    val rowKeys = shown.map { t -> "${t.key}#${seen.merge(t.key, 1, Int::plus)}" }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val drag = rememberReorder(listState, rowKeys, move = { from, to ->
        order.add(to, order.removeAt(from)); haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }) {
        // Whatever came or went meanwhile (a download taking a stream's place) counts too.
        val now = stored.associateBy { it.key }; val mine = order.map { it.key }.filter { it in now }
        val keys = mine + (now.keys - mine.toSet())
        order.clear(); order.addAll(keys.map(now::getValue))
        if (keys != stored.map { it.key }) scope.launch { a.dao.replaceEntries(id, keys) }
    }
    // Not under a finger that's dragging: the row it holds would no longer be where it was.
    LaunchedEffect(stored) { if (drag.held == null) { order.clear(); order.addAll(stored) } }
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState, on = !editing).reorderArea(drag), state = listState) {
        item(key = "header") {
            PageHeader(summary.name, listLine(localCount, streamCount, shown, offline),
                title = if (!editing) null else ({ Field(nameEdit, { nameEdit = it }, "Name") }),
                mark = { Mark(!summary.online, "pl:$id", canStar = true) },
                artContent = { PlaylistArt("pl:$id", summary.name, if (summary.online) "online" else "library", Modifier.fillMaxSize()) }) {
                if (editing) {
                    Text("Drag ≡ to move a song", style = Type.meta, modifier = Modifier.weight(1f))
                    IconBtn(Icons.Sharp.Check, "Done", Modifier.offset(x = (-8).dp), tint = P.accent) { finish() }
                } else {
                    SortButton(sort, down, PLAYLIST_TRACK_SORTS, onSort = { sort = it; down = false; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }) { down = !down }
                    Spacer(Modifier.weight(1f))
                    ShuffleButton(shown) { scope.launch { a.dao.played(id) } }
                    val autoDl = "pl:$id" in a.app.settings.autoDownload.collectAsStateWithLifecycle().value
                    MoreButton(listItems(a, "pl:$id", summary.name, shown, "pl:$id" in pinned, autoDl,
                        more = listOf("Edit" to { editing = true }), last = listOf("Delete" to { a.deletePlaylists(listOf(id)) })), tint = P.graphite)
                }
            }
        }
        itemsIndexed(shown, key = { i, _ -> rowKeys[i] }) { i, t ->
            val key = rowKeys[i]
            val lifted = drag.lifted(key)
            KeepWhileHeld(drag, key)
            // The others slide out of the way; the held one follows the finger.
            Box(Modifier.then(if (lifted || !editing) Modifier else Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null))
                .zIndex(if (lifted) 1f else 0f).graphicsLayer { translationY = drag.shift(key) }
                .background(if (lifted) P.lifted else Color.Transparent)) {
                // The same list while editing, so a move redraws only the rows that changed places.
                TrackRow(t, if (editing) order else shown, i, ui.track?.key == t.key, RowPlace.InPlaylist(id, idx[i]), trailing = if (!editing) null else ({
                    Box(Modifier.size(width = 56.dp, height = 46.dp).reorderHandle(drag, key) { haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
                        contentAlignment = Alignment.Center) { Text("≡", style = Type.nameBig.copy(color = if (lifted) P.accent else P.graphite)) }
                }))
            }
        }
        if (shown.isEmpty()) item {
            if (offline && streamCount > 0) Empty("Its ${if (streamCount == 1) "song is" else "$streamCount songs are"} online, and Playa is in offline mode.", "Online") { a.goOnline() }
            else Empty("Nothing in it yet. Swipe any song left to add it here.", "Search") { a.search() }
        }
    }

}

/** An automatic playlist: most played, starred tracks, new this week, or a folder ("folder:Music/Some folder"). */
@UnstableApi
@Composable
fun AutoPlaylistPage(kind: String, ui: PlayerUi) {
    val a = LocalActions.current
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val most by remember { a.dao.mostPlayed(50) }.collectAsStateWithLifecycle(emptyList())
    val starred by a.app.starred.collectAsStateWithLifecycle()
    val weekAgo = remember { System.currentTimeMillis() - 7L * 24 * 3600_000 }
    val folder = kind.removePrefix("folder:").takeIf { kind.startsWith("folder:") }
    val tracks = when {
        kind == "most" -> most.map(a::localOf)
        // From the library's status line: what arrived in the last seven days, newest first.
        kind == "new" -> lib.songs.filter { it.addedAt >= weekAgo }.sortedByDescending { it.addedAt }
        folder != null -> inFolder(lib.songs, folder)
        else -> starred
    }
    val name = autoName(kind)
    var sort by rememberSaveable(kind) { mutableStateOf(if (kind == "new") "Added" else "Custom") }
    var down by rememberSaveable(kind) { mutableStateOf(false) }
    val shown = sortedIndices(tracks, tracks.indices.toList(), if (sort == "Added") "Custom" else sort, down).map { tracks[it] }
    TrackList(shown, ui, header = {
        item {
            PageHeader(name, songs(tracks.size) + (tracks.sumOf { it.durationMs }.takeIf { it > 0 }?.let { " · ${span(it)}" } ?: ""),
                artContent = { PlaylistArt("auto:$kind", name, "auto", Modifier.fillMaxSize()) }) {
                SortButton(sort, down, listOf(if (kind == "new") "Added" else "Custom") + PLAYLIST_TRACK_SORTS.drop(2), onSort = { sort = it; down = false }) { down = !down }
                Spacer(Modifier.weight(1f))
                ShuffleButton(shown)
                val pinned by a.app.settings.pinned.collectAsStateWithLifecycle()
                MoreButton(listItems(a, "auto:$kind", name, shown, "auto:$kind" in pinned,
                    last = listOfNotNull(if (folder != null) "Remove" to { a.app.settings.setFolderPlaylist(folder, false); a.nav.pop(); Unit } else null)), tint = P.graphite)
            }
        }
        if (tracks.isEmpty()) item {
            when {
                kind == "most" -> Empty("Nothing played yet. What you hear most shows here.", "Library") { a.section("Library") }
                kind == "new" -> Empty("Nothing new this week.", "Library") { a.section("Library") }
                folder != null -> Empty("There's no music in this folder.", "Files") { a.section("Files") }
                else -> Empty("Nothing starred yet. Tap ◆ or ◇ beside a song to star it.", "Library") { a.section("Library") }
            }
        }
    })
}

/** Tracks in [folder] or any folder inside it, in path then track order. */
fun inFolder(songs: List<Track>, folder: String) = songs.filter { it.folder == folder || it.folder?.startsWith("$folder/") == true }
    .sortedWith(compareBy({ it.folder }, { it.discNo }, { it.trackNo }, { it.title.lowercase() }))

fun autoName(kind: String) = AUTO_LISTS.firstOrNull { it.first == kind }?.second
    ?: if (kind == "new") "New this week" else if (kind.startsWith("folder:")) kind.substringAfterLast('/') else kind

/** "478 songs · 45 h 34 min"; offline, how many of them can play. */
fun listLine(local: Int, streams: Int, shown: List<Track>, offline: Boolean): String {
    val n = local + streams
    val long = shown.sumOf { it.durationMs }.takeIf { it > 0 }?.let { " · ${span(it)}" } ?: ""
    return if (offline && streams > 0) "$local of ${songs(n)} on the phone" else songs(n) + long
}
