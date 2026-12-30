package app.playa.ui

import androidx.compose.material.icons.sharp.Refresh
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.download.Download

/**
 * In-app downloads: what's downloading (with progress, Stop), then what finished or failed.
 * Tap a finished one to play the file; a failed one can be retried.
 */
@UnstableApi
@Composable
fun DownloadsScreen(ui: PlayerUi) {
    val a = LocalActions.current
    val dl = a.app.downloads
    val list by dl.list.collectAsStateWithLifecycle()
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val folders by a.app.settings.musicFolders.collectAsStateWithLifecycle()
    val addFolder = rememberAddFolder()
    val active = list.filter { it.state in app.playa.download.Downloads.ACTIVE }
    val finished = list.filter { it.state == "done" || it.state == "failed" }.sortedByDescending { it.at }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState, contentPadding = PaddingValues(bottom = 40.dp)) {
        if (list.isEmpty()) item { Empty("Nothing downloaded yet. Find a song and choose Download in its menu.", "Search") { a.search() } }
        if (active.isNotEmpty()) {
            item { ListHeading("Downloading · ${active.size}") }
            items(active, key = { it.id }) { d -> Row(d) {
                if (d.state == "wifi") LinkText("Now", color = P.graphite) { a.app.settings.setWifiOnly(false); a.undoable("Downloading on mobile data too") { a.app.settings.setWifiOnly(true) } }
                IconBtn(Icons.Sharp.Close, "Stop", tint = P.graphite) { dl.cancel(d.id) } } }
        }
        if (finished.isNotEmpty()) {
            item { ListHeading("Finished · ${finished.size}") { LinkText("Clear", color = P.graphite) { dl.clearFinished() } } }
            items(finished, key = { it.id }) { d ->
                val file = d.file?.let { f -> lib.songs.firstOrNull { it.uri == f } }
                Row(d, onTap = file?.let { f -> { a.play(listOf(f), 0) } }) {
                    // No folder to save to is the one failure trying again can't mend.
                    if (d.state == "failed") { if (folders.isEmpty()) LinkText("Folder") { addFolder() } else IconBtn(Icons.Sharp.Refresh, "Retry", tint = P.accent) { dl.retry(d.id) } }
                }
            }
        }
    }
}

@Composable
private fun Row(d: Download, onTap: (() -> Unit)? = null, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().then(if (onTap != null) Modifier.tap(onTap) else Modifier).padding(start = EDGE, end = 8.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Artwork(d.track.artUri, 46.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 6.dp)) {
            val (artist, title) = app.playa.data.Names.shown(d.track)
            Text(title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when (d.state) {
                "running" -> {
                    Loading(if (d.total > 0) "%.0f%% · %.1f of %.1f MB".format(d.fraction * 100, d.done / 1_048_576.0, d.total / 1_048_576.0) else "Starting")
                }
                "queued" -> Text(if (d.done > 0) "Paused · %.1f MB".format(d.done / 1_048_576.0) else "Waiting", style = Type.meta)
                "wifi" -> Text("Waiting for Wi-Fi", style = Type.meta)
                "failed" -> Text(d.error ?: "Failed", style = Type.meta.copy(color = P.accent), maxLines = 3)
                else -> {}
            }
        }
        action()
    }
}
