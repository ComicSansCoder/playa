package app.playa.ui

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
import java.time.format.DateTimeFormatter
import java.util.Locale


/** One line of the feed. */
private sealed interface Cell {
    /** Up to two closed albums. */
    data class Squares(val albums: List<Album>) : Cell
    /** An open album: its cover with its details beside it; its tracks follow. */
    data class Open(val album: Album) : Cell
    data class AlbumTrack(val track: Track, val album: Album, val index: Int) : Cell
    /** A track not in a complete album (an incomplete one, or none). */
    data class Loose(val track: Track, val list: List<Track>, val index: Int, val head: String?) : Cell
    /** Starred artists, side by side (the ★ feed). */
    data class Artists(val names: List<String>) : Cell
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
        // tap on a tab) brings the last one back. SYNC isn't offered offline or with ★ on.
        val homeTab by s.homeTab.collectAsStateWithLifecycle()
        val tabsBottom = s.homeTabsAt.collectAsStateWithLifecycle().value == "Bottom"
        val offline by s.offlineOnly.collectAsStateWithLifecycle()
        val syncShown = !offline && !starredOnly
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
            HomeShelf(playlistSort, homeSort, starredOnly, tab, expanded, syncShown, tabsBottom, picking = a.addToPlaylist) { t ->
                tick()
                val open = !(t == tab && expanded)
                expanded = open
                s.setHomeTab(t); s.setPlaylistsOpen(open)
            }
        }
        if (lib.noFolders) {
            shelf()
            Column(Modifier.padding(18.dp)) {
                Text("Choose your music folder", style = Type.headline)
                LinkText("Choose a folder") { addFolder() }
            }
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
            if ((songs.isNotEmpty() || lib.songs.isEmpty()) && heard != null) LibraryFeed(lib.albums, if (starredOnly) starred else songs, starredOnly, order, heard, ui, feedState)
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
    val groups = remember(base, open, starredOnly) {
        base.map { (head, g) ->
            val cells = mutableListOf<Cell>()
            // An open album takes its own line (cover and details), its tracks follow, then the rest of its row.
            g.albums.chunked(2).forEach { row ->
                val o = row.firstOrNull { it.id == open }
                if (o == null) cells += Cell.Squares(row)
                else {
                    cells += Cell.Open(o)
                    o.tracks.forEachIndexed { i, t -> cells += Cell.AlbumTrack(t, o, i) }
                    row.filter { it.id != o.id }.takeIf { it.isNotEmpty() }?.let { cells += Cell.Squares(it) }
                }
            }
            g.loose.forEachIndexed { i, t -> cells += Cell.Loose(t, g.loose, i, if (sort == "Released" || starredOnly) null else head) }
            head to cells.toList()
        }.let { gs ->
            // The ★ feed opens with the starred artists.
            val artists = stars.filter { it.startsWith("ar:") }.map { it.removePrefix("ar:") }.sortedBy { sortName(it) }
            if (starredOnly && artists.isNotEmpty()) listOf(STARRED_ARTISTS to listOf<Cell>(Cell.Artists(artists))) + gs else gs
        }
    }
    if (starredOnly && groups.isEmpty()) {
        Text("Nothing starred yet. Tap ◆ beside a track or album, or ☆ on an artist's page, to star it.", style = Type.deck, modifier = Modifier.padding(18.dp))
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
            is Cell.Squares -> Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                c.albums.forEach { al -> AlbumSquare(al, Modifier.weight(1f)) { toggle(al) } }
                if (c.albums.size == 1) Spacer(Modifier.weight(1f))
            }
            is Cell.Open -> OpenAlbum(c.album) { toggle(c.album) }
            is Cell.Artists -> NameRow(c.names.map { it to null })
            is Cell.AlbumTrack -> Box {
                val t = c.track
                TrackRow(t, c.album.tracks, c.index, ui.track?.key == t.key, number = if (t.trackNo > 0) "%02d".format(t.trackNo) else "–", sub = featuring(t.artist, c.album.artist))
            }
            is Cell.Loose -> TrackRow(c.track, c.list, c.index, ui.track?.key == c.track.key, sub = if (c.head != null) featuring(c.track.artist, c.head) else c.track.artist)
        }
    }
}

/** An album as a square of art with "Name (year)" under it. Tap opens it in place, hold selects. */
@Composable
internal fun AlbumSquare(al: Album, modifier: Modifier, onOpen: () -> Unit) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val pick = Pick("al:${al.id}", al.name, { al.tracks }, starKey = "al:${al.id}")
    val selected = a.selection.has(pick.id)
    Column(modifier.tapOrHold(onTap = { if (a.selection.active) a.selection.toggle(pick) else onOpen() },
        onHold = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); a.selection.toggle(pick) })) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Artwork(al.artUri, null, Modifier.fillMaxSize())
            if ("al:${al.id}" in a.stars) Text("★", style = Type.body.copy(color = P.accent), modifier = Modifier.align(Alignment.TopEnd).background(androidx.compose.ui.graphics.Color(0xAA000000)).padding(horizontal = 5.dp))
            if (selected) Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x99000000)), contentAlignment = Alignment.Center) { Text("✓", style = Type.headline) }
        }
        Text(al.name + if (al.year > 0) " (${al.year})" else "", style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
    }
}

/** An open album: the cover (tap to close) with its details beside it. */
@UnstableApi
@Composable
private fun OpenAlbum(al: Album, onClose: () -> Unit) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val pick = Pick("al:${al.id}", al.name, { al.tracks }, starKey = "al:${al.id}")
    // Full release date and genre come from the first file's tags.
    var tags by remember(al.id) { mutableStateOf<app.playa.tagger.TagSet?>(null) }
    LaunchedEffect(al.id) { tags = withContext(Dispatchers.IO) { runCatching { a.app.tagWriter.read(android.net.Uri.parse(al.tracks.first().uri)).tags }.getOrNull() } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
            Text(releaseDate(tags?.date, al.year), style = Type.meta)
            Text("${al.tracks.size} tracks · ${fmt(al.durationMs)}", style = Type.meta)
            tags?.genre?.takeIf { it.isNotBlank() }?.let { Text(it, style = Type.meta) }
            Row {
                LinkText("Play") { a.player.playTracks(al.tracks) }
                LinkText("Shuffle") { a.player.playTracks(al.tracks, al.tracks.indices.random(), shuffled = true) }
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
private object ImportState {
    var progress by mutableStateOf<String?>(null)
    var result by mutableStateOf<ImportResult?>(null)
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
                      picking: List<Track>? = null, onTab: (String) -> Unit) {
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
    val lists = if (starredOnly && pickTracks == null) all.filter { "pl:${it.id}" in a.stars } else all
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var creating by remember { mutableStateOf<Boolean?>(null) }   // online or not
    var newMenu by remember { mutableStateOf(false) }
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
        val tabs: @Composable () -> Unit = {
            HomeTab("PLAYLISTS", shelfOpen) { if (pickTracks == null) onTab("Playlists") }
            if (syncShown) HomeTab("SYNC", sharedOpen, dot = sharedNew, dim = pickTracks != null) {
                if (pickTracks != null) a.snack("Finish adding to playlists first") else onTab("Shared")
            }
        }
        val controls: @Composable () -> Unit = {
            if (sharedOpen) LinkText("Import") { importing = true }
            if (shelfOpen) MenuButton("New", if (needsOnline) listOf("◇ Online playlist" to { creating = true }) else listOf(
                    "◆ Library playlist" to { creating = false },
                    "◇ Online playlist" to { creating = true },
                ))
            // One sort button for what's showing: the open tab's lists, or the library when both are folded.
            val sharedSort by app.settings.sharedSort.collectAsStateWithLifecycle()
            val (sorts, current, setSort) = when {
                shelfOpen -> Triple(PLAYLIST_SORTS, sort, app.settings::setPlaylistSort)
                sharedOpen -> Triple(SHARED_SORTS, sharedSort, app.settings::setSharedSort)
                else -> Triple(HOME_SORTS, homeSort, app.settings::setHomeSort)
            }
            val now = if (current in sorts) current else sorts[0]
            Text("↕ $now", style = Type.action.copy(color = P.ink), maxLines = 1, modifier = Modifier.tap {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                setSort(sorts[(sorts.indexOf(now) + 1) % sorts.size])
            }.padding(start = 8.dp, end = 4.dp, top = 10.dp, bottom = 10.dp))
            if (pickTracks == null) Text(if (starredOnly) "★" else "☆", style = Type.body.copy(color = if (starredOnly) P.accent else P.graphite, fontSize = 18.sp), modifier = Modifier.tap {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                app.settings.setStarredOnly(!starredOnly)
            }.padding(horizontal = 6.dp, vertical = 10.dp))
        }
        // Large text: the tabs and the buttons each get a line, so nothing is pushed off the side.
        val row = Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 4.dp)
        if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) Column {
            Row(row, verticalAlignment = Alignment.CenterVertically) { tabs() }
            Row(row, Arrangement.End, Alignment.CenterVertically) { controls() }
        } else Row(row, verticalAlignment = Alignment.CenterVertically) { tabs(); Spacer(Modifier.weight(1f)); controls() }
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
            fun count(n: Int) = if (n == 1) "1 track" else "$n tracks"
            val starredCount = app.starred.collectAsStateWithLifecycle().value.size
            val autos = buildList {
                add(Triple("most", "Most played", most.size))
                add(Triple("starred", "Starred tracks", starredCount))
                folders.sorted().forEach { f -> add(Triple("folder:$f", f.substringAfterLast('/'), inFolder(lib.songs, f).size)) }
            }.filter { !starredOnly || it.first == "starred" }
            val offline by app.settings.offlineOnly.collectAsStateWithLifecycle()
            val tiles = sorted.map { p ->
                ListTile("pl:${p.id}", p.name, if (offline) count(p.count - p.streams) else trackStreamCount(p.count - p.streams, p.streams), if (p.online) "online" else "library", !p.online,
                    Pick("pl:${p.id}", p.name, { a.dao.playlistTracksOnce(p.id) }, playlistId = p.id, starKey = "pl:${p.id}", listKey = "pl:${p.id}"), Route.PlaylistPage(p.id))
            } + autos.map { (k, n, c) ->
                ListTile("auto:$k", n, count(c), "auto", true, Pick("auto:$k", n, {
                    when {
                        k == "most" -> a.dao.mostPlayedOnce(50).map(a::localOf)
                        k.startsWith("folder:") -> inFolder(app.library.library.value.songs, k.removePrefix("folder:"))
                        else -> app.starred.value
                    }
                }, listKey = "auto:$k"), Route.AutoPlaylist(k))
            }
            // New releases and the discovery mix (online things: hidden offline and with ★ on).
            val releases by app.releases.list.collectAsStateWithLifecycle()
            val weeks by app.settings.releaseWeeks.collectAsStateWithLifecycle()
            val seen by app.settings.releaseSeen.collectAsStateWithLifecycle()
            val extra = if (offline || starredOnly) emptyList() else {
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
            if (loaded != null) LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(ordered, key = { it.key }) { t ->
                    if (pickTracks == null || pickKeys == null) PlaylistSquare(t, t.key in pinned, Modifier.width(112.dp))
                    else {
                        val id = t.pick?.playlistId ?: 0L
                        val n = held[id] ?: 0
                        val full = n >= pickKeys.size
                        val allowed = !needsOnline || t.kind == "online"
                        PlaylistSquare(t, t.key in pinned, Modifier.width(112.dp), picked = n to pickKeys.size, enabled = allowed) {
                            if (!allowed) return@PlaylistSquare a.snack("Streams go only into online playlists")
                            haptic.performHapticFeedback(if (full) androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOff else androidx.compose.ui.hapticfeedback.HapticFeedbackType.ToggleOn)
                            app.scope.launch {
                                if (full) { a.dao.removeKeys(id, pickKeys); a.snack("Removed from ${t.name}") }
                                else a.snack(addedMessage(pickTracks.size, a.dao.append(id, pickTracks), t.name))
                            }
                        }
                    }
                }
            }
            if (pickTracks != null) PickingBar(pickTracks) { a.addToPlaylist = null }
        }
        if (sharedOpen) SharedRow()
    }
    Column(Modifier.fillMaxWidth()) {
        if (bottom) { Rule(); body(); header() }
        else { header(); body(); Rule() }
    }
    if (importing) SharedImportPopup { importing = false }
    creating?.let { online ->
        NamePopup(if (online) "NEW ONLINE PLAYLIST" else "NEW LIBRARY PLAYLIST", app.settings.playlistPrefix.value) { n -> creating = null
            if (n != null) app.scope.launch {
                val name = app.settings.prefixed(n)
                a.dao.createWith(name, pickTracks ?: emptyList(), online = online)
                if (pickTracks != null) a.snack("Added to $name")
            }
        }
    }
}

/** Under the row while adding: what's being added, downloading streams, and Done. */
@UnstableApi
@Composable
private fun PickingBar(tracks: List<Track>, done: () -> Unit) {
    val a = LocalActions.current
    val streams = tracks.filter { it.isOnline }
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (tracks.none(a::inLibrary)) "TO LIBRARY" else "ADDING", style = Type.kicker.copy(color = P.accent, fontSize = 11.sp), maxLines = 1)
            Text(if (tracks.size == 1) tracks[0].title else "${tracks.size} tracks", style = Type.nameSmall.copy(color = P.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (streams.isNotEmpty()) {
            // Both, or only the one chosen in Settings.
            val via by a.app.settings.addVia.collectAsStateWithLifecycle()
            if (via != "Seeker") LinkText("Playa") { done(); a.downloadInApp(streams) }
            if (via != "Playa" && via != "In-app") LinkText("Seeker") { done(); a.soulseek(streams) }
        }
        LinkText("Done", color = P.graphite) { done() }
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

/** One of the home tabs: ink, underlined and ▾ while its row is open; grey when folded. */
@Composable
private fun HomeTab(label: String, open: Boolean, dot: Boolean = false, dim: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.tap(onClick).padding(start = 4.dp, end = 14.dp, top = 10.dp, bottom = 8.dp)) {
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
            catch (e: Exception) { a.snack(e.message ?: "Import failed") }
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
        text.onSuccess { importText(it, name) }.onFailure { a.snack("Couldn't read that file: ${it.message}") }
        }
    }

    Column(Modifier.fillMaxWidth()) {
    val choices = listOf(
        "Link or links" to { pasting = true },
        "Links file (.txt)" to { txt.launch(arrayOf("text/*", "application/octet-stream")) },
        "NewPipe backup (.zip)" to { zip.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed")) },
    )
    // In a pop-up (Quick settings) a menu can't open over it: the choices are buttons there.
    if (inline) Column { choices.forEach { (label, run) -> LinkText(label, enabled = im.progress == null) { run() } } }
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
            if (r.skipped.isNotEmpty()) Text(r.skipped.take(12).joinToString("\n") + if (r.skipped.size > 12) "\n…" else "", style = Type.nameSmall)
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
    if (im.progress != null) return a.snack("An import is already running")
    im.progress = "Looking up links"
    app.scope.launch {
        try {
            val apple = AppleMusicImport.linkIn(text)
            val spotify = SharedSync.SPOTIFY.find(text)?.value
            done(if (apple != null) app.appleImport.import(apple, name) { d, n -> im.progress = "Finding songs  $d / $n" }
            else if (spotify != null) app.shared.importPlaylist(spotify, name, app.settings::prefixed) { d, n -> im.progress = "Finding songs  $d / $n" }
            else app.newPipeImport.importLinks(text, name.ifBlank { "Imported" }) { d, n -> im.progress = "Looking up links  $d / $n" })
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { a.snack(Online.explain(e))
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
            if (t.kind != "auto") Text(if (starred) "★" else if (t.local) "◆" else "◇", style = Type.body.copy(color = if (starred) P.accent else androidx.compose.ui.graphics.Color(0xFFEDEBE6), fontSize = 13.sp),
                modifier = Modifier.align(Alignment.TopEnd).background(androidx.compose.ui.graphics.Color(0xAA000000)).padding(horizontal = 5.dp))
            if (pinned) Text("▲", style = Type.body.copy(color = P.accent, fontSize = 11.sp),
                modifier = Modifier.align(Alignment.TopStart).background(androidx.compose.ui.graphics.Color(0xAA000000)).padding(horizontal = 4.dp))
            if (selected) Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x99000000)), contentAlignment = Alignment.Center) { Text("✓", style = Type.headline.copy(color = androidx.compose.ui.graphics.Color.White)) }
            picked?.takeIf { it.first > 0 }?.let { (n, of) ->
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0x99000000)), contentAlignment = Alignment.Center) {
                    Text(if (n >= of) "✓" else "$n/$of", style = Type.headline.copy(color = P.accent))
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
        LinkText("Import", enabled = text.isNotBlank()) { done(text, name.trim()) }
    }
}

/** Header for playlist pages; total runtime on the right. */
@UnstableApi
@Composable
fun PageHeader(title: String, sub: String, tracks: List<Track>, art: Any? = null, mark: (@Composable () -> Unit)? = null, onPlay: () -> Unit = {},
               artContent: (@Composable () -> Unit)? = null, extra: (@Composable RowScope.() -> Unit)? = null) {
    Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            if (artContent != null) Box(Modifier.size(110.dp)) { artContent() } else if (art != null) Artwork(art, 110.dp)
            Column(Modifier.weight(1f).padding(start = if (art != null || artContent != null) 14.dp else 0.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Text(title, style = Type.nameBig, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    mark?.invoke()
                }
                Row {
                    Text(sub, style = Type.meta, modifier = Modifier.weight(1f))
                    tracks.sumOf { it.durationMs }.takeIf { it > 0 }?.let { Text(fmt(it), style = Type.nameSmall) }
                }
            }
        }
        PlayShuffle(tracks, onPlay = onPlay)
        if (extra != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = extra)
        Rule()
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

@UnstableApi
@Composable
fun AlbumPage(id: Long, ui: PlayerUi) {
    val a = LocalActions.current
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val al = lib.albums.firstOrNull { it.id == id } ?: return
    // Full release date and genre come from the first file's own tags.
    var tags by remember(id) { mutableStateOf<app.playa.tagger.TagSet?>(null) }
    LaunchedEffect(id) {
        tags = withContext(Dispatchers.IO) { runCatching { a.app.tagWriter.read(android.net.Uri.parse(al.tracks.first().uri)).tags }.getOrNull() }
    }
    // The header stays put; only the tracks scroll.
    Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Artwork(al.artUri, 132.dp)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Row(verticalAlignment = Alignment.Top) {
                            Text(al.name, style = Type.nameBig, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Mark(true, "al:${al.id}")
                        }
                        Text(al.artist, style = Type.name.copy(color = P.accent), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.tap { a.nav.push(Route.ArtistPage(al.artist)) })
                    }
                }
                Spacer(Modifier.height(10.dp))
                InfoLine("Released", releaseDate(tags?.date, al.year))
                InfoLine("Tracks", al.tracks.size.toString())
                InfoLine("Runtime", fmt(al.durationMs))
                tags?.genre?.takeIf { it.isNotBlank() }?.let { InfoLine("Genre", it) }
                PlayShuffle(al.tracks)
                Rule()
            }
        Box(Modifier.weight(1f)) { TrackList(al.tracks, ui, numbered = true, artist = al.artist) }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(label, style = Type.meta, modifier = Modifier.width(92.dp))
        Text(value, style = Type.meta.copy(color = P.ink))
    }
}

private val LONG_DATE = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.getDefault())
private val MONTH_YEAR = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())

/** "17 August 1959" from a full date, "August 1959" from year-month, else just the year. */
private fun releaseDate(tag: String?, year: Int): String {
    val t = tag?.trim().orEmpty()
    runCatching { return java.time.LocalDate.parse(t.take(10)).format(LONG_DATE) }
    runCatching { return java.time.YearMonth.parse(t.take(7)).format(MONTH_YEAR) }
    return t.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) } ?: if (year > 0) year.toString() else "Unknown"
}

/** Opens Android's folder picker; the chosen folder is kept and scanned. Returns the launcher's trigger. */
@UnstableApi
@Composable
fun rememberAddFolder(): () -> Unit {
    val a = LocalActions.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching { a.app.library.keep(uri) }.onFailure { a.snack("Couldn't keep access to that folder"); return@rememberLauncherForActivityResult }
        val s = a.app.settings
        s.setMusicFolders(s.musicFolders.value + uri.toString())
        // The first folder also becomes the one tagged files move into.
        if (s.libraryFolder.value.isBlank()) s.setLibraryFolder(uri.toString())
        a.app.library.refresh()
    }
    return { pick.launch(null) }
}
