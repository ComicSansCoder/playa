package app.playa.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import java.time.Instant
import java.time.LocalDate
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
    val week by dao.listenedMs(now - 7 * 86_400_000L).collectAsState(0L)
    val all by dao.listenedMs(0).collectAsState(0L)
    val plays by dao.playCount(since).collectAsState(0)
    val days by dao.playDays().collectAsState(emptyList())
    val topTracks by dao.topTracks(since, 10).collectAsState(emptyList())
    val topArtists by dao.topArtists(since, 8).collectAsState(emptyList())
    val topAlbums by dao.topAlbums(since, 8).collectAsState(emptyList())
    val lib by a.app.library.library.collectAsState()
    val history by dao.history(100).collectAsState(emptyList())
    val streak = remember(days) {
        val today = LocalDate.now().toEpochDay()
        var n = 0
        // Days in a row with at least one listen, ending today or yesterday.
        var expect = if (days.firstOrNull() == today) today else today - 1
        for (d in days) { if (d == expect) { n++; expect-- } else if (d < expect) break }
        n
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Stat("This week", hours(week), Modifier.weight(1f))
                Stat("All time", hours(all), Modifier.weight(1f))
                Stat("Days in a row", streak.toString(), Modifier.weight(1f))
            }
            Switcher(listOf("Week", "Month", "All time"), span) { span = it }
            Text("$plays plays", style = Type.meta)
        }
        item { Kicker("Top tracks") }
        if (topTracks.isEmpty()) item { Text("Nothing yet. Tracks count once they've played for 30 seconds.", style = Type.deck) }
        itemsIndexed(topTracks, key = { _, r -> "tt:" + r.track.key }) { i, r ->
            Row(Modifier.fillMaxWidth().tap { a.play(topTracks.map { it.track }, i) }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", style = Type.meta, modifier = Modifier.width(26.dp))
                Artwork(r.track.artUri, 40.dp)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(r.track.title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(r.track.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text("${r.plays}×", style = Type.meta, textAlign = TextAlign.End)
            }
        }
        item { Kicker("Top albums") }
        if (topAlbums.isEmpty()) item { Text("No albums yet.", style = Type.deck) }
        itemsIndexed(topAlbums, key = { _, r -> "tal:" + r.album + r.artist }) { i, r ->
            val max = topAlbums.first().plays.coerceAtLeast(1)
            val local = lib.albums.firstOrNull { it.id == r.albumId } ?: lib.albums.firstOrNull { it.name == r.album }
            Row(Modifier.fillMaxWidth().tap { if (local != null) a.nav.push(Route.AlbumPage(local.id)) }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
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
        itemsIndexed(topArtists, key = { _, r -> "ta:" + r.artist }) { i, r ->
            val max = topArtists.first().plays.coerceAtLeast(1)
            Column(Modifier.padding(vertical = 5.dp)) {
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
        history.forEachIndexed { i, h ->
            val z = Instant.ofEpochMilli(h.at).atZone(ZoneId.systemDefault())
            val day = z.format(DAY)
            if (day != lastDay) { lastDay = day; stickyHeader(key = "d:$day:$i") { ListHeading(day) } }
            item(key = "h:$i:${h.at}") {
                Row(Modifier.fillMaxWidth().tap { a.play(history.map { it.track }, i) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(z.format(TIME), style = Type.meta, modifier = Modifier.width(52.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.track.title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(h.track.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
