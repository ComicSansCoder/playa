package app.playa.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 8.dp)) {
        Box(Modifier.padding(top = 2.dp, end = 12.dp).alpha(0.8f)) { Artwork(r.art, 72.dp) }
        Column(Modifier.weight(1f)) {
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
            Rule(modifier = Modifier.padding(top = 4.dp))
        }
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
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    // Files, and the streams saved in your playlists.
    val songs by a.app.songs.collectAsStateWithLifecycle()
    val tracks = remember(songs, name) {
        val n = name.lowercase()
        songs.filter { it.artist.lowercase() == n || it.artist.lowercase().contains(n) && n.length > 2 }
            .sortedWith(compareByDescending<Track> { it.year }.thenBy { it.album?.lowercase() ?: "￿" }.thenBy { it.discNo }.thenBy { it.trackNo })
    }
    val albums = remember(lib.albums, name) { lib.albums.filter { it.artist.equals(name, true) }.sortedByDescending { it.year } }
    val loose = remember(tracks, albums) { val inAlbums = albums.flatMap { it.tracks }.mapTo(HashSet()) { it.key }; tracks.filter { it.key !in inAlbums } }
    // What's known already shows at once; the rest fills in as it arrives.
    val look by remember(name) { a.app.artists.page(name) }.collectAsStateWithLifecycle()
    val info = look.info
    val loading = look.busy
    val err = look.error?.let { Online.explain(it) }
    LaunchedEffect(name, offline) { a.app.artists.open(name) }
    val mine = remember(lib.songs) { lib.songs.mapTo(HashSet()) { it.artist.lowercase() } + lib.albums.map { it.artist.lowercase() } }
    val missing by produceState(emptyList<Release>(), info?.discography, albums, tracks) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            info?.discography.orEmpty().filter { r -> albums.none { MusicBrainz.similarity(it.name, r.title) >= 0.85 } && tracks.none { r.type == "Single" && MusicBrainz.similarity(it.title, r.title) >= 0.9 } }
        }
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        item {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Text(name, style = Type.nameBig, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    // ☆ / ★: starred artists lead the ★ feed on Home, and autoplay leans to them.
                    val starred = a.artistStarred(name)
                    Text(if (starred) "★" else "☆", style = Type.nameBig.copy(color = if (starred) P.accent else P.graphite),
                        modifier = Modifier.tap { a.toggleArtistStar(name) }.padding(start = 10.dp, end = 4.dp))
                }
                Text(if (tracks.isEmpty()) "Nothing by them in your library" else (if (albums.isEmpty()) "" else "${albums.size} ${if (albums.size == 1) "album" else "albums"} · ") + "${tracks.size} ${if (tracks.size == 1) "track" else "tracks"} · ${fmt(tracks.sumOf { it.durationMs })}", style = Type.meta)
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
            itemsIndexed(loose, key = { i, t -> "t:$i:${t.key}" }) { i, t -> TrackRow(t, loose, i, ui.track?.key == t.key, sub = featuring(t.artist, name)) }
        }
        if (offline) item { Text("More when online.", style = Type.deck, modifier = Modifier.padding(18.dp)) }
        if (loading && info == null) item { Loading("Looking up their releases", Modifier.padding(horizontal = 18.dp)) }
        err?.let { e -> item { Text(e, style = Type.deck, modifier = Modifier.padding(18.dp)) } }
        info?.let { i ->
            if (missing.isNotEmpty()) {
                item { ListHeading("Not in your library · ${missing.size}") }
                itemsIndexed(missing, key = { n, r -> "r:$n:" + r.id }) { _, r -> ReleaseRow(r, showArtist = false) }
            }
            val similar = i.similar.filter { it.lowercase() !in mine }.map { it to null }
            if (similar.isNotEmpty()) { item { ListHeading("Similar") }; item { NameRow(similar) } }
            if (i.appearsWith.isNotEmpty()) { item { ListHeading("Appears with") }; item { NameRow(i.appearsWith.map { it.name to it.why }) } }
            if (loading) item { Loading("Looking again", Modifier.padding(horizontal = 18.dp)) }
            else item {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    LinkText("Look up again", color = P.graphite, enabled = !offline) { a.app.artists.open(name, again = true) }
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
    val all by r.list.collectAsStateWithLifecycle()
    val weeks by a.app.settings.releaseWeeks.collectAsStateWithLifecycle()
    val checking by r.checking.collectAsStateWithLifecycle()
    val seenAtOpen = remember { a.app.settings.releaseSeen.value.split(',').toSet() }
    LaunchedEffect(all) { r.markSeen() }
    val list = remember(all, weeks) { r.recent(weeks) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        item {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text("New from your artists", style = Type.nameBig)
                Text("Last ${if (weeks == 1) "week" else "$weeks weeks"}", style = Type.meta)
                Row {
                    LinkText("Check now", color = P.graphite, enabled = !checking) { r.check(force = true) }
                }
            }
            Rule()
            if (checking) Loading("Checking", Modifier.padding(horizontal = 18.dp))
        }
        if (list.isEmpty() && !checking) item { Text("Nothing new yet.", style = Type.deck, modifier = Modifier.padding(18.dp)) }
        itemsIndexed(list, key = { n, r -> "$n:" + r.id }) { _, rel -> ReleaseRow(rel, showArtist = true, fresh = rel.id !in seenAtOpen) }
    }
}
