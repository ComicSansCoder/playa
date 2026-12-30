package app.playa.ui

import app.playa.tagger.TagSet
import app.playa.tagger.MusicBrainz
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.material3.Icon
import app.playa.data.Heard
import app.playa.data.Limits

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Album
import app.playa.data.PlaylistSummary
import app.playa.data.Track
import app.playa.importer.ImportResult
import app.playa.importer.AppleMusicImport
import app.playa.importer.SharedSync
import app.playa.online.Online
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId


/** One line of the feed. */
private sealed interface Cell {
    /** Up to two closed albums. */
    data class Squares(val albums: List<Album>) : Cell
    /** An open album: its cover with its details beside it; its tracks follow. */
    data class Open(val album: Album, val tracks: List<Track>) : Cell
    data class AlbumTrack(val track: Track, val album: Album, val index: Int, val tracks: List<Track>) : Cell
    /** A track not in a complete album (an incomplete one, or none). */
    data class Loose(val track: Track, val list: List<Track>, val index: Int, val head: String?) : Cell
    /** Starred artists, side by side (the ★ feed). */
    data class Artists(val names: List<String>) : Cell
    /** Starred playlists, yours and synced ones, side by side (the ★ feed). */
    data class Lists(val mine: List<ListTile>, val synced: List<app.playa.data.SharedList>) : Cell
}

/** The artist an album is filed under, without "The" for sorting. */
private fun sortName(s: String) = s.trim().lowercase().removePrefix("the ").trim()
/** The rail letter for an artist: accents dropped ("Ö" files under O), anything else under #. */
private fun artistLetter(h: String) = java.text.Normalizer.normalize(sortName(h), java.text.Normalizer.Form.NFD)
    .firstOrNull()?.uppercaseChar()?.takeIf { it in 'A'..'Z' }?.toString() ?: "#"
val HOME_SORTS = listOf("A–Z", "Released", "Played")

/**
 * The library, as one feed: a line of what's waiting, the playlists in a sideways row (tap
 * PLAYLISTS to fold it), then the albums: by artist (A–Z, or the last heard first) or by release year. Complete albums are
 * squares that open in place to show their tracks; everything else follows as tracks, so every
 * file appears. ★ narrows it to starred playlists, then the starred albums and starred tracks,
 * without artist or year headings.
 */
@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(ui: PlayerUi) {
    val a = LocalActions.current
    val s = a.app.settings
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val starredOnly by s.starredOnly.collectAsStateWithLifecycle()
    val playlistSort by s.playlistSort.collectAsStateWithLifecycle()
    val homeSort by s.homeSort.collectAsStateWithLifecycle()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val addFolder = rememberAddFolder()
    fun tick() = haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)

    Column(Modifier.fillMaxSize()) {
        lib.scanning?.let { (d, n) ->
            Loading("Reading $d of $n new files", Modifier.padding(horizontal = 18.dp))
        }
        // PLAYLISTS and SYNC: tabs above the feed, so they stay while it scrolls. The open one's
        // row folds away as the feed is scrolled down; pulling down at the top of the feed (or a
        // tap on a tab) brings the last one back. SYNC isn't offered offline.
        val homeTab by s.homeTab.collectAsStateWithLifecycle()
        val tabsBottom = s.homeTabsAt.collectAsStateWithLifecycle().value == "Bottom"
        val offline by s.offlineOnly.collectAsStateWithLifecycle()
        val syncShown = !offline
        val tab = if (homeTab == "Shared" && syncShown) "Shared" else "Playlists"
        var expanded by rememberSaveable { mutableStateOf(s.playlistsOpen.value) }
        val feedState = androidx.compose.foundation.lazy.rememberLazyListState()
        val pullPx = with(androidx.compose.ui.platform.LocalDensity.current) { 56.dp.toPx() }
        val pull = remember(feedState) {
            object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
                var pulled = 0f
                override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset,
                                          source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
                    if (source != androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput) return androidx.compose.ui.geometry.Offset.Zero
                    if (consumed.y < 0f) { pulled = 0f; if (expanded) expanded = false }
                    else if (available.y > 0f && !feedState.canScrollBackward) {
                        pulled += available.y
                        if (pulled > pullPx && !expanded) { pulled = 0f; expanded = true; tick() }
                    }
                    return androidx.compose.ui.geometry.Offset.Zero
                }
                override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity { pulled = 0f; return androidx.compose.ui.unit.Velocity.Zero }
            }
        }
        val shelf: @Composable () -> Unit = {
            if (!a.selectingMany || a.addToPlaylist != null) HomeShelf(playlistSort, homeSort, starredOnly, tab, expanded, syncShown, tabsBottom, picking = a.addToPlaylist) { t ->
                tick()
                val open = !(t == tab && expanded)
                expanded = open
                s.setHomeTab(t); s.setPlaylistsOpen(open)
            }
        }
        if (lib.noFolders) {
            shelf()
            Empty("Playa plays the folders you choose. Pick the one with your music in it.", "Choose") { addFolder() }
            return@Column
        }
        val songs by a.app.songs.collectAsStateWithLifecycle()
        if (!tabsBottom) shelf()
        Box(Modifier.weight(1f).nestedScroll(pull)) {
            // Files and saved streams arrive a moment apart at launch; the feed waits for both, so it doesn't jump.
            val starred by a.app.starred.collectAsStateWithLifecycle()
            val order = if (homeSort in HOME_SORTS) homeSort else "A–Z"
            // Last heard: read before the feed is first drawn in that order, so it doesn't reshuffle in front of you.
            val heard = if (order == "Played") a.app.lastHeard.collectAsStateWithLifecycle().value else NOT_HEARD
            if (lib.loaded && lib.scanning == null && songs.isEmpty() && lib.songs.isEmpty() && !starredOnly)
                Column {
                    Empty("There's no music in your folders yet. Search finds songs to stream or download, or pick another folder.", "Search") { a.search() }
                    LinkText("Folder", Modifier.padding(horizontal = EDGE), color = P.graphite) { addFolder() }
                }
            else if ((songs.isNotEmpty() || lib.songs.isEmpty()) && heard != null) LibraryFeed(lib.albums, if (starredOnly) starred else songs, starredOnly, order, heard, ui, feedState)
        }
        if (tabsBottom) shelf()
    }
}

/** YouTube's automatic channels are "Name - Topic": grouped under the name. */
private val TOPIC = Regex("(?i)\\s*-\\s*topic$")

private val NOT_HEARD = emptyList<Heard>()
private const val DAY = 24 * 3600_000L

/**
 * When an artist was last heard: the latest listen to any of the tracks filed under them, or to
 * anything by the same name that isn't in the library (0 = never).
 */
internal class LastHeard(heard: List<Heard>) {
    private val byKey = heard.associate { it.key to it.at }
    private val byArtist = HashMap<String, Long>().apply { heard.forEach { merge(id(it.artist), it.at) { a, b -> maxOf(a, b) } } }
    private fun id(name: String) = name.replace(TOPIC, "").trim().lowercase()
    fun at(artist: String, tracks: Sequence<Track>): Long = maxOf(byArtist[id(artist)] ?: 0L, tracks.maxOfOrNull { byKey[it.key] ?: 0L } ?: 0L)
}

/** The rail beside the "Played" order: how long ago, in steps. */
internal fun agoLabel(at: Long, now: Long): String = when {
    at <= 0 -> "–"
    now - at < DAY -> "24h"
    now - at < 7 * DAY -> "7d"
    now - at < 30 * DAY -> "30d"
    now - at < 90 * DAY -> "3m"
    now - at < 365 * DAY -> "1y"
    else -> "1y+"
}

private val PLAYLIST_SORTS = listOf("Played", "Modified", "A–Z")
val SHARED_SORTS = listOf("Played", "Added", "A–Z")

/** What a group of the feed holds before any album is opened. */
internal class FeedGroup(val albums: List<Album>, val loose: List<Track>, /** When its artist was last heard ("Played" order). */ val at: Long = 0)

/** The ★ feed's headings: the starred albums one after another, then the starred tracks and streams. */
private const val STARRED_TRACKS = "Starred tracks"
private const val STARRED_ALBUMS = "Starred albums"
private const val STARRED_ARTISTS = "Starred artists"
private const val STARRED_LISTS = "Starred playlists"

internal fun feedGroups(all: List<Album>, songs: List<Track>, starredOnly: Boolean, stars: Set<String>, sort: String, heard: List<Heard> = emptyList()): List<Pair<String, FeedGroup>> {
    val albumArtist = all.associate { it.id to it.artist }
    fun artistOf(t: Track) = if (t.isOnline) t.artist.replace(TOPIC, "").trim() else if (t.album != null) albumArtist[t.albumId] ?: t.artist else t.artist
    val looseOrder = compareBy<Track> { it.album == null }.thenBy { if (it.year > 0) it.year else 9999 }
        .thenBy { it.album?.lowercase() ?: "" }.thenBy { it.discNo }.thenBy { it.trackNo }.thenBy { it.title.lowercase() }
    val year = { y: Int -> if (y > 0) y else 9999 }
    // Starred: no artist or year headings. The starred albums first, in the chosen order (by
    // artist, or by release) one straight after another, then the starred tracks and streams.
    if (starredOnly) {
        val tracks = songs.filter { "t:${it.key}" in stars }
        val albums = all.filter { "al:${it.id}" in stars }
        val (t, al) = if (sort == "Played") {
            val last = LastHeard(heard)
            val theirs = HashMap<String, MutableList<Track>>()
            tracks.forEach { theirs.getOrPut(artistOf(it)) { mutableListOf() } += it }
            albums.forEach { theirs.getOrPut(it.artist) { mutableListOf() } += it.tracks }
            val whens = theirs.mapValues { (n, l) -> last.at(n, l.asSequence()) }
            tracks.sortedWith(compareByDescending<Track> { whens[artistOf(it)] ?: 0L }.thenBy { sortName(artistOf(it)) }.then(looseOrder)) to
                albums.sortedWith(compareByDescending<Album> { whens[it.artist] ?: 0L }.thenBy { sortName(it.artist) }.thenBy { year(it.year) }.thenBy { it.name.lowercase() })
        } else if (sort == "Released")
            tracks.sortedWith(compareBy<Track> { year(it.year) }.thenBy { sortName(artistOf(it)) }.then(looseOrder)) to
                albums.sortedWith(compareBy({ year(it.year) }, { sortName(it.artist) }, { it.name.lowercase() }))
        else tracks.sortedWith(compareBy<Track> { sortName(artistOf(it)) }.then(looseOrder)) to
                albums.sortedWith(compareBy({ sortName(it.artist) }, { year(it.year) }, { it.name.lowercase() }))
        return listOfNotNull(
            (STARRED_ALBUMS to FeedGroup(al, emptyList())).takeIf { al.isNotEmpty() },
            (STARRED_TRACKS to FeedGroup(emptyList(), t)).takeIf { t.isNotEmpty() },
        )
    }
    val albums = all.filter { !it.partial }
    val inSquares = HashSet<String>().apply { albums.forEach { al -> al.tracks.forEach { add(it.key) } } }
    val rest = songs.filter { it.key !in inSquares }
    return if (sort == "Released") {
        val years = (albums.map { it.year } + rest.map { it.year }).distinct().sortedBy { if (it > 0) it else 99999 }
        val byYearA = albums.groupBy { it.year }; val byYearT = rest.groupBy { it.year }
        years.map { y ->
            (if (y > 0) y.toString() else "Year unknown") to FeedGroup(
                byYearA[y].orEmpty().sortedWith(compareBy({ sortName(it.artist) }, { it.name.lowercase() })),
                byYearT[y].orEmpty().sortedWith(compareBy<Track> { sortName(artistOf(it)) }.then(looseOrder)))
        }
    } else {
        val byArtist = LinkedHashMap<String, Pair<MutableList<Album>, MutableList<Track>>>()
        fun slot(n: String) = byArtist.getOrPut(n) { mutableListOf<Album>() to mutableListOf() }
        albums.forEach { slot(it.artist).first += it }
        rest.forEach { slot(artistOf(it)).second += it }
        val last = if (sort == "Played") LastHeard(heard) else null
        val whens = if (last == null) emptyMap() else byArtist.mapValues { (n, p) -> last.at(n, p.first.asSequence().flatMap { it.tracks } + p.second) }
        // Artists never heard follow the heard ones, A–Z.
        byArtist.toList().sortedWith(compareByDescending<Pair<String, *>> { whens[it.first] ?: 0L }.thenBy { sortName(it.first) }).map { (artist, p) ->
            artist to FeedGroup(at = whens[artist] ?: 0L, albums = p.first.sortedWith(compareBy({ if (it.year > 0) it.year else 9999 }, { it.name.lowercase() })), loose = p.second.sortedWith(looseOrder))
        }
    }
}

@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryFeed(all: List<Album>, songs: List<Track>, starredOnly: Boolean, sort: String, heard: List<Heard>, ui: PlayerUi, state: androidx.compose.foundation.lazy.LazyListState) {
    val a = LocalActions.current
    val stars = a.stars
    var open by rememberSaveable { mutableStateOf<Long?>(null) }
    // Grouping the whole library takes a while, so it's done off the main thread: a new sort or
    // star filter keeps the feed as it is until the new one is ready, instead of stalling taps and
    // scrolling. The first time it's done at once, so the feed shows as soon as Home does.
    val inputs = arrayOf<Any>(all, songs, starredOnly, stars, sort, heard)
    var made by remember { mutableStateOf(inputs) }
    var base by remember { mutableStateOf(feedGroups(all, songs, starredOnly, stars, sort, heard)) }
    LaunchedEffect(all, songs, starredOnly, stars, sort, heard) {
        // Already grouped from these (the first time): lists by identity, which is cheap.
        val same = made.indices.all { i -> made[i] === inputs[i] || (inputs[i] is String || inputs[i] is Boolean) && made[i] == inputs[i] }
        if (same) return@LaunchedEffect
        val next = withContext(Dispatchers.Default) { feedGroups(all, songs, starredOnly, stars, sort, heard) }
        // The list holds on to the row at its top, wherever that row goes. In a new order, or when an
        // artist just played moves up while the top is showing, it stays at the top instead.
        val top = made[4] != sort || (sort == "Played" && state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0)
        base = next
        if (top) state.requestScrollToItem(0)
        made = inputs
    }
    // Starred playlists, synced ones too, have their place in the ★ feed.
    val mine by remember { a.dao.playlists() }.collectAsStateWithLifecycle(emptyList())
    val synced by remember { a.dao.sharedLists() }.collectAsStateWithLifecycle(emptyList())
    val lists = remember(mine, synced, stars, starredOnly) {
        if (!starredOnly) emptyList() else mine.filter { "pl:${it.id}" in stars }.map { p -> ListTile("pl:${p.id}", p.name, songs(p.count), if (p.online) "online" else "library", !p.online,
            Pick("pl:${p.id}", p.name, { a.dao.playlistTracksOnce(p.id) }, playlistId = p.id, starKey = "pl:${p.id}", listKey = "pl:${p.id}"), Route.PlaylistPage(p.id)) }
    }
    val syncedLists = remember(synced, stars, starredOnly) { if (starredOnly) synced.filter { "sh:${it.id}" in stars } else emptyList() }
    val kind = StarFilter.kind
    val groups = remember(base, open, starredOnly, lists, syncedLists, kind) {
        base.map { (head, g) ->
            val cells = mutableListOf<Cell>()
            // An open album takes its own line (cover and details), its tracks follow, then the rest of its row.
            g.albums.chunked(2).forEach { row ->
                val o = row.firstOrNull { it.id == open }
                if (o == null) cells += Cell.Squares(row)
                else {
                    val once = oneOfEach(o.tracks, stars)
                    cells += Cell.Open(o, once)
                    once.forEachIndexed { i, t -> cells += Cell.AlbumTrack(t, o, i, once) }
                    row.filter { it.id != o.id }.takeIf { it.isNotEmpty() }?.let { cells += Cell.Squares(it) }
                }
            }
            g.loose.forEachIndexed { i, t -> cells += Cell.Loose(t, g.loose, i, if (sort == "Released" || starredOnly) null else head) }
            head to cells.toList()
        }.let { gs ->
            // The ★ feed opens with the starred artists.
            val artists = stars.filter { it.startsWith("ar:") }.map { it.removePrefix("ar:") }.sortedBy { sortName(it) }
            if (!starredOnly) gs else {
                val all = buildList {
                    if (artists.isNotEmpty()) add("Artists" to (STARRED_ARTISTS to listOf<Cell>(Cell.Artists(artists))))
                    gs.filter { it.first == STARRED_ALBUMS }.forEach { add("Albums" to it) }
                    if (lists.isNotEmpty() || syncedLists.isNotEmpty()) add("Playlists" to (STARRED_LISTS to listOf<Cell>(Cell.Lists(lists, syncedLists))))
                    gs.filter { it.first == STARRED_TRACKS }.forEach { add("Songs" to it) }
                }
                all.filter { kind == StarFilter.ALL || it.first == kind }.map { it.second }
            }
        }
    }
    if (starredOnly && groups.isEmpty()) {
        if (kind != StarFilter.ALL) { Empty("No starred ${kind.lowercase()} yet.", "All") { StarFilter.kind = StarFilter.ALL }; return }
        Empty("Nothing starred yet. Tap ◆ or ◇ beside a song or album, or ☆ on an artist's page.", "Everything") { a.app.settings.setStarredOnly(false) }
        return
    }
    val toggle: (Album) -> Unit = { al -> open = if (open == al.id) null else al.id }
    IndexedList(groups, key = { i, c ->
        when (c) {
            is Cell.Squares -> "s:" + c.albums.joinToString { it.id.toString() }
            is Cell.Open -> "o:${c.album.id}"
            is Cell.AlbumTrack -> "at:${c.album.id}:${c.index}"
            is Cell.Loose -> "l:$i:${c.track.key}"
            is Cell.Artists -> "artists"
            is Cell.Lists -> "lists"
        }
    }, state = state, alwaysHeadings = true,
        onHeading = when {
            starredOnly -> ({ h -> if (h == STARRED_TRACKS) a.nav.push(Route.AutoPlaylist("starred")) })
            sort == "Released" -> null
            else -> ({ h -> a.nav.push(Route.ArtistPage(h)) })
        },
        railKey = when {
            sort == "Released" || starredOnly -> ::railLabel
            sort == "Played" -> { val at = base.associate { it.first to it.second.at }; val now = System.currentTimeMillis(); { h -> agoLabel(at[h] ?: 0L, now) } }
            else -> ::artistLetter
        }, minStops = if (sort == "Played" && !starredOnly) 3 else 5) { _, c ->
        when (c) {
            is Cell.Squares -> Row(Modifier.fillMaxWidth().padding(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                c.albums.forEach { al -> AlbumSquare(al, Modifier.weight(1f)) { toggle(al) } }
                if (c.albums.size == 1) Spacer(Modifier.weight(1f))
            }
            is Cell.Open -> OpenAlbum(c.album, c.tracks) { toggle(c.album) }
            is Cell.Artists -> NameRow(c.names.map { it to null })
            is Cell.Lists -> LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(c.mine, key = { it.key }) { t -> PlaylistSquare(t, false, Modifier.width(112.dp)) }
                items(c.synced, key = { "sh:${it.id}" }) { l -> SharedSquare(l, false, Modifier.width(112.dp)) }
            }
            is Cell.AlbumTrack -> Box {
                val t = c.track
                TrackRow(t, c.tracks, c.index, ui.track?.key == t.key, number = if (t.trackNo > 0) "%02d".format(t.trackNo) else "–", sub = featuring(t.artist, c.album.artist))
            }
            is Cell.Loose -> TrackRow(c.track, c.list, c.index, ui.track?.key == c.track.key, sub = if (c.head != null) featuring(c.track.artist, c.head) else c.track.artist)
        }
    }
}

/** An album as a square of art with "Name (year)" under it. Tap opens it in place, hold selects. */
@Composable
internal fun AlbumSquare(al: Album, modifier: Modifier, lines: Int = 1, onOpen: () -> Unit) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val pick = Pick("al:${al.id}", al.name, { al.tracks }, starKey = "al:${al.id}")
    val selected = a.selection.has(pick.id)
    Column(modifier.tapOrHold(onTap = { if (a.selection.active) a.selection.toggle(pick) else onOpen() },
        onHold = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); a.selection.toggle(pick) })) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Artwork(al.artUri, null, Modifier.fillMaxSize())
            if ("al:${al.id}" in a.stars) Text("★", style = Type.body.copy(color = P.accent), modifier = Modifier.align(Alignment.TopEnd).background(P.badge).padding(horizontal = 5.dp))
            if (selected) Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x99000000)), contentAlignment = Alignment.Center) { Tick(true) }
        }
        Text(al.name + if (al.year > 0) " (${al.year})" else "", style = Type.name, maxLines = lines, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
    }
}

/** An open album: the cover (tap to close) with its details beside it. */
@UnstableApi
@Composable
private fun OpenAlbum(al: Album, tracks: List<Track>, onClose: () -> Unit) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val pick = Pick("al:${al.id}", al.name, { al.tracks }, starKey = "al:${al.id}")
    Row(Modifier.fillMaxWidth().padding(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f).aspectRatio(1f).tapOrHold(onTap = { if (a.selection.active) a.selection.toggle(pick) else onClose() },
            onHold = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); a.selection.toggle(pick) })) {
            Artwork(al.artUri, null, Modifier.fillMaxSize())
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(al.name, style = Type.name, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Mark(true, "al:${al.id}")
            }
            Text(al.artist, style = Type.nameSmall.copy(color = P.accent), maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.tap { a.nav.push(Route.ArtistPage(al.artist)) }.padding(bottom = 6.dp))
            Text(albumLine(al, tracks), style = Type.meta)
            val extra = al.tracks.size - tracks.size
            if (extra > 0) Text(extraCopies(extra), style = Type.meta.copy(color = P.accent), modifier = Modifier.tap { selectCopies(a, al, tracks) }.padding(vertical = 5.dp))
            Row(Modifier.offset(x = (-10).dp)) {
                ShuffleButton(tracks)
                ContextDots({ albumMenu(a, al, tracks, AlbumGaps.known(al)) })
            }
        }
    }
}

/** Tracks under sticky sub-headings. Tapping one plays the whole list from there. */
@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SectionedTracks(groups: List<Pair<String, List<Track>>>, flat: List<Track>, ui: PlayerUi, place: RowPlace = RowPlace.Library) {
    IndexedList(groups, key = { i, t -> "$i:${t.key}" }) { i, t ->
        TrackRow(t, flat, i, ui.track?.key == t.key, place)
    }
}


/** One square in the playlists row. [key] ("pl:12", "auto:most", "auto:folder:…") seeds its art and pins it. */
private data class ListTile(val key: String, val name: String, val sub: String, val kind: String, val local: Boolean, val pick: Pick?, val open: Route,
    /** Tapping does this instead of opening a page (Discover starts a mix). */
    val run: (() -> Unit)? = null, val dot: Boolean = false)

/** Import progress and its result, kept outside the feed so scrolling the row away doesn't stop an import. */
internal object ImportState {
    var progress by mutableStateOf<String?>(null)
    var result by mutableStateOf<ImportResult?>(null)
    /** The import pop-up is open (from Quick settings, or trying again after a failure). */
    var asking by mutableStateOf(false)
}

/**
 * Two tabs over the library: PLAYLISTS (every playlist, then the automatic ones, in a sideways
 * row; the order cycles on tap; with ★ on, Starred tracks and the starred playlists) and SYNC
 * (playlists mirrored from Spotify, Apple Music or YouTube; not shown offline or with ★ on).
 * One row shows at a time; tapping the open tab folds it, and then neither tab looks chosen.
 *
 * Adding to playlists ([picking], from a swipe or "Add to playlist") opens the PLAYLISTS row in
 * its place: ✓ on the playlists that already hold it, tap to add, tap a ✓ to take it out. Sort and
 * New work as usual; Sync, ★ and the automatic lists wait until Done. Streams you don't own can
 * go only into online playlists (library ones are dimmed), and can be downloaded from here.
 */
@UnstableApi
@Composable
private fun HomeShelf(sort: String, homeSort: String, starredOnly: Boolean, tab: String, expanded: Boolean, syncShown: Boolean, bottom: Boolean = false,
                      picking: List<Track>? = null, /** Only the row, under a line saying what goes in it (songs selected). */ slim: Boolean = false, onTab: (String) -> Unit) {
    val a = LocalActions.current
    val app = a.app
    // Null until the database answers, so the row isn't drawn with only the automatic lists and
    // then left scrolled sideways when the playlists arrive in front of them.
    val loaded by remember { a.dao.playlists() }.collectAsStateWithLifecycle(null)
    val all = loaded ?: emptyList()
    val pickTracks = remember(picking) { picking?.map(a::localOf)?.distinctBy { it.key } }
    val pickKeys = remember(pickTracks) { pickTracks?.map { it.key } }
    val needsOnline = pickTracks?.any { it.isOnline } == true
    val holding by remember(pickKeys) { if (pickKeys != null) a.dao.holding(pickKeys) else kotlinx.coroutines.flow.flowOf(emptyList()) }.collectAsStateWithLifecycle(emptyList())
    val held = remember(holding) { holding.associate { it.playlistId to it.n } }
    val lists = all
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var creating by remember { mutableStateOf<Boolean?>(null) }   // online or not
    val im = ImportState
    val shelfOpen = pickTracks != null || expanded && tab == "Playlists"
    val sharedOpen = pickTracks == null && expanded && tab == "Shared"
    var importing by remember { mutableStateOf(false) }
    val sharedLists by remember { a.dao.sharedLists() }.collectAsStateWithLifecycle(emptyList())
    val sharedNew = sharedLists.any { it.fresh > 0 }
    val pinned by app.settings.pinned.collectAsStateWithLifecycle()
    val folders by app.settings.folderPlaylists.collectAsStateWithLifecycle()
    val lib by app.library.library.collectAsStateWithLifecycle()
    val most by remember { a.dao.mostPlayed(50) }.collectAsStateWithLifecycle(emptyList())
    // The tabs sit above the feed, or (Settings) at the bottom above the player.
    val header: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(horizontal = EDGE).padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            HomeTab("PLAYLISTS", shelfOpen) { if (pickTracks == null) onTab("Playlists") }
            if (syncShown) HomeTab("SYNC", sharedOpen, dot = sharedNew, dim = pickTracks != null) {
                if (pickTracks != null) a.offer("You're adding songs to playlists.", "Finish") { a.addToPlaylist = null; onTab("Shared") } else onTab("Shared")
            }
            Spacer(Modifier.weight(1f))
            // One button for the order of what's showing (the open tab's lists, or the library when both
            // are folded) and for starred only.
            val sharedSort by app.settings.sharedSort.collectAsStateWithLifecycle()
            val (sorts, current, setSort) = when {
                shelfOpen -> Triple(PLAYLIST_SORTS, sort, app.settings::setPlaylistSort)
                sharedOpen -> Triple(SHARED_SORTS, sharedSort, app.settings::setSharedSort)
                else -> Triple(HOME_SORTS, homeSort, app.settings::setHomeSort)
            }
            val now = if (current in sorts) current else sorts[0]
            HoldMenu(sorts.map { o -> o to { setSort(o) } } +
                emptyList(), active = now) { open ->
                Text("↕ $now", style = Type.action.copy(color = if (open) P.accent else P.ink), maxLines = 1,
                    modifier = Modifier.padding(start = 12.dp, top = 11.dp, bottom = 11.dp))
            }
            // Only what's starred, beside the order. Its points reach the page's margin.
            if (pickTracks == null) IconBtn(if (starredOnly) Glyph.StarOn else Glyph.Star, if (starredOnly) "Show everything" else "Show only starred", Modifier.offset(x = 11.dp), tint = if (starredOnly) P.accent else P.ink, size = 40.dp, iconSize = 19.dp) {
                StarFilter.kind = StarFilter.ALL; app.settings.setStarredOnly(!starredOnly)
            }
        }
    }
    // At the bottom the tabs (with sort and ★) stay on the bottom edge, and the row they open
    // unfolds above them, so they don't move when a tab opens or closes.
    val body: @Composable () -> Unit = {
        im.progress?.let { Loading(it, Modifier.padding(horizontal = 18.dp)) }
        if (shelfOpen) {
            val sorted = remember(lists, sort) {
                when (sort) {
                    "Modified" -> lists.sortedByDescending { maxOf(it.modifiedAt, it.createdAt) }
                    "A–Z" -> lists.sortedBy { it.name.lowercase() }
                    else -> lists.sortedWith(compareByDescending<PlaylistSummary> { it.playedAt }.thenByDescending { it.modifiedAt })
                }
            }
            fun count(n: Int) = songs(n)
            val starredCount = app.starred.collectAsStateWithLifecycle().value.size
            val autos = buildList {
                add(Triple("most", "Most played", most.size))
                add(Triple("starred", "Starred tracks", starredCount))
                folders.sorted().forEach { f -> add(Triple("folder:$f", f.substringAfterLast('/'), inFolder(lib.songs, f).size)) }
            }
            val offline by app.settings.offlineOnly.collectAsStateWithLifecycle()
            val tiles = sorted.map { p ->
                ListTile("pl:${p.id}", p.name, if (offline) count(p.count - p.streams) else count(p.count), if (p.online) "online" else "library", !p.online,
                    Pick("pl:${p.id}", p.name, { a.dao.playlistTracksOnce(p.id) }, playlistId = p.id, starKey = "pl:${p.id}", listKey = "pl:${p.id}"), Route.PlaylistPage(p.id))
            } + autos.map { (k, n, c) ->
                ListTile("auto:$k", n, count(c), "auto", true, Pick("auto:$k", n, {
                    when {
                        k == "most" -> a.dao.mostPlayedOnce(50).map(a::localOf)
                        k.startsWith("folder:") -> inFolder(app.library.library.value.songs, k.removePrefix("folder:"))
                        else -> app.starred.value
                    }
                }, starKey = "auto:$k", listKey = "auto:$k"), Route.AutoPlaylist(k))
            }
            // New releases and the discovery mix (online things: hidden offline and with ★ on).
            val releases by app.releases.list.collectAsStateWithLifecycle()
            val weeks by app.settings.releaseWeeks.collectAsStateWithLifecycle()
            val seen by app.settings.releaseSeen.collectAsStateWithLifecycle()
            val extra = if (offline) emptyList() else {
                val recent = remember(releases, weeks) { app.releases.recent(weeks) }
                val unseen = recent.count { it.id !in seen.split(',') }
                listOf(
                    ListTile("auto:releases", "New from your artists", when { unseen > 0 -> "$unseen new"; recent.size == 1 -> "1 release"; else -> "${recent.size} releases" }, "auto", true,
                        Pick("auto:releases", "New from your artists", { emptyList() }, listKey = "auto:releases"), Route.Releases, dot = unseen > 0),
                    ListTile("auto:discover", "Discover", "a mix of new artists", "auto", true,
                        Pick("auto:discover", "Discover", { emptyList() }, listKey = "auto:discover"), Route.Releases, run = { a.discoverMix() }),
                )
            }
            // While adding, only your own playlists (the automatic ones fill themselves).
            val withExtra = if (pickTracks != null) tiles else tiles + extra
            // Pinned ones first, in the order they were pinned (the newest last), whatever the sort or filter.
            val byKey = withExtra.associateBy { it.key }
            val ordered = pinned.mapNotNull { byKey[it] } + withExtra.filterNot { it.key in pinned }
            if (loaded != null) LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // Another one: at the end, but first while adding, when a new playlist is often what's wanted.
                val more: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
                    item(key = "+") {
                        AddTile("New playlist", if (needsOnline) null else listOf("◆ Library" to { creating = false }, "◇ Online" to { creating = true })) { creating = true }
                    }
                }
                if (pickTracks != null) more()
                items(ordered, key = { it.key }) { t ->
                    if (pickTracks == null || pickKeys == null) PlaylistSquare(t, t.key in pinned, Modifier.width(112.dp))
                    else {
                        val id = t.pick?.playlistId ?: 0L
                        val n = held[id] ?: 0
                        val full = n >= pickKeys.size
                        val allowed = !needsOnline || t.kind == "online"
                        PlaylistSquare(t, t.key in pinned, Modifier.width(112.dp), picked = n to pickKeys.size, enabled = allowed) {
                            if (!allowed) return@PlaylistSquare a.offer("${t.name} is a library playlist: it holds only songs on the phone.", "New") { creating = true }
                            haptic.performHapticFeedback(if (full) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
                            app.scope.launch {
                                if (full) { a.dao.removeKeys(id, pickKeys); a.snack("Removed from ${t.name}") }
                                else a.snack(addedMessage(pickTracks.size, a.dao.append(id, pickTracks), t.name))
                            }
                        }
                    }
                }
            }
            if (pickTracks != null && !slim) PickingBar(pickTracks) { a.addToPlaylist = null }
        }
        if (sharedOpen) SharedRow { importing = true }
    }
    Column(Modifier.fillMaxWidth()) {
        if (slim) { Rule(); Text("ADD ${pickTracks?.size ?: 0} SONGS TO", style = Type.kicker.copy(color = P.accent), modifier = Modifier.padding(horizontal = EDGE).padding(top = 10.dp, bottom = 2.dp)); body() }
        else if (bottom) { Rule(); body(); if (starredOnly && pickTracks == null) StarKinds(); header() }
        else { header(); if (starredOnly && pickTracks == null) StarKinds(); body(); Rule() }
    }
    if (importing) SharedImportPopup { importing = false }
    creating?.let { online ->
        NamePopup(if (online) "NEW ONLINE PLAYLIST" else "NEW LIBRARY PLAYLIST", app.settings.playlistPrefix.value) { n -> creating = null
            if (n != null) app.scope.launch {
                val name = app.settings.prefixed(n)
                val id = a.dao.createWith(name, pickTracks ?: emptyList(), online = online)
                if (pickTracks != null) a.offer("Added to $name", "Open") { a.addToPlaylist = null; a.selection.clear(); a.nav.push(Route.PlaylistPage(id)) }
            }
        }
    }
}

/** What the ★ feed shows: all of it, or one kind. */
internal object StarFilter {
    const val ALL = "All"
    val KINDS = listOf(ALL, "Artists", "Albums", "Playlists", "Songs")
    var kind by mutableStateOf(ALL)
}

/** The kinds of starred things, on one line; only there while the star filter is on. */
@Composable
private fun StarKinds() {
    Row(Modifier.fillMaxWidth().padding(horizontal = EDGE), horizontalArrangement = Arrangement.SpaceBetween) {
        StarFilter.KINDS.forEach { k ->
            Text(k, style = Type.action.copy(color = if (k == StarFilter.kind) P.accent else P.graphite), maxLines = 1, modifier = Modifier.tap { StarFilter.kind = k }.padding(vertical = 10.dp))
        }
    }
}

/** Under the row while adding: what's being added, downloading streams, and Done. */
@UnstableApi
@Composable
private fun PickingBar(tracks: List<Track>, done: () -> Unit) {
    val a = LocalActions.current
    val streams = tracks.filter { it.isOnline }
    Row(Modifier.fillMaxWidth().padding(horizontal = EDGE).padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (tracks.none(a::inLibrary)) "TO LIBRARY" else "ADDING", style = Type.kicker.copy(color = P.accent, fontSize = 11.sp), maxLines = 1)
            Text(if (tracks.size == 1) tracks[0].title else "${tracks.size} tracks", style = Type.nameSmall.copy(color = P.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (streams.isNotEmpty()) IconBtn(Glyph.Download, "Download") { done(); a.download(streams) }
        IconBtn(Glyph.Check, "Done", Modifier.offset(x = 10.dp), tint = P.accent) { done() }
    }
}

/**
 * Adding to playlists from anywhere but Home: the PLAYLISTS row opens docked above the player,
 * the same row as on Home.
 */
@UnstableApi
@Composable
fun PickShelf() {
    val a = LocalActions.current
    val s = a.app.settings
    val picking = a.addToPlaylist ?: return
    Column(Modifier.fillMaxWidth().background(P.paper)) {
        HomeShelf(s.playlistSort.collectAsStateWithLifecycle().value, s.homeSort.collectAsStateWithLifecycle().value, false, "Playlists", true,
            syncShown = !s.offlineOnly.collectAsStateWithLifecycle().value, bottom = true, picking = picking) { }
    }
}

/** With several songs selected, on any page: the playlists, in the player's place. Tap one to put the songs in, again to take them out. */
@UnstableApi
@Composable
fun SelectionShelf(tracks: List<Track>) {
    val s = LocalActions.current.app.settings
    Column(Modifier.fillMaxWidth().background(P.paper)) {
        HomeShelf(s.playlistSort.collectAsStateWithLifecycle().value, "", false, "Playlists", true, syncShown = false, bottom = true, picking = tracks, slim = true) { }
    }
}

/** The last square of a row: makes another. With [choices] it asks which kind. */
@Composable
internal fun AddTile(label: String, choices: List<Pair<String, () -> Unit>>? = null, onAdd: () -> Unit) {
    val square: @Composable () -> Unit = {
        Box(Modifier.size(112.dp).border(1.dp, P.hairline), contentAlignment = Alignment.Center) { Icon(Glyph.Plus, label, Modifier.size(34.dp), tint = P.accent) }
    }
    if (choices == null) Box(Modifier.tap(onAdd)) { square() } else HoldMenu(choices) { square() }
}

/** One of the home tabs: ink, underlined and ▾ while its row is open; grey when folded. */
@Composable
private fun HomeTab(label: String, open: Boolean, dot: Boolean = false, dim: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.tap(onClick).padding(end = 18.dp, top = 12.dp, bottom = 10.dp)) {
        Text(label + (if (open) " ▾" else "") + (if (dot) " ●" else ""),
            style = Type.kicker.copy(color = when { dim -> P.hairline; open -> P.ink; else -> P.graphite }))
        Box(Modifier.padding(top = 4.dp).height(2.dp).width(if (open) 24.dp else 0.dp).background(P.accent))
    }
}

/**
 * Importing playlists (Apple Music link, links, NewPipe backup). Lives in Settings, Playlists,
 * after [leading] on the same line (the backup links).
 */
@UnstableApi
@Composable
fun ImportLinks(leading: @Composable () -> Unit = {}, inline: Boolean = false) {
    val a = LocalActions.current
    val app = a.app
    val ctx = LocalContext.current
    val im = ImportState
    var pasting by remember { mutableStateOf(false) }

    fun importText(text: String, name: String) = startImport(a, text, name) { im.result = it }
    val zip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        im.progress = "Importing"
        app.scope.launch {
            try { im.result = withContext(Dispatchers.IO) { app.newPipeImport.import(uri, includeBookmarked = true) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { a.offer(e.message ?: "That file couldn't be read as a NewPipe backup.", "Import") { im.asking = true } }
            finally { im.progress = null }
        }
    }
    val txt = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        app.scope.launch {
        val name = withContext(Dispatchers.IO) { runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() }?.substringBeforeLast('.') ?: "Imported"
        val text = withContext(Dispatchers.IO) { runCatching { (ctx.contentResolver.openInputStream(uri) ?: error("no answer")).use { Limits.text(it, Limits.TEXT_FILE, "That file") } } }
        text.onSuccess { importText(it, name) }.onFailure { a.offer("That file couldn't be read: ${it.message ?: "it isn't text"}.", "Import") { im.asking = true } }
        }
    }

    Column(Modifier.fillMaxWidth()) {
    val choices = listOf(
        "Links" to { pasting = true },
        "File" to { txt.launch(arrayOf("text/*", "application/octet-stream")) },
        "NewPipe" to { zip.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed")) },
    )
    // In a pop-up (Quick settings) a menu can't open over it: the choices are buttons there.
    if (inline) {
        Text("Links from anywhere, a text file of them, or a NewPipe backup.", style = Type.meta)
        PopupButtons { choices.forEach { (label, run) -> LinkText(label, enabled = im.progress == null) { run() } } }
    }
    else Row(verticalAlignment = Alignment.Top) {
        leading()
        MenuButton("Import", choices, enabled = im.progress == null)
    }
    im.progress?.let { Loading(it) }
    }
    if (pasting) PastePopup { text, name -> pasting = false; if (text != null) importText(text, name) }
    im.result?.let { r ->
        Popup({ im.result = null }) {
            Text(if (r.playlists == 1) "IMPORTED 1 PLAYLIST" else "IMPORTED ${r.playlists} PLAYLISTS", style = Type.kicker)
            Text("${r.tracks} tracks" + (if (r.skipped.isEmpty()) "" else " · ${r.skipped.size} not found") + (r.note?.let { " · $it" } ?: ""), style = Type.body)
            // A song that wasn't found can be looked for by hand.
            if (r.skipped.isNotEmpty()) Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(top = 6.dp)) {
                r.skipped.forEach { s -> Text(s, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().tap { im.result = null; a.search(s.replace(" – ", " ")) }.padding(vertical = 7.dp)) }
            }
        }
    }
}

/**
 * Imports the playlist (or links) in [text] as one of your own playlists, once: Apple Music and
 * Spotify songs are found, links are read. Progress shows on Home; [done] gets the result.
 */
@UnstableApi
fun startImport(a: Actions, text: String, name: String, done: (ImportResult) -> Unit) {
    val app = a.app
    val im = ImportState
    if (im.progress != null) return a.offer("One import at a time: another is still running.", "Show") { a.section("Library") }
    im.progress = "Looking up links"
    app.scope.launch {
        try {
            val apple = AppleMusicImport.linkIn(text)
            val spotify = SharedSync.SPOTIFY.find(text)?.value
            done(if (apple != null) app.appleImport.import(apple, name) { d, n -> im.progress = "Finding songs  $d / $n" }
            else if (spotify != null) app.shared.importPlaylist(spotify, name, app.settings::prefixed) { d, n -> im.progress = "Finding songs  $d / $n" }
            else app.newPipeImport.importLinks(text, name.ifBlank { "Imported" }) { d, n -> im.progress = "Looking up links  $d / $n" })
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { im.progress = null; a.trouble(e) { startImport(a, text, name, done) }
        } finally { im.progress = null }
    }
}

/** The automatic playlists: kept up to date by Playa. */
val AUTO_LISTS = listOf("most" to "Most played", "starred" to "Starred tracks")

@UnstableApi
@Composable
private fun PlaylistSquare(t: ListTile, pinned: Boolean, modifier: Modifier,
                           /** While adding: (how many of what's being added it holds, of how many); tap runs [onPick]. */
                           picked: Pair<Int, Int>? = null, enabled: Boolean = true, onPick: (() -> Unit)? = null) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val selected = t.pick != null && a.selection.has(t.pick.id)
    Column((if (onPick != null) modifier.graphicsLayer { alpha = if (enabled) 1f else 0.35f }.tap(onPick) else modifier.tapOrHold(
        onTap = { if (a.selection.active && t.pick != null) a.selection.toggle(t.pick) else t.run?.invoke() ?: a.nav.push(t.open) },
        onHold = { if (t.pick != null) { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); a.selection.toggle(t.pick) } }))) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            PlaylistArt(t.key, t.name, t.kind, Modifier.fillMaxSize())
            val starred = t.pick?.starKey?.let { it in a.stars } == true
            if (t.kind != "auto" || starred) Text(if (starred) "★" else if (t.local) "◆" else "◇", style = Type.body.copy(color = if (starred) P.accent else P.ink, fontSize = 13.sp),
                modifier = Modifier.align(Alignment.TopEnd).background(P.badge).padding(horizontal = 5.dp))
            if (pinned) Text("▼", style = Type.body.copy(color = P.accent, fontSize = 11.sp),
                modifier = Modifier.align(Alignment.TopStart).background(P.badge).padding(horizontal = 4.dp))
            if (selected) Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x99000000)), contentAlignment = Alignment.Center) { Tick(true) }
            picked?.takeIf { it.first > 0 }?.let { (n, of) ->
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x99000000)), contentAlignment = Alignment.Center) {
                    if (n >= of) Tick(true) else Text("$n/$of", style = Type.headline.copy(color = P.accent))
                }
            }
        }
        Text(t.name, style = Type.nameSmall.copy(color = if ((picked?.first ?: 0) > 0) P.accent else P.ink), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        Text(t.sub + if (t.dot) " ●" else "", style = Type.meta.copy(fontSize = 12.sp, color = if (t.dot) P.accent else P.graphite), maxLines = 1)
    }
}

@Composable
private fun PastePopup(done: (String?, String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    Popup({ done(null, "") }) {
        Text("IMPORT", style = Type.kicker)
        Field(name, { name = it }, "Name (optional)")
        Box(Modifier.heightIn(max = 260.dp)) { Field(text, { text = it }, "Links", multiline = true, plain = true) }
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { done(null, "") }
            LinkText("Import", enabled = text.isNotBlank()) { done(text, name.trim()) }
        }
    }
}

/**
 * The top of a list's page: its picture, name and one line about it, then a slim row of [controls].
 * [title] takes the name's place while it's being edited.
 */
@UnstableApi
@Composable
fun PageHeader(name: String, sub: String, art: Any? = null, mark: (@Composable () -> Unit)? = null, artContent: (@Composable () -> Unit)? = null,
               title: (@Composable () -> Unit)? = null, onSub: (() -> Unit)? = null, note: String? = null, onNote: (() -> Unit)? = null, /** When it came out and what it is, on one line under who it's by. */ info: String? = null, controls: @Composable RowScope.() -> Unit) {
    Column(Modifier.padding(top = 10.dp)) {
        Row(Modifier.padding(horizontal = EDGE), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(110.dp)) { if (artContent != null) artContent() else Artwork(art, 110.dp) }
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                if (title != null) title() else Text(name, style = Type.nameBig, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(sub, style = if (onSub != null) Type.name.copy(color = P.accent) else Type.meta, maxLines = if (onSub != null) 1 else 2, overflow = TextOverflow.Ellipsis,
                    modifier = if (onSub != null) Modifier.tap(onSub) else Modifier)
                if (!info.isNullOrBlank()) Text(info, style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (note != null) Text(note, style = if (onNote != null) Type.meta.copy(color = P.accent) else Type.meta, modifier = if (onNote != null) Modifier.tap(onNote).padding(vertical = 5.dp) else Modifier)
            }
            // Its glyph sits at the page's edge, over the ⋮ below it.
            if (mark != null) Box(Modifier.offset(x = 10.dp)) { mark() }
        }
        // What can be tapped reaches the screen's edge, so the dots of ⋮ sit at the page's.
        Row(Modifier.fillMaxWidth().padding(start = EDGE).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) { controls() }
        Rule(modifier = Modifier.padding(horizontal = EDGE))
    }
}

@UnstableApi
@Composable
fun TrackList(tracks: List<Track>, ui: PlayerUi, place: RowPlace = RowPlace.Library, numbered: Boolean = false, artist: String? = null, header: (LazyListScope.() -> Unit)? = null) {
    val discs = numbered && tracks.map { it.discNo }.distinct().size > 1
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        header?.invoke(this)
        itemsIndexed(tracks, key = { i, t -> "$i:${t.key}" }) { i, t ->
            Box(Modifier) {
                TrackRow(t, tracks, i, ui.track?.key == t.key, place, sub = if (artist == null) t.artist else featuring(t.artist, artist),
                    number = if (!numbered) null else (if (t.trackNo > 0) "%02d".format(t.trackNo) else "–").let { if (discs && t.discNo > 0) "${t.discNo}-$it" else it })
            }
        }
    }
}

/**
 * An album. It opens at the song that's playing, if that's one of its own (streamed or not). Songs
 * it has that aren't on the phone are in their places, pale. What else there is by the artist is at the end.
 */
@UnstableApi
@Composable
fun AlbumPage(id: Long, ui: PlayerUi) {
    val a = LocalActions.current
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val al = lib.albums.firstOrNull { it.id == id }
    if (al == null) {
        // New tags can make it another album: the page is left with nothing, but not with no way on.
        if (lib.loaded) Empty("This album isn't in your library under that name any more.", "Library") { a.section("Library") }
        return
    }
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    val list = remember(al, a.stars) { oneOfEach(al.tracks, a.stars) }
    val gaps by produceState(AlbumGaps.known(al), al, offline) { if (!offline) value = AlbumGaps.find(a.app, al) }
    val absent = gaps.absent
    // Songs and gaps in the album's order.
    // A file without a number of its own has the one the album gives it.
    fun discOf(r: Any) = maxOf(1, if (r is Track) (if (r.trackNo > 0) r.discNo else gaps.place[r.key]?.disc ?: 0) else (r as app.playa.tagger.ReleaseTrack).tags.disc ?: 1)
    fun noOf(r: Any) = if (r is Track) (if (r.trackNo > 0) r.trackNo else gaps.place[r.key]?.track ?: 0) else (r as app.playa.tagger.ReleaseTrack).tags.track ?: 0
    val rows: List<Any> = remember(list, gaps) { if (absent.isEmpty() && gaps.place.isEmpty()) list else (list + absent).sortedWith(compareBy({ discOf(it) }, { noOf(it) })) }
    val playing = remember(list, ui.track?.key) { ui.track?.let { t -> playingIn(list, a.localOf(t)) } ?: -1 }
    val state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (playing - 2).coerceAtLeast(0))
    // The gaps come in a moment later. A list keeps the row at its top where it is, which would leave
    // the first songs out of sight above it.
    remember(rows) { androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { if (state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0) state.requestScrollToItem(0) } }
    val discs = rows.map { discOf(it) }.distinct().size > 1
    fun number(disc: Int, no: Int) = (if (no > 0) "%02d".format(no) else "–").let { if (discs && disc > 0) "$disc-$it" else it }
    // The rest by the same artist: yours, then what's known of the others.
    val more = remember(lib.albums, al) { if (al.artist.equals("Various Artists", true)) emptyList() else lib.albums.filter { it.id != al.id && it.artist.equals(al.artist, true) }.sortedByDescending { it.year } }
    val look by remember(al.artist) { a.app.artists.page(al.artist) }.collectAsStateWithLifecycle()
    LaunchedEffect(al.artist, offline) { if (!al.artist.equals("Various Artists", true)) a.app.artists.open(al.artist) }
    val others by produceState(emptyList<app.playa.discover.Release>(), look.info?.discography, more, offline) {
        value = if (offline) emptyList() else withContext(Dispatchers.Default) { notMine(look.info?.discography.orEmpty().filter { it.type != "Single" }, more + al, emptyList()).take(12) }
    }
    val extra = al.tracks.size - list.size
    // What the artist's releases say this one is, if they're known; the files only know the year.
    val same = remember(look.info?.discography, al, gaps) { look.info?.discography?.firstOrNull { MusicBrainz.similarity(it.title, al.name) >= 0.9 && (al.year == 0 || it.year == 0 || it.year == al.year || gaps.place.isNotEmpty()) } }
    // The header stays put; only the tracks scroll.
    Column(Modifier.fillMaxSize()) {
        AlbumHeader(al.name, al.artist, al.artUri, listOf(releaseLine(same?.type, same?.date ?: gaps.date ?: al.year.takeIf { it > 0 }?.toString().orEmpty()), span(list.sumOf { it.durationMs })),
            corner = { Mark(true, "al:${al.id}") }) {
            // What there's to do about this album, if anything: songs missing, or there twice.
            when {
                absent.isNotEmpty() -> Row(Modifier.weight(1f).tap { a.getMissing(al, gaps) }, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Glyph.Download, "Download them", Modifier.size(20.dp), tint = P.accent)
                    Text("${absent.size} missing", style = Type.action, maxLines = 1, modifier = Modifier.padding(start = 6.dp))
                }
                extra > 0 -> Text(extraCopies(extra), style = Type.meta.copy(color = P.accent), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).tap { selectCopies(a, al, list) }.padding(vertical = 10.dp))
                else -> Spacer(Modifier.weight(1f))
            }
            ShuffleButton(list)
            ContextDots({ albumMenu(a, al, list, gaps) })
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().snakeRail(state), state = state) {
            itemsIndexed(rows, key = { i, r -> if (r is Track) "t:${r.key}" else "g:$i" }) { _, r ->
                if (r is Track) { val i = list.indexOf(r); TrackRow(r, list, i, i == playing, sub = featuring(r.artist, al.artist), number = number(discOf(r), noOf(r))) }
                else (r as app.playa.tagger.ReleaseTrack).let { g ->
                    val by = g.tags.artist.ifBlank { al.artist }
                    PaleSong(g, number(discOf(g), noOf(g)), onDownload = { a.getMissing(al, gaps, listOf(g)) }) { a.getSong(g.tags.title, by, al.name, g.lengthMs, download = false) }
                }
            }
            if (more.isNotEmpty() || others.isNotEmpty()) {
                item { ListHeading("More by ${al.artist}") }
                item(key = "more") {
                    LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(more, key = { "al:${it.id}" }) { x -> AlbumSquare(x, Modifier.width(112.dp), lines = 3) { a.nav.push(Route.AlbumPage(x.id)) } }
                        items(others, key = { "r:${it.id}" }) { r -> ReleaseSquare(r, Modifier.width(112.dp)) }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
/**
 * The top of an album's page, no taller than its cover: the name with the star in the corner, who
 * it's by, one line of facts, and the controls beside the cover's foot.
 */
@UnstableApi
@Composable
fun AlbumHeader(name: String, artist: String, art: Any?, facts: List<String>, corner: (@Composable () -> Unit)? = null, controls: @Composable RowScope.() -> Unit) {
    val a = LocalActions.current
    Column(Modifier.padding(top = 10.dp)) {
        Row(Modifier.padding(start = EDGE).height(IntrinsicSize.Min)) {
            Artwork(art, 116.dp)
            Column(Modifier.weight(1f).padding(start = 14.dp).heightIn(min = 116.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Text(name, style = Type.nameBig, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(end = if (corner == null) EDGE else 0.dp))
                    // The star's own touch area is bigger than it looks: drawn level with the name.
                    if (corner != null) Box(Modifier.padding(end = 8.dp).height(27.dp).wrapContentHeight(unbounded = true)) { corner() }
                }
                Text(artist, style = Type.name.copy(color = P.accent), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.tap { a.nav.push(Route.ArtistPage(artist)) }.padding(end = EDGE))
                Text(facts.filter { it.isNotBlank() }.joinToString(" · "), style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = EDGE))
                Spacer(Modifier.weight(1f))
                Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) { controls() }
            }
        }
        Rule(modifier = Modifier.padding(horizontal = EDGE).padding(top = 8.dp))
    }
}

/** Which of [list] is [playing], itself or another copy of it; -1 if none. */
fun playingIn(list: List<Track>, playing: Track): Int = list.indexOfFirst { it.key == playing.key }.takeIf { it >= 0 }
    ?: list.indexOfFirst { !playing.isOnline && it.albumId == playing.albumId && it.trackNo == playing.trackNo && maxOf(1, it.discNo) == maxOf(1, playing.discNo) && app.playa.data.Owned.norm(it.title) == app.playa.data.Owned.norm(playing.title) }

private fun extraCopies(n: Int) = if (n == 1) "1 extra copy" else "$n extra copies"

/** The extra copies, selected: what happens to them is chosen there, and Delete asks first. */
@UnstableApi
private fun selectCopies(a: Actions, al: Album, kept: List<Track>) {
    val extra = al.tracks.filterNot { t -> kept.any { it.key == t.key } }
    a.selection.clear()
    extra.forEach { t -> a.selection.toggle(Pick("t::dup:${t.key}", t.title, { listOf(t) }, starKey = "t:${t.key}")) }
    a.snack(if (extra.size == 1) "The other copy is selected" else "The other ${extra.size} copies are selected")
}

/**
 * An album's own list against the files that are here. Only looked up (on MusicBrainz) when the files
 * themselves show that some are missing (a gap in their numbers, or fewer than their tags say the
 * album has), or have no numbers at all, as Playa's own downloads didn't before 1.9.6.
 */
@UnstableApi
object AlbumGaps {
    /** [absent]: songs that aren't here. [place]: for files without a number, what the album says they are. [date]: when it came out, for those. */
    class Gaps(val absent: List<app.playa.tagger.ReleaseTrack>, val place: Map<String, TagSet> = emptyMap(), val date: String? = null)
    private val NONE = Gaps(emptyList())
    private val kept = java.util.concurrent.ConcurrentHashMap<String, Gaps>()
    private fun key(al: Album) = "${al.id}:${al.tracks.size}:${al.tracks.count { it.trackNo > 0 }}"
    fun known(al: Album) = kept[key(al)] ?: NONE

    /** All of it is here, as far as the files say. [total], [discs]: how many songs its disc, and discs the album, has by the tags of one of them on [disc]. */
    fun complete(al: Album, disc: Int, total: Int?, discs: Int?): Boolean {
        val by = al.tracks.filter { it.trackNo > 0 }.groupBy({ maxOf(1, it.discNo) }, { it.trackNo }).mapValues { it.value.toSet() }
        if (by.isEmpty()) return al.tracks.size < 2   // One unnumbered file says nothing; several are an album that was never numbered.
        return by.all { (_, n) -> n.max() == n.size } && (total == null || (by[maxOf(1, disc)]?.size ?: 0) >= total) && by.size >= maxOf(by.keys.max(), discs ?: 1)
    }

    fun same(x: String, y: String) = MusicBrainz.similarity(x.replace("&", "and"), y.replace("&", "and")) >= 0.85

    /** What [album] has that [mine] doesn't, and where the unnumbered of [mine] belong; null if they don't look like the same album. */
    fun compare(mine: List<Track>, album: List<app.playa.tagger.ReleaseTrack>): Gaps? {
        val of = mine.associateWith { t -> album.firstOrNull { same(t.title, it.tags.title) } }
        if (of.values.count { it != null } * 2 <= mine.size) return null
        val place = of.entries.filter { it.key.trackNo == 0 && it.value != null }.associate { it.key.key to it.value!!.tags }
        return Gaps(album.filter { g -> mine.none { same(it.title, g.tags.title) } }, place, album.firstOrNull()?.tags?.date?.ifBlank { null }.takeIf { place.isNotEmpty() })
    }

    suspend fun find(app: app.playa.PlayaApp, al: Album): Gaps = kept[key(al)] ?: withContext(Dispatchers.IO) {
        val first = al.tracks.firstOrNull() ?: return@withContext NONE
        val tags = runCatching { app.tagWriter.read(android.net.Uri.parse(first.uri)).tags }.getOrNull()
        if (complete(al, first.discNo, tags?.trackTotal?.takeIf { it > 0 }, tags?.discTotal?.takeIf { it > 0 })) return@withContext NONE.also { kept[key(al)] = it }
        try {
            val known = tags?.mbReleaseId?.ifBlank { null }
            // By name there are often several: the first that has most of these songs is the one.
            val ids = if (known != null) listOf(known) else app.musicBrainz.searchReleases(al.name, al.artist, tags?.trackTotal)
                .filter { MusicBrainz.similarity(it.title, al.name) >= 0.85 && MusicBrainz.similarity(it.artist, al.artist) >= 0.7 && it.trackCount >= al.tracks.size }.map { it.id }.take(3)
            var got: Gaps? = null
            for (id in ids) { got = compare(al.tracks, app.musicBrainz.releaseTracks(id)); if (got != null) break }
            (got ?: NONE).also { kept[key(al)] = it }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { NONE }   // The album still shows; the gaps are asked for again next time.
    }
}

/** "2001 · 14 songs · 1 h 1 min". */
fun albumLine(al: Album, tracks: List<Track>) = listOfNotNull(al.year.takeIf { it > 0 }?.toString(), songs(tracks.size), span(tracks.sumOf { it.durationMs })).joinToString(" · ")

/**
 * An album's songs once each, for one you have in two copies: the starred one, else the lossless one,
 * else the longer. Another version (live, a remix) or another length is another song.
 */
fun oneOfEach(tracks: List<Track>, stars: Set<String>): List<Track> {
    val best = compareBy<Track>({ "t:${it.key}" in stars }, ::lossless, { it.durationMs })
    val groups = ArrayList<MutableList<Track>>()
    for (t in tracks) {
        val g = groups.firstOrNull { g -> val o = g[0];
            (o.discNo == t.discNo || o.discNo == 0 || t.discNo == 0) && o.trackNo == t.trackNo && kotlin.math.abs(o.durationMs - t.durationMs) < 15_000 &&
                app.playa.data.Owned.norm(o.title).ifEmpty { o.title } == app.playa.data.Owned.norm(t.title).ifEmpty { t.title } && app.playa.data.Owned.version(o.title) == app.playa.data.Owned.version(t.title) }
        if (g != null) g += t else groups += mutableListOf(t)
    }
    return groups.map { it.maxWith(best) }
}
fun lossless(t: Track) = !t.isOnline && t.uri.substringAfterLast('.').lowercase() in LOSSLESS
private val LOSSLESS = setOf("flac", "wav", "aiff", "aif", "alac", "ape", "wv")

/** Opens Android's folder picker; the chosen folder is kept and scanned. Returns the launcher's trigger. */
@UnstableApi
@Composable
fun rememberAddFolder(): () -> Unit {
    val a = LocalActions.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching { a.app.library.keep(uri) }.onFailure { a.offer("Android didn't give Playa lasting access to that folder. Another one may work.", "Folders") { a.settings("Library") }; return@rememberLauncherForActivityResult }
        val s = a.app.settings
        s.setMusicFolders(s.musicFolders.value + uri.toString())
        // The first folder also becomes the one tagged files move into.
        if (s.libraryFolder.value.isBlank()) s.setLibraryFolder(uri.toString())
        a.app.library.refresh()
    }
    return { pick.launch(null) }
}
