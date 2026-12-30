package app.playa.ui

import androidx.compose.foundation.lazy.LazyRow
import app.playa.data.Album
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

/** What a release is, the way a record shop files it; nothing for what isn't known. */
fun kindOf(type: String?) = when (type) { "Album" -> "LP"; "EP" -> "EP"; "Single" -> "Single"; else -> null }
/** "LP · 6 Oct 2017", "EP · 2008", "2001". */
fun releaseLine(type: String?, date: String) = listOfNotNull(kindOf(type), shortDate(date).ifBlank { null }).joinToString(" · ")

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
    Row(Modifier.fillMaxWidth().tap { a.nav.push(Route.ReleasePage(r)) }.padding(horizontal = EDGE, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.alpha(0.8f)) { Artwork(r.art, 56.dp) }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp).alpha(0.75f)) {
            Text(r.title, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(r.artist.takeIf { showArtist }, if (showArtist) releaseLine(r.type, r.date).ifBlank { null } else shortDate(r.date).ifBlank { null }).joinToString(" · "), style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (fresh) Text("●", style = Type.meta.copy(color = P.accent), modifier = Modifier.padding(end = 4.dp))
        IconBtn(Glyph.Download, "Download ${r.title}", Modifier.offset(x = 10.dp), tint = P.graphite) { a.download(r) }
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
 * An artist: what you play most, your albums, your other songs (gathered by album where there are
 * several of one), then the releases you don't have by name (tap one for its songs), similar
 * artists you don't have, and who they appear with. Reached by tapping an artist's name.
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
            .sortedWith(compareByDescending<Track> { it.year }.thenBy { it.album?.lowercase() ?: "\uffff" }.thenBy { it.discNo }.thenBy { it.trackNo })
    }
    // Each song once, whatever albums and copies it's in.
    val once = remember(tracks) { songsOnce(tracks) }
    val counts by remember { a.dao.playCounts() }.collectAsStateWithLifecycle(emptyList())
    val top = remember(once, counts) { mostHeard(once, counts.associate { it.key to it.n }) }
    val albums = remember(lib.albums, name) { lib.albums.filter { it.artist.equals(name, true) }.sortedByDescending { it.year } }
    val (others, loose) = remember(tracks, albums, lib.albums) { gather(tracks, albums, lib.albums) }
    // What's known already shows at once; the rest fills in as it arrives.
    val look by remember(name) { a.app.artists.page(name) }.collectAsStateWithLifecycle()
    val info = look.info
    val loading = look.busy
    val err = look.error?.let { Online.explain(it) }
    LaunchedEffect(name, offline) { a.app.artists.open(name) }
    val mine = remember(lib.songs) { lib.songs.mapTo(HashSet()) { it.artist.lowercase() } + lib.albums.map { it.artist.lowercase() } }
    val missing by produceState(emptyList<Release>(), info?.discography, albums, tracks) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { notMine(info?.discography.orEmpty(), albums, tracks) }
    }
    val isBlocked = a.app.settings.blocked.collectAsStateWithLifecycle().value.any { it.equals(name, true) }
    // Singles stay folded, unless there's nothing else to show.
    var unfolded by androidx.compose.runtime.saveable.rememberSaveable(name) { mutableStateOf(false) }
    var allLoose by androidx.compose.runtime.saveable.rememberSaveable(name) { mutableStateOf(false) }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        item {
            Row(Modifier.padding(horizontal = EDGE).padding(top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text((if (a.artistStarred(name)) "★ " else "") + name, style = Type.nameBig, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (tracks.isEmpty()) "Not in your library yet" else listOfNotNull(
                        albums.size.takeIf { it > 0 }?.let { if (it == 1) "1 album" else "$it albums" }, songs(once.size)).joinToString(" · "), style = Type.meta, maxLines = 1)
                    if (isBlocked) Text("Blocked from autoplay", style = Type.meta.copy(color = P.accent), maxLines = 1, modifier = Modifier.tap { a.block(name, false) }.padding(vertical = 4.dp))
                }
                // Its songs here are only some of them, so all of it has a Play of its own.
                if (once.isNotEmpty()) { val all = once.map { it[0] }; PlayAllButton(all); ShuffleButton(all) }
                ContextDots({ artistMenu(a, name, once.map { it[0] }, isBlocked, albums.firstOrNull()?.artUri ?: tracks.firstOrNull()?.artUri) }, Modifier.offset(x = EDGE))
            }
            Rule()
        }
        if (top.isNotEmpty()) {
            item { ListHeading("Most played") }
            itemsIndexed(top, key = { i, t -> "m:$i:${t.key}" }) { i, t -> TrackRow(t, top, i, ui.track?.key == t.key, sub = featuring(t.artist, name) ?: t.album) }
        }
        if (albums.isNotEmpty()) {
            item { ListHeading("Albums") }
            item(key = "albums") {
                LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(albums, key = { it.id }) { al -> AlbumSquare(al, Modifier.width(140.dp), lines = 3) { a.nav.push(Route.AlbumPage(al.id)) } }
                }
            }
        }
        if (others.isNotEmpty() || loose.isNotEmpty()) item { ListHeading(if (albums.isEmpty() && top.isEmpty()) "In your library" else "Also in your library") }
        itemsIndexed(others, key = { _, (al, _) -> "o:${al.id}" }) { _, (al, n) ->
            GroupRow(Pick("al:${al.id}", al.name, { al.tracks }, starKey = "al:${al.id}"), al.name + if (al.year > 0) " (${al.year})" else "", songs(n), al.artUri) { a.nav.push(Route.AlbumPage(al.id)) }
        }
        val brief = loose.size > 6 && !allLoose
        itemsIndexed(if (brief) loose.take(5) else loose, key = { i, t -> "t:$i:${t.key}" }) { i, t -> TrackRow(t, loose, i, ui.track?.key == t.key, sub = featuring(t.artist, name) ?: t.album) }
        if (loose.size > 6) item(key = "loose") {
            Text(if (brief) "${loose.size - 5} more ▸" else "Fewer ▴", style = Type.action, modifier = Modifier.fillMaxWidth().tap { allLoose = !allLoose }.padding(horizontal = EDGE, vertical = 12.dp))
        }
        if (offline) item { Empty("The rest of their releases need a connection, and Playa is in offline mode.", "Online") { a.goOnline() } }
        if (loading && info == null) item { Loading("Looking up their releases", Modifier.padding(horizontal = 18.dp)) }
        err?.let { e -> if (!loading && !offline) item { Empty(e, "Retry") { a.app.artists.open(name, again = true) } } }
        info?.let { i ->
            val kinds = missing.groupBy { when (it.type) { "EP" -> "EPs"; "Single" -> "Singles"; else -> "Albums" } }
            val alone = kinds.keys == setOf("Singles")
            for (kind in listOf("Albums", "EPs", "Singles")) {
                val list = kinds[kind] ?: continue
                val shut = kind == "Singles" && !alone && !unfolded
                item(key = "h:$kind") {
                    if (kind != "Singles" || alone) ListHeading("$kind you don't have · ${list.size}")
                    else Box(Modifier.tap { unfolded = !unfolded }) { ListHeading("$kind you don't have · ${list.size}  ${if (shut) "▸" else "▾"}") }
                }
                if (!shut) itemsIndexed(list, key = { n, r -> "r:$kind:$n:" + r.id }) { _, r -> ReleaseRow(r, showArtist = false) }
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

/** [tracks] gathered by song: the same name, version and length is one song, on whatever album. The lossless copy, else the longest, is first. */
fun songsOnce(tracks: List<Track>): List<List<Track>> {
    val byName = LinkedHashMap<Pair<String, Set<String>>, MutableList<MutableList<Track>>>()
    for (t in tracks) {
        val same = byName.getOrPut(app.playa.data.Owned.norm(t.title).ifEmpty { t.title } to app.playa.data.Owned.version(t.title)) { ArrayList() }
        (same.firstOrNull { kotlin.math.abs(it[0].durationMs - t.durationMs) < 15_000 } ?: ArrayList<Track>().also { same += it }) += t
    }
    return byName.values.flatten().map { g -> g.sortedWith(compareBy({ it.isOnline }, { !lossless(it) }, { -it.durationMs })) }
}

/** The five heard most, if they're worth picking out of the rest. */
fun mostHeard(once: List<List<Track>>, counts: Map<String, Int>): List<Track> =
    if (once.size <= 5) emptyList() else once.map { g -> g[0] to g.sumOf { counts[it.key] ?: 0 } }.filter { it.second > 0 }.sortedByDescending { it.second }.take(5).map { it.first }

/** Songs outside the artist's own [albums]: the albums that hold several of them (with how many), and the rest one by one. */
fun gather(tracks: List<Track>, albums: List<Album>, all: List<Album>): Pair<List<Pair<Album, Int>>, List<Track>> {
    val inAlbums = albums.flatMapTo(HashSet()) { al -> al.tracks.map { it.key } }
    val rest = tracks.filter { it.key !in inAlbums }
    val byId = all.associateBy { it.id }
    val many = rest.filter { !it.isOnline && it.albumId in byId }.groupBy { it.albumId }.mapValues { songsOnce(it.value).size }.filter { it.value > 1 }
    return many.map { (id, n) -> byId.getValue(id) to n }.sortedByDescending { it.first.year } to songsOnce(rest.filter { it.isOnline || it.albumId !in many }).map { it[0] }
        // A stream seldom says its album, but songs of one have the same cover: they stay together, the most first.
        .groupBy { it.album ?: it.artUri?.substringBefore('=') ?: it.key }.values.sortedByDescending { it.size }.flatten()
}

/** Releases that aren't in the library: no album by that name, and for a single no song. */
fun notMine(all: List<Release>, albums: List<Album>, tracks: List<Track>) =
    all.filter { r -> albums.none { MusicBrainz.similarity(it.name, r.title) >= 0.85 } && tracks.none { r.type == "Single" && MusicBrainz.similarity(it.title, r.title) >= 0.9 } }

/** A release you don't have, as a pale square; tap it for its songs. */
@Composable
fun ReleaseSquare(r: Release, modifier: Modifier) {
    val a = LocalActions.current
    Column(modifier.tap { a.nav.push(Route.ReleasePage(r)) }.alpha(0.6f)) {
        Artwork(r.art, null, Modifier.fillMaxWidth().aspectRatio(1f))
        Text(r.title + if (r.year > 0) " (${r.year})" else "", style = Type.name, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
    }
}

/**
 * An album, EP or single you don't have: its songs, with ◆ or ★ on the ones you do. Nothing plays,
 * queues or downloads until it's asked to.
 */
@UnstableApi
@Composable
fun ReleasePage(r: Release, ui: PlayerUi) {
    val a = LocalActions.current
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    var tries by remember { mutableIntStateOf(0) }
    var tracks by remember(r.id) { mutableStateOf<List<Track>>(emptyList()) }
    // By name only: what MusicBrainz lists when YouTube Music doesn't have it.
    var names by remember(r.id) { mutableStateOf<List<app.playa.tagger.ReleaseTrack>>(emptyList()) }
    var wrong by remember(r.id) { mutableStateOf<String?>(null) }
    var busy by remember(r.id) { mutableStateOf(!offline) }
    LaunchedEffect(r.id, offline, tries) {
        if (offline || tracks.isNotEmpty()) { busy = false; return@LaunchedEffect }
        busy = true; wrong = null
        try { tracks = a.app.artists.tracks(r) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: IllegalStateException) {
            wrong = "YouTube Music doesn't have this one by its name, so it can't be played here."
            names = try { a.app.artists.songNames(r) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyList() }
        }
        catch (e: Exception) { wrong = Online.explain(e) }
        busy = false
    }
    val art = r.art ?: tracks.firstOrNull()?.artUri
    val line = listOfNotNull(songs(maxOf(tracks.size, names.size)).takeIf { tracks.isNotEmpty() || names.isNotEmpty() }, tracks.sumOf { it.durationMs }.takeIf { it > 0 }?.let(::span)).joinToString(" · ")
    Column(Modifier.fillMaxSize()) {
        PageHeader(r.title, r.artist, art = art, info = releaseLine(r.type, r.date), onSub = { a.nav.push(Route.ArtistPage(r.artist)) }) {
            Text(line, style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            ShuffleButton(tracks)
            ContextDots({ releaseMenu(a, r, tracks, art) })
        }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        LazyColumn(Modifier.weight(1f).fillMaxWidth().snakeRail(listState), state = listState) {
            itemsIndexed(tracks, key = { i, t -> "$i:${t.key}" }) { i, t -> TrackRow(t, tracks, i, ui.track?.key == t.key, sub = featuring(t.artist, r.artist), number = "%02d".format(i + 1)) }
            if (busy) item { Loading("Finding its songs", Modifier.padding(horizontal = EDGE)) }
            if (offline && tracks.isEmpty()) item { Empty("Its songs need a connection, and Playa is in offline mode.", "Online") { a.goOnline() } }
            else wrong?.let { w -> item { if (names.isNotEmpty() || w.startsWith("YouTube Music")) Empty(w, "Search") { a.search("${r.artist} ${r.title}") } else Empty(w, "Retry") { tries++ } } }
            itemsIndexed(names, key = { i, _ -> "n:$i" }) { _, n -> PaleSong(n) { a.search("${r.artist} ${n.tags.title}") } }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** A song that isn't on the phone, in its place in an album: pale, with what fetches it at its end. */
@Composable
fun PaleSong(s: app.playa.tagger.ReleaseTrack, onDownload: (() -> Unit)? = null, onTap: () -> Unit) {
    Row(Modifier.fillMaxWidth().tap(onTap).padding(horizontal = EDGE, vertical = 7.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("%02d".format(s.tags.track ?: 0), style = Type.body.copy(color = P.off), textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.width(46.dp))
        Text(s.tags.title, style = Type.name.copy(color = P.off), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 14.dp, end = 4.dp))
        if (onDownload != null) IconBtn(Glyph.Download, "Download ${s.tags.title}", tint = P.graphite, size = 40.dp, iconSize = 20.dp, onClick = onDownload)
        Text(if (s.lengthMs > 0) fmt(s.lengthMs) else "", style = Type.nameSmall.copy(color = P.off), textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.widthIn(min = 44.dp))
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
