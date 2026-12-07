package app.playa.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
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
    val list by dl.list.collectAsState()
    val lib by a.app.library.library.collectAsState()
    val active = list.filter { it.state == "queued" || it.state == "running" }
    val finished = list.filter { it.state == "done" || it.state == "failed" }.sortedByDescending { it.at }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 40.dp)) {
        if (list.isEmpty()) item {
            Column(Modifier.padding(18.dp)) {
                Text("Nothing downloaded in Playa yet.", style = Type.deck)
                Text("Add to library on any online track, then choose In-app. Files are saved to \"${app.playa.download.Downloads.FOLDER}\" in your library folder.", style = Type.meta)
            }
        }
        if (active.isNotEmpty()) {
            item { ListHeading("Downloading · ${active.size}") }
            items(active, key = { it.id }) { d -> Row(d) { LinkText("Stop", color = P.graphite) { dl.cancel(d.id) } } }
        }
        if (finished.isNotEmpty()) {
            item { ListHeading("Finished · ${finished.size}") { LinkText("Clear list", color = P.graphite) { dl.clearFinished() } } }
            items(finished, key = { it.id }) { d ->
                val file = d.file?.let { f -> lib.songs.firstOrNull { it.uri == f } }
                Row(d, onTap = file?.let { f -> { a.play(listOf(f), 0) } }) {
                    if (d.state == "failed") LinkText("Retry") { dl.retry(d.id) }
                }
            }
        }
    }
}

@Composable
private fun Row(d: Download, onTap: (() -> Unit)? = null, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().then(if (onTap != null) Modifier.tap(onTap) else Modifier).padding(start = 18.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Artwork(d.track.artUri, 46.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 6.dp)) {
            Text(d.track.title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(d.track.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when (d.state) {
                "running" -> {
                    LinearProgressIndicator(progress = { d.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(2.dp), color = P.accent, trackColor = P.hairline)
                    Text(if (d.total > 0) "%.1f of %.1f MB".format(d.done / 1_048_576.0, d.total / 1_048_576.0) else "Starting", style = Type.meta)
                }
                "queued" -> Text("Waiting", style = Type.meta)
                "failed" -> Text(d.error ?: "Failed", style = Type.meta.copy(color = P.accent), maxLines = 3)
                else -> Text("Saved · ${d.name ?: ""}", style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        action()
    }
}
