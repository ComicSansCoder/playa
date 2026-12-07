package app.playa.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.discover.ArtistInfo
import app.playa.discover.Release
import app.playa.online.Online
import app.playa.tagger.MusicBrainz
import kotlinx.coroutines.launch

/** "12 March 2026", "March 2026" or "2026" from a MusicBrainz date. */
fun shortDate(d: String): String {
    runCatching { return java.time.LocalDate.parse(d.take(10)).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy")) }
    runCatching { return java.time.YearMonth.parse(d.take(7)).format(java.time.format.DateTimeFormatter.ofPattern("MMM yyyy")) }
    return d.take(4)
}

/**
 * A release you don't have, greyed: its title, artist, date and type, and three buttons: Stream
 * (found on YouTube Music), Playa (downloaded in the app) and Seeker (searched on Soulseek).
 */
@UnstableApi
@Composable
fun ReleaseRow(r: Release, showArtist: Boolean, fresh: Boolean = false) {
    val a = LocalActions.current
    Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 8.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).alpha(0.6f)) {
                Text(r.title, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(if (showArtist) r.artist else null).joinToString(""), style = Type.nameSmall, maxLines = 1)
            }
            if (fresh) Text("●", style = Type.meta.copy(color = P.accent), modifier = Modifier.padding(horizontal = 6.dp))
            Text(listOf(shortDate(r.date), r.type).filter { it.isNotBlank() }.joinToString(" · "), style = Type.meta)
        }
        Row {
            LinkText("Stream", color = P.graphite) { a.getRelease(r, download = false) }
            LinkText("Playa", color = P.graphite) { a.getRelease(r, download = true) }
            LinkText("Seeker", color = P.graphite) { a.soulseekQuery("${r.artist} ${r.title}") }
        }
        Rule()
    }
}

/** Artist names in a sideways row; tap one for their page. */
@UnstableApi
@Composable
fun NameRow(names: List<Pair<String, String?>>) {
    val a = LocalActions.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp)) {
        names.forEach { (n, why) ->
            Column(Modifier.padding(4.dp).border(1.dp, P.hairline).tap { a.nav.push(Route.ArtistPage(n)) }.padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text(n, style = Type.name, maxLines = 1)
                if (why != null) Text(why, style = Type.meta, maxLines = 1)
            }
        }
    }
}

/**
 * An artist: what you have by them (albums, then other tracks), then the rest of their releases
 * greyed out with Stream / Playa / Seeker, then similar artists you don't have, then who they
 * appear with (members, bands, featured artists, labelmates). Reached by tapping an artist's name.
 */
@UnstableApi
@Composable
fun ArtistPage(name: String, ui: PlayerUi) {
    val a = LocalActions.current
    val lib by a.app.library.library.collectAsState()
    val offline by a.app.settings.offlineOnly.collectAsState()
    val tracks = remember(lib.songs, name) {
        val n = name.lowercase()
        lib.songs.filter { it.artist.lowercase() == n || it.artist.lowercase().contains(n) && n.length > 2 }
            .sortedWith(compareByDescending<Track> { it.year }.thenBy { it.album?.lowercase() ?: "￿" }.thenBy { it.discNo }.thenBy { it.trackNo })
    }
    val albums = remember(lib.albums, name) { lib.albums.filter { it.artist.equals(name, true) }.sortedByDescending { it.year } }
    val loose = remember(tracks, albums) { val inAlbums = albums.flatMap { it.tracks }.mapTo(HashSet()) { it.key }; tracks.filter { it.key !in inAlbums } }
    var info by remember(name) { mutableStateOf(a.app.artists.cached(name)) }
    var loading by remember(name) { mutableStateOf(false) }
    var err by remember(name) { mutableStateOf<String?>(null) }
    LaunchedEffect(name, offline) {
        if (info == null && !offline) {
            loading = true
            runCatching { a.app.artists.info(name) }.onSuccess { info = it }.onFailure { err = Online.explain(it) }
            loading = false
        }
    }
    val mine = remember(lib.songs) { lib.songs.mapTo(HashSet()) { it.artist.lowercase() } + lib.albums.map { it.artist.lowercase() } }
    val missing = remember(info, albums) {
        info?.discography.orEmpty().filter { r -> albums.none { MusicBrainz.similarity(it.name, r.title) >= 0.85 } && tracks.none { r.type == "Single" && MusicBrainz.similarity(it.title, r.title) >= 0.9 } }
    }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text(name, style = Type.nameBig, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(if (tracks.isEmpty()) "Nothing by them on the phone" else "${albums.size} ${if (albums.size == 1) "album" else "albums"} · ${tracks.size} ${if (tracks.size == 1) "track" else "tracks"} · ${fmt(tracks.sumOf { it.durationMs })}", style = Type.meta)
                if (tracks.isNotEmpty()) PlayShuffle(tracks)
            }
            Rule()
        }
        if (albums.isNotEmpty()) item { ListHeading("In your library") }
        albums.chunked(2).forEach { row ->
            item(key = "al:" + row.joinToString { it.id.toString() }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { al -> AlbumSquare(al, Modifier.weight(1f)) { a.nav.push(Route.AlbumPage(al.id)) } }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        if (loose.isNotEmpty()) {
            item { ListHeading(if (albums.isEmpty()) "In your library" else "Other tracks") }
            itemsIndexed(loose, key = { i, t -> "t:$i:${t.key}" }) { i, t -> TrackRow(t, loose, i, ui.track?.key == t.key) }
        }
        if (offline) item { Text("Their other releases, similar artists and who they appear with show when Offline only is off.", style = Type.deck, modifier = Modifier.padding(18.dp)) }
        if (loading) item {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = P.accent, trackColor = P.hairline)
            Text("Looking them up on MusicBrainz…", style = Type.meta, modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
        }
        err?.let { e -> item { Text(e, style = Type.deck, modifier = Modifier.padding(18.dp)) } }
        info?.let { i ->
            if (missing.isNotEmpty()) {
                item { ListHeading("Not in your library · ${missing.size}") }
                items(missing, key = { "r:" + it.id }) { r -> ReleaseRow(r, showArtist = false) }
            }
            val similar = i.similar.filter { it.lowercase() !in mine }.map { it to null }
            if (similar.isNotEmpty()) { item { ListHeading("Similar") }; item { NameRow(similar) } }
            if (i.appearsWith.isNotEmpty()) { item { ListHeading("Appears with") }; item { NameRow(i.appearsWith.map { it.name to it.why }) } }
            if (!loading) item {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    LinkText("Look up again", color = P.graphite, enabled = !offline) {
                        loading = true; err = null
                        a.app.scope.launch { runCatching { a.app.artists.info(name, refresh = true) }.onSuccess { info = it }.onFailure { err = Online.explain(it) }; loading = false }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(30.dp)) }
    }
}

/** "New from your artists": releases from the last 1–4 weeks (Settings) by artists you have. */
@UnstableApi
@Composable
fun ReleasesPage(ui: PlayerUi) {
    val a = LocalActions.current
    val r = a.app.releases
    val all by r.list.collectAsState()
    val weeks by a.app.settings.releaseWeeks.collectAsState()
    val checking by r.checking.collectAsState()
    val seenAtOpen = remember { a.app.settings.releaseSeen.value.split(',').toSet() }
    LaunchedEffect(all) { r.markSeen() }
    val list = remember(all, weeks) { r.recent(weeks) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text("New from your artists", style = Type.nameBig)
                Text("Albums, EPs and singles from the last ${if (weeks == 1) "week" else "$weeks weeks"} by artists in your library, from MusicBrainz. Checked once a day; the window is in Settings.", style = Type.meta)
                Row {
                    LinkText(if (checking) "Checking…" else "Check now", color = P.graphite, enabled = !checking) { r.check(force = true) }
                }
            }
            Rule()
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = P.accent, trackColor = P.hairline)
        }
        if (list.isEmpty() && !checking) item { Text("Nothing new yet.", style = Type.deck, modifier = Modifier.padding(18.dp)) }
        items(list, key = { it.id }) { rel -> ReleaseRow(rel, showArtist = true, fresh = rel.id !in seenAtOpen) }
    }
}
