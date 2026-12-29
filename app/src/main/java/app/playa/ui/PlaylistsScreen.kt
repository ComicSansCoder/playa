package app.playa.ui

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
        Row {
            LinkText("Save", enabled = name.isNotBlank()) { done(name.trim()) }
            LinkText("Cancel", color = P.graphite) { done(null) }
        }
    }
}

/** How a playlist page can be ordered. "Custom" is the playlist's own order (and "Added" follows it: tracks are added at the end). */
val PLAYLIST_TRACK_SORTS = listOf("Custom", "Added", "Released", "Title", "Artist", "Album", "Duration")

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

/** The sort button (tap or hold-and-slide to choose) and the direction arrow beside it. */
@Composable
fun SortControls(sort: String, down: Boolean, options: List<String>, onSort: (String) -> Unit, onFlip: () -> Unit) {
    MenuButton("Sort: $sort", options.map { o -> o to { onSort(o) } }, color = P.ink, active = sort)
    LinkText(if (down) "↓" else "↑", color = P.ink) { onFlip() }
}

/**
 * A playlist. Search narrows it; Sort picks an order and the arrow its direction. Edit (in the
 * custom order) shows ≡ handles to drag tracks into a new order. Offline, an online playlist shows
 * only the songs on the phone; its streams are counted as hidden.
 */
@UnstableApi
@Composable
fun PlaylistPage(id: Long, ui: PlayerUi) {
    val a = LocalActions.current
    val lists by remember { a.dao.playlists() }.collectAsStateWithLifecycle(emptyList())
    DisposableEffect(id) { a.pagePlaylist = id; onDispose { if (a.pagePlaylist == id) a.pagePlaylist = null } }
    val summary = lists.firstOrNull { it.id == id } ?: return
    val stored by remember(id) { a.dao.playlistTracks(id) }.collectAsStateWithLifecycle(emptyList())
    // The app's scope: a new order or name is saved even if the page is left at once.
    val scope = a.app.scope
    val haptic = LocalHapticFeedback.current
    var renaming by remember { mutableStateOf(false) }
    var sort by rememberSaveable(id) { mutableStateOf("Custom") }
    var down by rememberSaveable(id) { mutableStateOf(false) }
    var query by rememberSaveable(id) { mutableStateOf("") }
    var editing by rememberSaveable(id) { mutableStateOf(false) }
    // While editing, the order lives here and is written back when a drag ends.
    val order = remember(id) { mutableStateListOf<Track>() }
    var dragging by remember { mutableIntStateOf(-1) }
    // Not under a finger that's dragging: the row it holds would no longer be where it was.
    LaunchedEffect(stored) { if (dragging < 0) { order.clear(); order.addAll(stored) } }
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    val pinned by a.app.settings.pinned.collectAsStateWithLifecycle()
    // Offline only, a cached stream shows like a file; the rest are hidden.
    val localCount = order.count { if (offline) a.app.cache.offline(it) else a.isLocal(it) }
    val streamCount = order.size - localCount
    // Positions in the stored order, sorted for display (removing a row needs its stored position).
    val q = query.trim().lowercase()
    val idx = sortedIndices(order, order.indices.filter { i ->
        val t = order[i]
        (!offline || a.app.cache.offline(t)) && (q.isEmpty() || listOfNotNull(t.title, t.artist, t.album).any { q in it.lowercase() })
    }, sort, down)
    val shown = idx.map { order[it] }
    // Dragging moves rows in the full list, so only when every row is showing in its own order.
    val canDrag = sort == "Custom" && !down && q.isEmpty() && shown.size == order.size
    // Edit: rename it, and (in its own order) drag tracks; the new name is kept when Done is tapped.
    var nameEdit by remember(id, editing) { mutableStateOf(summary.name) }
    fun finishEdit() { editing = false; val n = nameEdit.trim(); if (n.isNotEmpty() && n != summary.name) scope.launch { a.dao.rename(id, n) } }
    var offset by remember { mutableFloatStateOf(0f) }
    var rowH by remember { mutableIntStateOf(1) }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        item(key = "header") {
            PageHeader(summary.name, (if (summary.online) "online playlist · " else "library playlist · ") + trackStreamCount(localCount, streamCount, offline), shown,
                mark = { Mark(!summary.online, "pl:$id", canStar = true) }, onPlay = { scope.launch { a.dao.played(id) } },
                artContent = { PlaylistArt("pl:$id", summary.name, if (summary.online) "online" else "library", Modifier.fillMaxSize()) }) {
                SortControls(sort, down, PLAYLIST_TRACK_SORTS, { sort = it; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }) { down = !down }
                Spacer(Modifier.weight(1f))
                LinkText(if (editing) "Done" else "Edit", color = if (editing) P.accent else P.graphite) { if (editing) finishEdit() else editing = true }
                val autoDl = "pl:$id" in a.app.settings.autoDownload.collectAsStateWithLifecycle().value
                MoreButton(listOfNotNull(
                    (if (autoDl) "Stop downloading new tracks" else "Download new tracks") to {
                        a.app.settings.setAutoDownload("pl:$id", !autoDl)
                        a.snack(if (autoDl) "New tracks won't be downloaded" else "Downloading its streams with Playa")
                    },
                    "Rename" to { renaming = true },
                    (if ("pl:$id" in pinned) "Unpin" else "Pin to the front") to { a.app.settings.setPinned("pl:$id", "pl:$id" !in pinned) },
                    "New art" to { a.app.settings.newArt("pl:$id") },
                    "Delete playlist" to { a.deletePlaylists(listOf(id)) },
                ), tint = P.graphite)
            }
            if (editing) Column(Modifier.padding(horizontal = 18.dp)) {
                Text("Name", style = Type.meta)
                Field(nameEdit, { nameEdit = it }, "Name", onSubmit = { finishEdit() })
                if (!canDrag) Text("To drag tracks into a new order, choose Sort: Custom ↑ and clear the search.", style = Type.meta)
            }
            if (order.size > 8 || q.isNotEmpty()) Box(Modifier.padding(horizontal = 18.dp)) { Field(query, { query = it }, "Search this playlist") }
        }
        itemsIndexed(shown, key = { i, t -> "$i:${t.key}" }) { i, t ->
            val index by rememberUpdatedState(i)
            val lifted = editing && canDrag && i == dragging
            Box(Modifier.zIndex(if (lifted) 1f else 0f).graphicsLayer { if (lifted) translationY = offset }
                .onSizeChanged { rowH = it.height.coerceAtLeast(1) }.background(if (lifted) P.lifted else Color.Transparent)) {
                TrackRow(t, shown, i, ui.track?.key == t.key, RowPlace.InPlaylist(id, idx[i]), trailing = if (!editing || !canDrag) null else ({
                    Box(Modifier.size(width = 44.dp, height = 46.dp).pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { dragging = index; offset = 0f; haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
                            onDragEnd = {
                                dragging = -1; offset = 0f
                                // Whatever came or went meanwhile (a download taking a stream's place) counts too.
                                val now = stored.map { it.key }; val here = now.toHashSet(); val mine = order.map { it.key }.filter { it in here }
                                val keys = mine + (now - mine.toSet())
                                scope.launch { a.dao.replaceEntries(id, keys) }
                            },
                            onDragCancel = { dragging = -1; offset = 0f; order.clear(); order.addAll(stored) },
                        ) { c, d ->
                            c.consume(); offset += d.y
                            while (offset > rowH / 2f && dragging < order.size - 1) { order.add(dragging + 1, order.removeAt(dragging)); dragging++; offset -= rowH; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                            while (offset < -rowH / 2f && dragging > 0) { order.add(dragging - 1, order.removeAt(dragging)); dragging--; offset += rowH; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                        }
                    }, contentAlignment = Alignment.Center) { Text("≡", style = Type.nameBig.copy(color = if (lifted) P.accent else P.graphite)) }
                }))
            }
        }
        if (shown.isEmpty()) item { Text(when {
            q.isNotEmpty() -> "Nothing here matches \"$query\"."
            offline && streamCount > 0 -> "Its ${if (streamCount == 1) "stream is" else "$streamCount streams are"} hidden while Offline only is on."
            summary.online -> "Empty. Add streams or songs with + in Now Playing, or by holding a track and choosing Add to playlist."
            else -> "Empty. Add songs by holding a track and choosing Add to playlist, or with + in Now Playing."
        }, style = Type.deck, modifier = Modifier.padding(18.dp)) }
    }
    if (renaming) NamePopup("RENAME PLAYLIST", summary.name) { n -> renaming = false; if (n != null) scope.launch { a.dao.rename(id, n) } }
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
    var query by rememberSaveable(kind) { mutableStateOf("") }
    val q = query.trim().lowercase()
    val shown = sortedIndices(tracks, tracks.indices.filter { i -> q.isEmpty() || listOfNotNull(tracks[i].title, tracks[i].artist, tracks[i].album).any { q in it.lowercase() } },
        if (sort == "Added") "Custom" else sort, down).map { tracks[it] }
    TrackList(shown, ui, header = {
        item {
            PageHeader(name, when { kind == "most" -> "your 50 most played"; kind == "new" -> "new in the last seven days"; folder != null -> "everything in $folder"; else -> "every starred track" } + " · ${tracks.size} tracks", shown,
                artContent = { PlaylistArt("auto:$kind", name, "auto", Modifier.fillMaxSize()) }) {
                SortControls(sort, down, listOf(if (kind == "new") "Added" else "Custom") + PLAYLIST_TRACK_SORTS.drop(2), { sort = it }) { down = !down }
                Spacer(Modifier.weight(1f))
                val pinned by a.app.settings.pinned.collectAsStateWithLifecycle()
                MoreButton(listOfNotNull(
                    (if ("auto:$kind" in pinned) "Unpin" else "Pin to the front") to { a.app.settings.setPinned("auto:$kind", "auto:$kind" !in pinned) },
                    "New art" to { a.app.settings.newArt("auto:$kind") },
                    if (folder != null) "Remove from playlists" to { a.app.settings.setFolderPlaylist(folder, false); a.nav.pop() } else null,
                ), tint = P.graphite)
            }
            if (tracks.size > 8 || q.isNotEmpty()) Box(Modifier.padding(horizontal = 18.dp)) { Field(query, { query = it }, "Search this playlist") }
        }
        if (shown.isEmpty() && q.isNotEmpty()) item { Text("Nothing here matches \"$query\".", style = Type.deck, modifier = Modifier.padding(18.dp)) }
        else if (tracks.isEmpty()) item { Text(when { kind == "most" -> "Nothing played yet."; kind == "new" -> "Nothing new this week."; folder != null -> "No music in this folder."; else -> "No starred tracks yet. Tap ◆ beside a track to star it." }, style = Type.deck, modifier = Modifier.padding(18.dp)) }
    })
}

/** Tracks in [folder] or any folder inside it, in path then track order. */
fun inFolder(songs: List<Track>, folder: String) = songs.filter { it.folder == folder || it.folder?.startsWith("$folder/") == true }
    .sortedWith(compareBy({ it.folder }, { it.discNo }, { it.trackNo }, { it.title.lowercase() }))

fun autoName(kind: String) = AUTO_LISTS.firstOrNull { it.first == kind }?.second
    ?: if (kind == "new") "New this week" else if (kind.startsWith("folder:")) kind.substringAfterLast('/') else kind
