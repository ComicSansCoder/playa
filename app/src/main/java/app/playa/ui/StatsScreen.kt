package app.playa.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.time.Instant
import kotlinx.coroutines.launch
import app.playa.data.ArtistCount
import app.playa.data.Owned
import app.playa.data.PlayCount
import app.playa.data.Track
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DAY = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.getDefault())
private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())

private fun hours(ms: Long): String {
    val m = ms / 60_000
    return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
}

/** History and listening stats, from what Playa has recorded (30 seconds or more of a track). */
@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StatsScreen(ui: PlayerUi) {
    val a = LocalActions.current
    val dao = a.dao
    var span by rememberSaveable { mutableStateOf("Week") }
    val now = remember { System.currentTimeMillis() }
    val since = when (span) { "Week" -> now - 7 * 86_400_000L; "Month" -> now - 30 * 86_400_000L; else -> 0L }
    val week by remember(now) { dao.listenedMs(now - 7 * 86_400_000L) }.collectAsStateWithLifecycle(0L)
    val all by remember { dao.listenedMs(0) }.collectAsStateWithLifecycle(0L)
    val plays by remember(since) { dao.playCount(since) }.collectAsStateWithLifecycle(0)
    // More rows than are shown: the same song as a file and as a stream (or an artist spelled two
    // ways, or as their "- Topic" channel) are counted together, then the top ones kept.
    val rawTracks by remember(since) { dao.topTracks(since, 200) }.collectAsStateWithLifecycle(emptyList())
    val rawArtists by remember(since) { dao.topArtists(since, 200) }.collectAsStateWithLifecycle(emptyList())
    val topTracks = remember(rawTracks) { mergeTracks(rawTracks, a::localOf).take(10) }
    val topArtists = remember(rawArtists) { mergeArtists(rawArtists).take(8) }
    val topAlbums by remember(since) { dao.topAlbums(since, 8) }.collectAsStateWithLifecycle(emptyList())
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val history by remember { dao.history(100) }.collectAsStateWithLifecycle(emptyList())
    val deleted by a.app.trash.items.collectAsStateWithLifecycle()

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState).padding(horizontal = EDGE), state = listState) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Stat("This week", hours(week), Modifier.weight(1f))
                Stat("All time", hours(all), Modifier.weight(1f))
            }
            Switcher(listOf("Week", "Month", "All time"), span) { span = it }
            Text(if (plays == 1) "1 listen" else "$plays listens", style = Type.meta)
        }
        item { Kicker("Top tracks") }
        if (topTracks.isEmpty()) item { Text("Songs count here after 30 seconds of listening.", style = Type.deck); LinkText("Library") { a.section("Library") } }
        itemsIndexed(topTracks, key = { i, r -> "tt:$i:" + r.track.key }) { i, r ->
            Row(Modifier.fillMaxWidth().tap { a.play(topTracks.map { it.track }, i) }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", style = Type.meta, modifier = Modifier.width(26.dp))
                Artwork(r.track.artUri, 40.dp)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(r.track.title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(r.track.artist.replace(Regex("(?i)\\s*-\\s*topic$"), ""), style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text("${r.plays}×", style = Type.meta, textAlign = TextAlign.End)
            }
        }
        item { Kicker("Top albums") }
        if (topAlbums.isEmpty()) item { Text("Albums you listen to from your files show here.", style = Type.deck) }
        itemsIndexed(topAlbums, key = { i, r -> "tal:$i:" + r.album }) { i, r ->
            val max = topAlbums.first().plays.coerceAtLeast(1)
            val local = lib.albums.firstOrNull { it.id == r.albumId } ?: lib.albums.firstOrNull { it.name == r.album }
            Row(Modifier.fillMaxWidth().tap { a.nav.push(if (local != null) Route.AlbumPage(local.id) else Route.ArtistPage(r.artist)) }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", style = Type.meta, modifier = Modifier.width(26.dp))
                Artwork(r.artUri, 40.dp)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(r.album, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(r.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box(Modifier.padding(top = 3.dp).fillMaxWidth(r.plays / max.toFloat()).height(3.dp).background(P.accent))
                }
                Text("${r.plays}×  ${hours(r.ms)}", style = Type.meta, textAlign = TextAlign.End)
            }
        }
        item { Kicker("Top artists") }
        itemsIndexed(topArtists, key = { i, r -> "ta:$i:" + r.artist }) { i, r ->
            val max = topArtists.first().plays.coerceAtLeast(1)
            Column(Modifier.fillMaxWidth().tap { a.nav.push(Route.ArtistPage(r.artist)) }.padding(vertical = 5.dp)) {
                Row {
                    Text("${i + 1}", style = Type.meta, modifier = Modifier.width(26.dp))
                    Text(r.artist, style = Type.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${r.plays}×  ${hours(r.ms)}", style = Type.meta)
                }
                // A plain bar of squares, scaled to the top artist.
                Box(Modifier.padding(start = 26.dp, top = 3.dp).fillMaxWidth(r.plays / max.toFloat()).height(3.dp).background(P.accent))
            }
        }
        item { Kicker("History") }
        var lastDay = ""
        // Listens and deleted playlists, newest first; a deleted playlist can be put back from here.
        val events: List<Pair<Long, Any>> = (history.mapIndexed { i, h -> h.at to (i to h) } + deleted.map { it.at to it }).sortedByDescending { it.first }
        events.forEachIndexed { n, (at, e) ->
            val z = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
            val day = z.format(DAY)
            if (day != lastDay) { lastDay = day; stickyHeader(key = "d:$day:$n") { ListHeading(day) } }
            if (e is app.playa.data.DeletedPlaylist) item(key = "x:${e.at}:${e.playlist.id}") {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(z.format(TIME), style = Type.meta, modifier = Modifier.width(52.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Deleted playlist", style = Type.nameSmall, maxLines = 1)
                        Text(e.playlist.name, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (e.keys.size == 1) "1 track" else "${e.keys.size} tracks", style = Type.meta)
                    }
                    LinkText("Undo", color = P.accent) { a.restorePlaylist(e) }
                }
            }
            @Suppress("UNCHECKED_CAST") val (i, h) = (e as? Pair<Int, app.playa.data.HistoryRow>) ?: return@forEachIndexed
            item(key = "h:${h.playId}:${h.at}") {
                // Right to left takes this one listen out of the history (and the stats); Undo puts it back.
                SwipeRow(emptyList(), SwipeAction("Remove") {
                    a.app.scope.launch {
                        a.dao.deletePlay(h.playId)
                        a.undoable("Deleted from history") { a.app.scope.launch { a.dao.insertPlay(app.playa.data.Play(h.playId, h.track.key, h.at, h.playMs)) } }
                    }
                }) {
                Row(Modifier.fillMaxWidth().tap { a.play(history.map { it.track }, i) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(z.format(TIME), style = Type.meta, modifier = Modifier.width(52.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.track.title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(h.track.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                }
            }
        }
        item { Spacer(Modifier.height(40.dp)) }
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    Column(modifier.padding(vertical = 8.dp)) {
        Text(value, style = Type.headline)
        Text(label.uppercase(), style = Type.kicker.copy(color = P.graphite, fontSize = Type.kicker.fontSize * 0.85f))
    }
}

/** An artist as one name: no "- Topic" or "VEVO", case and punctuation ignored. */
private fun artistKey(s: String) = Owned.norm(s.replace(Regex("(?i)\\s*-\\s*topic$"), "").replace(Regex("(?i)vevo$"), ""))

/**
 * The same song counted once: a stream and the file it was downloaded as, or two copies of a file.
 * Shown as the file where there is one, else the most played copy.
 */
internal fun mergeTracks(rows: List<PlayCount>, localOf: (Track) -> Track): List<PlayCount> =
    rows.groupBy { r -> val t = localOf(r.track); artistKey(t.artist) + "|" + Owned.norm(t.title).ifEmpty { t.title.lowercase() } }.values.map { g ->
        val shown = g.map { localOf(it.track) }.firstOrNull { !it.isOnline } ?: g.maxBy { it.plays }.track
        PlayCount(shown, g.sumOf { it.plays }, g.sumOf { it.ms })
    }.sortedWith(compareByDescending<PlayCount> { it.plays }.thenByDescending { it.ms })

/** An artist counted once however they're written; shown as the spelling played most (not a Topic channel). */
internal fun mergeArtists(rows: List<ArtistCount>): List<ArtistCount> =
    rows.groupBy { artistKey(it.artist).ifEmpty { it.artist.lowercase() } }.values.map { g ->
        val name = g.sortedWith(compareBy<ArtistCount> { Regex("(?i)-\\s*topic$").containsMatchIn(it.artist) }.thenByDescending { it.plays }).first().artist
        ArtistCount(name.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim(), g.sumOf { it.plays }, g.sumOf { it.ms })
    }.sortedWith(compareByDescending<ArtistCount> { it.plays }.thenByDescending { it.ms })
