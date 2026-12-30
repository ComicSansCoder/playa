package app.playa.ui

import androidx.compose.material.icons.sharp.StarBorder
import androidx.compose.material.icons.sharp.Star
import androidx.compose.material.icons.sharp.Download
import androidx.compose.material.icons.Icons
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
 * A release you don't have, greyed: tap it to stream it (found on YouTube Music), or download it
 * the way Settings says (with Playa or Seeker).
 */
@UnstableApi
@Composable
fun ReleaseRow(r: Release, showArtist: Boolean, fresh: Boolean = false) {
    val a = LocalActions.current
    Row(Modifier.fillMaxWidth().tap { a.getRelease(r, download = false) }.padding(horizontal = EDGE, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.alpha(0.8f)) { Artwork(r.art, 56.dp) }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp).alpha(0.75f)) {
            Text(r.title, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(r.artist.takeIf { showArtist }, shortDate(r.date).takeIf { it.isNotBlank() }, r.type.takeIf { it.isNotBlank() }).joinToString(" · "), style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (fresh) Text("●", style = Type.meta.copy(color = P.accent), modifier = Modifier.padding(end = 4.dp))
        IconBtn(Icons.Sharp.Download, "Download ${r.title}", Modifier.offset(x = 10.dp), tint = P.graphite) { a.download(r) }
    }
}

/** Artist names in a sideways row; tap one for their page. */
@UnstableApi
@Composable
fun NameRow(names: List<Pair<String, String?>>) {
    val a = LocalActions.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        names.forEach { (n, why) ->
            Column(Modifier.border(1.dp, P.hairline).tap { a.nav.push(Route.ArtistPage(n)) }.padding(horizontal = 10.dp, vertical = 6.dp)) {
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
            Row(Modifier.padding(horizontal = EDGE).padding(top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(name, style = Type.nameBig, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (tracks.isEmpty()) "Not in your library yet" else listOfNotNull(
                        albums.size.takeIf { it > 0 }?.let { if (it == 1) "1 album" else "$it albums" }, songs(tracks.size)).joinToString(" · "), style = Type.meta)
                }
                // Its songs here are only the ones outside your albums, so all of it has a Play of its own.
                if (tracks.isNotEmpty()) { PlayAllButton(tracks); ShuffleButton(tracks) }
                // ☆ / ★: starred artists lead the ★ feed on Home, and autoplay leans to them.
                val starred = a.artistStarred(name)
                IconBtn(if (starred) Icons.Sharp.Star else Icons.Sharp.StarBorder, if (starred) "Unstar" else "Star", Modifier.offset(x = 10.dp), tint = if (starred) P.accent else P.graphite) { a.toggleArtistStar(name) }
            }
            Rule()
        }
        if (albums.isNotEmpty()) item { ListHeading("In your library") }
        albums.chunked(2).forEach { row ->
            item(key = "al:" + row.joinToString { it.id.toString() }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { al -> AlbumSquare(al, Modifier.weight(1f)) { a.nav.push(Route.AlbumPage(al.id)) } }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        if (loose.isNotEmpty()) {
            item { ListHeading(if (albums.isEmpty()) "In your library" else "Other tracks") }
            itemsIndexed(loose, key = { i, t -> "t:$i:${t.key}" }) { i, t -> TrackRow(t, loose, i, ui.track?.key == t.key, sub = featuring(t.artist, name)) }
        }
        if (offline) item { Empty("The rest of their releases need a connection, and Playa is in offline mode.", "Online") { a.goOnline() } }
        if (loading && info == null) item { Loading("Looking up their releases", Modifier.padding(horizontal = 18.dp)) }
        err?.let { e -> if (!loading && !offline) item { Empty(e, "Retry") { a.app.artists.open(name, again = true) } } }
        info?.let { i ->
            if (missing.isNotEmpty()) {
                item { ListHeading("Not in your library · ${missing.size}") }
                itemsIndexed(missing, key = { n, r -> "r:$n:" + r.id }) { _, r -> ReleaseRow(r, showArtist = false) }
            }
            val similar = i.similar.filter { it.lowercase() !in mine }.map { it to null }
            if (similar.isNotEmpty()) { item { ListHeading("Similar") }; item { NameRow(similar) } }
            if (i.appearsWith.isNotEmpty()) { item { ListHeading("Appears with") }; item { NameRow(i.appearsWith.map { it.name to it.why }) } }
            if (loading) item { Loading("Looking again", Modifier.padding(horizontal = 18.dp)) }
            else if (err == null) item { LinkText("Refresh", Modifier.padding(horizontal = EDGE, vertical = 8.dp), color = P.graphite, enabled = !offline) { a.app.artists.open(name, again = true) } }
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
            Column(Modifier.padding(horizontal = EDGE, vertical = 10.dp)) {
                Text("New from your artists", style = Type.nameBig)
                Text("Last ${if (weeks == 1) "week" else "$weeks weeks"}", style = Type.meta)
                LinkText("Check", color = P.graphite, enabled = !checking) { if (a.app.settings.offlineOnly.value) a.offline { r.check(force = true) } else r.check(force = true) }
            }
            Rule()
            if (checking) Loading("Checking", Modifier.padding(horizontal = 18.dp))
        }
        if (list.isEmpty() && !checking) item { Empty("Nothing new from artists in your library in the last ${if (weeks == 1) "week" else "$weeks weeks"}.", if (weeks < 4) "Longer" else null) { a.app.settings.setReleaseWeeks(4) } }
        itemsIndexed(list, key = { n, r -> "$n:" + r.id }) { _, rel -> ReleaseRow(rel, showArtist = true, fresh = rel.id !in seenAtOpen) }
    }
}
