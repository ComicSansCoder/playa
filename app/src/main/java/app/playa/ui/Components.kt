package app.playa.ui

import app.playa.data.Names
import app.playa.tagger.TagSet
import app.playa.data.Album
import app.playa.Report
import app.playa.playback.VlcPlayer.Origin
import app.playa.importer.SongSearch
import kotlinx.coroutines.flow.first
import android.content.Intent
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import app.playa.PlayaApp
import app.playa.Requests
import app.playa.data.Track
import app.playa.data.DeletedPlaylist
import app.playa.data.Owned
import app.playa.discover.Release
import app.playa.data.Star
import androidx.compose.ui.draw.drawBehind
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.transformations
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.playa.online.Online
import app.playa.online.UpdateCheck
import app.playa.online.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** A place in a track: 0:00 at its start (where [fmt] would show it as unknown). */
fun fmtPos(ms: Long): String = if (ms <= 0) "0:00" else fmt(ms)

fun fmt(ms: Long): String {
    if (ms <= 0) return "–:––"
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** True while offline-only is on: album art is shown as one-bit dithered pictures. */
val LocalDither = staticCompositionLocalOf { false }

/** Square artwork, no rounding anywhere. A [ImageBitmap] (a made-up playlist picture) is drawn with sharp pixels. */
@Composable
fun Artwork(data: Any?, size: Dp?, modifier: Modifier = Modifier) {
    val m = if (size != null) modifier.size(size) else modifier
    if (data is ImageBitmap) { Image(data, null, m, contentScale = ContentScale.Crop, filterQuality = FilterQuality.None); return }
    val dither = LocalDither.current
    val ctx = LocalPlatformContext.current
    val model = if (dither && data != null) remember(data) { ImageRequest.Builder(ctx).data(data).transformations(DitherTransformation()).build() } else data
    if (data == null) { Box(m) { Blank() }; return }
    // The empty square is behind the picture rather than swapped for it: one layout pass, not two.
    var failed by remember(data) { mutableStateOf(false) }
    val back = P.lifted
    Box(m.drawBehind { drawRect(back) }) {
        if (failed) Blank()
        else AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
            filterQuality = if (dither) FilterQuality.None else FilterQuality.Low, onError = { failed = true })
    }
}

@Composable
private fun Blank() = Box(Modifier.fillMaxSize().background(P.lifted).border(0.5.dp, P.hairline), contentAlignment = Alignment.Center) {
    Icon(Glyph.Note, null, tint = P.hairline)
}

/** Something long-pressed into the selection: a track, album, artist, folder or playlist. */
data class Pick(
    val id: String, val label: String,
    val tracks: suspend () -> List<Track>,
    val playlistId: Long? = null,       // set when the pick *is* a playlist
    val inPlaylist: Long? = null,       // set when the pick is a row inside a playlist
    val position: Int? = null,
    /** What starring this pick stars: "t:…", "al:…" or "pl:…". */
    val starKey: String? = null,
    /** A stream not on the phone (it can be downloaded, not deleted). */
    val stream: Boolean = false,
    /** A stream that isn't in the library (not in any playlist, not starred). */
    val outside: Boolean = false,
    /** For a playlist tile ("pl:12", "auto:most", "auto:folder:…"): what Pin and New art act on. */
    val listKey: String? = null,
)

class Selection {
    val picks = mutableStateMapOf<String, Pick>()
    val active get() = picks.isNotEmpty()
    fun toggle(p: Pick) { if (p.id in picks) picks.remove(p.id) else picks[p.id] = p }
    fun has(id: String) = id in picks
    fun clear() = picks.clear()

    // ---- Press and drag: hold a row, then slide over others to select them too ----
    private class Row(val pick: Pick, val group: String, val at: androidx.compose.ui.layout.LayoutCoordinates)
    private val rows = HashMap<String, Row>()
    private var before: Map<String, Boolean> = emptyMap()
    private var adding = true
    private var anchorY = 0f
    private var anchorId = ""
    private var group = ""
    fun register(p: Pick, group: String, at: androidx.compose.ui.layout.LayoutCoordinates) { rows[p.id] = Row(p, group, at) }
    fun unregister(id: String) { rows.remove(id) }
    private fun span(r: Row): ClosedFloatingPointRange<Float>? = r.at.takeIf { it.isAttached }?.let { val y = it.positionInWindow().y; y..(y + it.size.height) }

    /** The hold landed on [p]: it toggles, and the drag selects (or unselects) like it. */
    fun beginDrag(p: Pick) {
        before = rows.keys.associateWith { has(it) }
        toggle(p); adding = has(p.id)
        val r = rows[p.id]; group = r?.group ?: ""; anchorId = p.id
        anchorY = r?.let(::span)?.let { (it.start + it.endInclusive) / 2 } ?: 0f
    }
    /** The hold was the start of something else (Android's back gesture): the selection is as it was. */
    fun undoDrag() { for ((id, was) in before) if (was != has(id)) { if (was) rows[id]?.let { picks[id] = it.pick } else picks.remove(id) } }
    /**
     * The list moved [dy] under the finger (scrolling at an edge). The range runs from the row the
     * hold began on, wherever it is now, not from where it was on the screen: otherwise rows
     * already selected that scroll up past that point were taken out again.
     */
    fun shift(dy: Float) { anchorY += dy }
    /** The finger is at window height [y]: rows between it and where the hold began follow it; rows left behind go back. True if anything changed. */
    fun dragTo(y: Float): Boolean {
        rows[anchorId]?.let(::span)?.let { anchorY = (it.start + it.endInclusive) / 2 }
        val lo = minOf(anchorY, y); val hi = maxOf(anchorY, y)
        var changed = false
        for ((id, r) in rows) {
            if (r.group != group) continue
            val sp = span(r) ?: continue
            val want = if (sp.endInclusive > lo && sp.start < hi) adding else before[id] ?: has(id)
            if (want != has(id)) { if (want) picks[id] = r.pick else picks.remove(id); changed = true }
        }
        return changed
    }
}

/**
 * Tap runs [onTap]; hold selects [pick], and sliding up or down without lifting selects every row
 * passed over ([group] keeps the queue and the page beneath it apart). Holding near the list's top
 * or bottom edge scrolls it (see [EdgeScroll]) and keeps selecting.
 */
@Composable
fun Modifier.dragSelect(pick: Pick, group: String, onTap: () -> Unit): Modifier {
    val sel = LocalActions.current.selection
    val haptic = LocalHapticFeedback.current
    val tap by rememberUpdatedState(onTap)
    val p by rememberUpdatedState(pick)
    var at by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    DisposableEffect(pick.id) { onDispose { sel.unregister(pick.id) } }
    val dispatcher = remember { androidx.compose.ui.input.nestedscroll.NestedScrollDispatcher() }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val wide = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.let { if (it > 0) it.toFloat() else Float.MAX_VALUE }
    // Kept alive while it's being dragged from, even once scrolled out of sight.
    val pinnable = androidx.compose.ui.layout.LocalPinnableContainer.current
    return this.nestedScroll(remember { object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {} }, dispatcher)
        .onGloballyPositioned { at = it; sel.register(p, group, it) }.pointerInput(pick.id) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val x = at?.takeIf { it.isAttached }?.localToWindow(down.position)?.x ?: Float.MAX_VALUE
            when (awaitHold(down, holds = x >= BACK_EDGE.toPx() && x <= wide - BACK_EDGE.toPx())) { Hold.TAP -> { tap(); return@awaitEachGesture }; Hold.NONE -> return@awaitEachGesture; Hold.HELD -> {} }
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            sel.beginDrag(p)
            val pin = pinnable?.pin()
            // Window height of the finger, and the list it's in, for scrolling at the edges.
            var fingerY = at?.takeIf { it.isAttached }?.localToWindow(down.position)?.y ?: 0f
            val view = at?.takeIf { it.isAttached }?.let(EdgeScroll::viewport)
            val edge = if (view == null) null else scope.launch {
                var since = -1L; var last = 0L
                while (true) {
                    val now = androidx.compose.runtime.withFrameMillis { it }
                    val frame = if (last == 0L) 16f else (now - last).toFloat().coerceIn(1f, 50f); last = now
                    if (!EdgeScroll.inZone(fingerY, view.top, view.bottom, density)) { since = -1L; continue }
                    if (since < 0) since = now
                    val d = EdgeScroll.step(fingerY, view.top, view.bottom, now - since, frame, density)
                    // A drag of -d: the list moves the other way, showing what's past the edge.
                    val used = dispatcher.dispatchPostScroll(androidx.compose.ui.geometry.Offset.Zero, androidx.compose.ui.geometry.Offset(0f, -d),
                        androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput)
                    sel.shift(used.y)
                    if (sel.dragTo(fingerY)) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                }
            }
            try {
                while (true) {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                    val lifted = !c.pressed
                    if (lifted && c.isConsumed) { sel.undoDrag(); break }
                    at?.takeIf { it.isAttached }?.let { fingerY = it.localToWindow(c.position).y; if (sel.dragTo(fingerY)) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                    c.consume()
                    if (lifted) break
                }
            } finally { edge?.cancel(); pin?.release() }
        }
    }
}

/** What every screen can do; provided once at the root. */
@UnstableApi
class Actions(val app: PlayaApp, val nav: Nav, /** Shows a message, with a button that does something about it. */ private val say: (String, String?, (() -> Unit)?) -> Unit) {
    val selection = Selection()
    /** More than one song is selected: the playlists are up to put them in (see the root). */
    var selectingMany by mutableStateOf(false)
    /** The context menu, if one is open. */
    val menu = MenuState()

    // ---- Messages. One that says something didn't work always offers the way on. ----
    val snack: (String) -> Unit = { say(it, null, null) }
    val undoable: (String, () -> Unit) -> Unit = { m, undo -> say(m, "Undo", undo) }
    fun offer(message: String, action: String, run: () -> Unit) = say(message, action, run)
    /** Something needs the internet while Offline only is on: turn it off, and carry on with [then]. */
    fun offline(then: (() -> Unit)? = null) = offer("Playa is in offline mode.", "Online") { goOnline(then) }
    fun goOnline(then: (() -> Unit)? = null) {
        app.settings.setOffline(false)
        if (then != null) app.scope.launch { app.settings.offlineOnly.first { !it }; kotlinx.coroutines.delay(100); then() }
    }
    /** [e] in plain words, and trying again. */
    fun trouble(e: Throwable, retry: () -> Unit) { if (e is app.playa.online.OfflineException || e.cause is app.playa.online.OfflineException) offline(retry) else offer(Online.explain(e), "Retry", retry) }

    // ---- Ways to go ----
    fun section(name: String) { nav.stack.clear(); app.settings.setLastSection(name) }
    /** Settings with [heading] open. */
    fun settings(heading: String) { SettingsOpen.only(heading); section("Settings") }
    /** Search with [words] in the box, looked for at once unless [go] is false. */
    fun search(words: String = "", go: Boolean = words.isNotBlank()) {
        SearchState.reset(); SearchState.query = words; SearchState.asked = go
        if (nav.top != Route.Search) nav.push(Route.Search)
    }
    /** A question with a few answers (which app downloads it). */
    var asking by mutableStateOf<Pair<String, List<Pair<String, () -> Unit>>>?>(null)

    /** The page of [t]'s artist (a stream's channel is often "Artist - Topic"). */
    fun openArtist(t: Track) {
        val artist = localOf(t).artist.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim()
        if (artist.isNotBlank() && artist != "Unknown artist") return nav.push(Route.ArtistPage(artist))
        if (isLocal(t)) offer("This file doesn't say who it's by.", "Tag") { tag(listOf(t)) } else offer("This stream doesn't say who it's by.", "Rename") { renaming = t }
    }
    /** Its album's page, or if that's not on the phone, what's known about the song. */
    fun openAlbum(t: Track) {
        val id = localOf(t).albumId
        nav.push(if (app.library.library.value.albums.any { it.id == id }) Route.AlbumPage(id) else Route.TrackInfo(t))
    }

    /** Looks [words] up in the browser, for what Playa has no source for. */
    fun web(words: String) {
        runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://duckduckgo.com/?q=" + android.net.Uri.encode(words))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { snack("There's no browser on this phone to look in.") }
    }

    /** One-line hints, each shown the first time only. */
    fun tip(id: String, text: String) { if (id !in app.settings.tips.value) { app.settings.setTip(id); snack(text) } }
    private var adding by mutableStateOf<List<Track>?>(null)
    /** Tracks being added to playlists (the PLAYLISTS row is open for them). */
    var addToPlaylist: List<Track>?
        get() = adding
        set(v) {
            val keep = v?.filterNot(::passing)
            if (v != null && keep.isNullOrEmpty()) notKept() else adding = keep
        }
    /** A file opened from another app: Playa can only read it for now. */
    private fun passing(t: Track) = t.key.startsWith(Requests.OPENED)
    private fun notKept() = offer("This file isn't in one of your music folders, so it can't be kept yet.", "Folders") { settings("Library") }
    /** Streams are listed in the library (Settings), so they can be starred and renamed; kept current by the root. */
    var streamsInLibrary by mutableStateOf(false)
    /** A stream being renamed (see the root). */
    var renaming by mutableStateOf<Track?>(null)

    /** Copies a stream's page address. */
    fun copyLink(t: Track) = copyLink(t.title, t.uri)
    fun copyLink(name: String, url: String) {
        app.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText(name, url))
        offer("Link copied", "Share") {
            runCatching { app.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    /** Keys of the tracks in the queue, and of the one playing; kept current by the root, so rows anywhere can show it. */
    var queueKeys by mutableStateOf<Set<String>>(emptySet())
    var playingKey by mutableStateOf<String?>(null)
    /** The file of the song playing, when it's a stream of one that's on the phone too. */
    var playingOwn by mutableStateOf<String?>(null)

    /** Keys of everything starred; kept current by the root. */
    var stars by mutableStateOf<Set<String>>(emptySet())
    /** Keys of the streams that are in the library (in a playlist, with streams listed in Settings); kept current by the root. */
    var savedStreams by mutableStateOf<Set<String>>(emptySet())
    /** In the library: a file on the phone, or a saved stream. */
    fun inLibrary(t: Track) = t.key in savedStreams || isLocal(t)
    val player get() = app.player
    val dao get() = app.db.dao()

    /** The file on the phone for [t]: itself if it's a file, the matching file if it's a stream you already own. */
    fun localOf(t: Track): Track { libraryTick; return if (t.isOnline) app.library.owned(t) ?: t else t }
    /** Changes with the library, so what's drawn from [localOf] is drawn again; kept current by the root. */
    var libraryTick by mutableIntStateOf(0)
    /** On the phone (downloaded), either as a file or because the same song is. */
    fun isLocal(t: Track) = !localOf(t).isOnline
    fun starKey(t: Track) = "t:${localOf(t).key}"
    fun starred(t: Track) = starKey(t) in stars

    /** The page with the newest Playa, in the browser. */
    fun openUpdate() {
        runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(UpdateCheck.PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { offer("There's no browser to open the download page.", "Link") { copyLink("Playa", UpdateCheck.PAGE) } }
    }

    /** [exact]: streams from an online search play as they are, not as a file that looks like them. */
    fun play(list: List<Track>, i: Int, exact: Boolean = false) = start(list, i, exact = exact)
    /** Plays [list], noting where it's from ([from]: the page that's open, unless said). */
    fun start(list: List<Track>, i: Int = 0, shuffled: Boolean = false, exact: Boolean = false, from: Origin = here(list)) {
        player.playTracks(list, i, shuffled, exact, from)
        if (from.name.isEmpty()) app.scope.launch {
            val id = from.key.substringAfter(':').toLongOrNull() ?: return@launch
            val name = (if (from.key.startsWith("sh:")) dao.sharedList(id)?.name else dao.playlistsById(listOf(id)).firstOrNull()?.name) ?: return@launch
            if (player.origin.value == from) player.origin.value = from.copy(name = name)
        }
    }

    /** Where a queue started here comes from. */
    private fun here(list: List<Track>): Origin {
        val album = list.firstOrNull()?.albumId?.takeIf { id -> id > 0 && list.size > 1 && list.all { it.albumId == id && !it.isOnline } }
        return when (val r = nav.top) {
            is Route.PlaylistPage -> Origin("pl:${r.id}", "")
            is Route.SharedPage -> Origin("sh:${r.id}", "")
            is Route.AutoPlaylist -> Origin("auto:${r.kind}", autoName(r.kind))
            is Route.ArtistPage -> Origin("ar:${r.name}", r.name)
            is Route.ReleasePage -> Origin("album", r.release.title)
            else -> if (album != null) Origin("al:$album", list[0].album.orEmpty())
                else if (r == Route.Search) Origin("search", SearchState.query.trim().let { if (it.isEmpty()) "Search" else "Search: $it" })
                else if (r == Route.Releases) Origin("releases", "New from your artists")
                else app.settings.lastSection.value.let { Origin("section:$it", if (it == "Library" && app.settings.starredOnly.value) "Starred" else it) }
        }
    }
    /** Opens what a queue is from. */
    fun open(o: Origin) {
        val id = o.key.substringAfter(':')
        when (o.key.substringBefore(':')) {
            "pl" -> nav.push(Route.PlaylistPage(id.toLong())); "sh" -> nav.push(Route.SharedPage(id.toLong())); "auto" -> nav.push(Route.AutoPlaylist(id))
            "al" -> nav.push(Route.AlbumPage(id.toLong())); "ar" -> nav.push(Route.ArtistPage(id)); "releases" -> nav.push(Route.Releases)
            "search" -> search(o.name.substringAfter(": ", ""), go = false); "section" -> { section(id); nav.moved() }
        }
    }
    fun playNext(t: List<Track>, exact: Boolean = false) { player.playNext(t, exact); app.autoplay.steer(if (exact) t else t.map(::localOf)); snack(if (t.size == 1) "Plays next" else "${t.size} songs play next") }
    /** Added by hand: before autoplay's suggestions waiting at the end, not after them. */
    fun enqueue(t: List<Track>, exact: Boolean = false) {
        app.autoplay.steer(if (exact) t else t.map(::localOf))
        if (player.mediaItemCount == 0) player.enqueue(t, exact) else player.insert(app.autoplay.userInsertIndex(), if (exact) t else t.map(::localOf))
        snack(if (t.size == 1) "Added to queue" else "${t.size} songs added to queue")
    }

    /** Plays a list by its key ("pl:12", "sh:3", "auto:starred"), from the playlists widget. */
    fun playList(key: String) {
        app.scope.launch {
            val id = key.substringAfter(':').toLongOrNull() ?: 0L
            val t = when {
                key.startsWith("pl:") -> dao.playlistTracksOnce(id).also { dao.played(id) }
                key.startsWith("sh:") -> dao.sharedTracksOnce(id).also { dao.playedShared(id) }
                key == "auto:most" -> dao.mostPlayedOnce(50)
                else -> app.starred.value
            }.map(::localOf).filter { !app.settings.offlineOnly.value || app.cache.offline(it) }
            if (t.isNotEmpty()) start(t, from = if (key.startsWith("auto:")) Origin(key, autoName(id0(key))) else Origin(key, ""))
            else if (app.settings.offlineOnly.value) offer("Nothing in this playlist is on the phone.", "Online") { goOnline { playList(key) } }
            else offer("This playlist is empty.", "Search") { search() }
        }
    }

    private fun id0(key: String) = key.substringAfter(':')

    /** Stars or unstars [keys] (albums, playlists, tracks already known). */
    fun setStar(keys: List<String>, on: Boolean) {
        if (keys.isEmpty()) return
        app.scope.launch { if (on) dao.star(keys.map { Star(it) }) else dao.unstar(keys) }
    }
    fun toggleStar(key: String) = setStar(listOf(key), key !in stars)
    /** Stars or unstars a track under [key]. A stream needn't be in a playlist first: its star puts it in Starred tracks. */
    fun toggleStar(t: Track, key: String = starKey(t)) {
        if (key in stars) return setStar(listOf(key), false)
        if (passing(t)) return notKept()
        val self = if (key == "t:${t.key}") t else localOf(t)
        val outside = self.isOnline && !inLibrary(self)
        app.scope.launch { dao.starTracks(listOf(self)) }
        if (outside) offer("Starred", "Show") { nav.push(Route.AutoPlaylist("starred")) }
    }
    /** Stars several songs, streams that aren't in the library too. */
    fun starAll(t: List<Track>) { app.scope.launch { dao.starTracks(t.map(::localOf)) }; offer("Starred ${songs(t.size)}", "Show") { nav.push(Route.AutoPlaylist("starred")) } }
    /** Artists are starred by name ("ar:Burial"), whatever the case they're written in. */
    fun artistStarred(name: String) = stars.any { it.equals("ar:$name", ignoreCase = true) }
    fun toggleArtistStar(name: String) {
        val have = stars.filter { it.equals("ar:$name", ignoreCase = true) }
        if (have.isNotEmpty()) { setStar(have, false); snack("Unstarred $name") } else { setStar(listOf("ar:$name"), true); snack("Starred $name") }
    }

    /** The list a picture is being picked for (the root opens Android's picker for it). */
    var picturing by mutableStateOf<String?>(null)
    /** Picks a picture for a playlist, or with one there already, asks whether to change it or go back to the drawn one. */
    fun picture(key: String) {
        if (!app.pictures.has(key)) { picturing = key; return }
        asking = "PICTURE" to listOf("Remove" to {
            val was = app.pictures.bytes(key); app.pictures.remove(key)
            if (was != null) undoable("Picture removed") { app.scope.launch(Dispatchers.IO) { runCatching { app.pictures.put(key, was) } } }
        }, "Change" to { picturing = key })
    }

    /** Keeps an artist out of autoplay, or lets them back in. */
    fun block(name: String, on: Boolean) {
        if (on) { app.autoplay.block(name); undoable("$name won't come up in autoplay") { app.settings.setBlocked(name, false) } }
        else { app.settings.setBlocked(name, false); snack("$name can come up in autoplay again") }
    }

    /** An email about something that's wrong, written out for the user to finish and send. */
    fun report() {
        if (Report.send(app)) Report.forget(app)
        else offer("There's no mail app on this phone. Reports go to ${Report.TO}.", "Copy") { copyLink("Playa report", Report.TO + "\n\n" + Report.body(Report.last(app))) }
    }

    /** A question before something that can't be undone: [text], and [yes] on the button that does it. */
    var confirming by mutableStateOf<Triple<String, String, () -> Unit>?>(null)
    fun confirm(text: String, yes: String, then: () -> Unit) { confirming = Triple(text, yes, then) }

    /** Files to swap for their streams: what was found for each, waiting for "Replace" (see [StreamSwapPopup]). */
    var swapping by mutableStateOf<List<Pair<Track, Track?>>?>(null)

    /**
     * Swaps downloads for streams: the stream a file was downloaded from, else its song on YouTube
     * Music (the same version and length, as [app.playa.data.Owned] judges). Many at once are asked
     * about before they're looked for, and nothing changes before "Replace".
     */
    fun replaceWithStream(t: List<Track>, sure: Boolean = false) {
        val files = t.map(::localOf).filterNot { it.isOnline }.distinctBy { it.key }
        if (files.isEmpty()) return snack("These are streams already.")
        if (app.settings.offlineOnly.value) return offline { replaceWithStream(t, sure) }
        if (files.size > 1 && !sure) return confirm("Swap ${files.size} files for streams? Playa looks for each one first, and shows you what it found before anything is deleted.", "Look") { replaceWithStream(files, true) }
        if (looking) return snack("Still finding the last ones.")
        looking = true
        snack(if (files.size == 1) "Finding \"${files[0].title}\" online…" else "Finding ${files.size} songs online…")
        app.scope.launch {
            try {
                val from = app.downloads.list.value.filter { it.state == "done" && it.file != null }.associate { it.file to it.track }
                var wrong: Exception? = null
                val found = withContext(Dispatchers.IO) {
                    files.map { f -> f to (from[f.uri] ?: try {
                        // A long list is asked for calmly: YouTube Music turns away a phone that asks too fast.
                        if (files.size > 20) kotlinx.coroutines.delay(400)
                        SongSearch.find(if (f.artist == "Unknown artist") f.copy(artist = "") else f) { q -> Online.search(q, Source.YT_MUSIC) }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { wrong = e; null })?.copy(album = f.album) }
                }
                val none = found.none { it.second != null }
                // Not being able to look isn't the same as there being nothing.
                if (none && wrong != null) trouble(wrong) { replaceWithStream(files, true) }
                else if (none) offer(if (files.size == 1) "There's no stream of \"${files[0].title}\" to put in its place, so the file stays." else "None of them has a stream to put in its place, so the files stay.", "Search") { search("${files[0].artist} ${files[0].title}") }
                else swapping = found
            } finally { looking = false }
        }
    }
    private var looking = false

    /** Does the swap: the stream takes the file's place everywhere (playlists, stars, history, the queue), then the file is deleted. */
    suspend fun swapToStreams(pairs: List<Pair<Track, Track>>): Int {
        var done = 0
        for ((f, s) in pairs) {
            // Out of the library first, not at the next scan: until then the stream would be taken for the file, and its star with it.
            withContext(Dispatchers.Default) { app.library.forget(f.key) }
            val lists = dao.playlistsWith(f.key)
            dao.rekey(f.key, s)
            if (lists.isNotEmpty()) dao.makeOnline(lists)
            else {
                // In no playlist: it would leave the library with the file, so it's kept in "Saved online".
                val id = dao.playlistNamed("Saved online") ?: dao.createWith("Saved online", emptyList(), online = true)
                dao.append(id, listOf(s))
            }
            player.replace(f.key, s)
            if (withContext(Dispatchers.IO) { runCatching { app.tagWriter.delete(android.net.Uri.parse(f.uri)) }.getOrDefault(false) }) done++
        }
        app.library.refresh()
        return done
    }

    /** Saves streams as files with NewPipe; progress is in the Downloads section. */
    fun downloadInApp(t: List<Track>) {
        if (app.settings.offlineOnly.value) return offline { downloadInApp(t) }
        val n = app.downloads.add(t.filter { it.isOnline })
        offer(when (n) { 0 -> "Already in Downloads"; 1 -> "Downloading"; else -> "Downloading $n" }, "Show") { section("Downloads") }
    }

    /** Downloads [t] the way Settings says: with Playa, with Seeker, or asking each time. */
    fun download(t: List<Track>) = via({ downloadInApp(t) }, { soulseek(t) })
    fun download(r: Release) = via({ getRelease(r) }, { soulseekQuery("${r.artist} ${r.title}") })
    private fun via(playa: () -> Unit, seeker: () -> Unit) = when (app.settings.addVia.value) {
        "Seeker" -> seeker()
        "Ask" -> if (seekerHere()) asking = "DOWNLOAD WITH" to listOf("Playa" to playa, "Seeker" to seeker) else playa()
        else -> playa()
    }
    private fun seekerHere() = app.packageManager.getLaunchIntentForPackage(SEEKER) != null

    /** Asks, then deletes playlists (their songs stay). Runs on the app's scope: the menu that asked is gone by then. */
    fun deletePlaylists(ids: List<Long>) {
        if (ids.isEmpty()) return
        confirm((if (ids.size == 1) "Delete this playlist?" else "Delete ${ids.size} playlists?") + " Files and starred songs stay in your library; other streams that no playlist has leave it.", "Delete") {
            ids.forEach { if (nav.top == Route.PlaylistPage(it)) nav.pop() }
            app.scope.launch {
                // Kept whole first, so History (and the Undo here) can put them back.
                val now = System.currentTimeMillis()
                val pins = app.settings.pinned.value
                val gone = dao.playlistsById(ids).map { DeletedPlaylist(now, it, dao.orderedKeys(it.id), pins.indexOf("pl:${it.id}")) }
                app.trash.add(gone)
                dao.deletePlaylists(ids)
                app.settings.setPinned(ids.map { "pl:$it" }, false)
                undoable(if (ids.size == 1) "Playlist deleted" else "${ids.size} playlists deleted") { gone.forEach { restorePlaylist(it) } }
            }
        }
    }

    /** Puts a deleted playlist back: its tracks, its place among the pins, its art and settings (they go by its id). */
    fun restorePlaylist(d: DeletedPlaylist) {
        app.scope.launch {
            if (dao.playlistsById(listOf(d.playlist.id)).isEmpty()) {
                dao.restorePlaylist(d.playlist, d.keys)
                if (d.pinnedAt >= 0) app.settings.pinAt("pl:${d.playlist.id}", d.pinnedAt)
            }
            app.trash.remove(d.at, d.playlist.id)
            offer("${d.playlist.name} is back", "Open") { nav.push(Route.PlaylistPage(d.playlist.id)) }
        }
    }

    suspend fun removeFromPlaylist(id: Long, positions: List<Int>) {
        val keys = dao.playlistTracksOnce(id).map { it.key }
        val left = keys.toMutableList()
        positions.sortedDescending().forEach { if (it < left.size) left.removeAt(it) }
        dao.replaceEntries(id, left)
        undoable(if (positions.size == 1) "Removed from playlist" else "${positions.size} removed from playlist") { app.scope.launch { dao.replaceEntries(id, keys) } }
    }
    /** Deleting asks first (see the root): files in chosen folders have no trash. */
    var trashRequest by mutableStateOf<List<Track>?>(null)
    fun trash(t: List<Track>) { val local = t.map(::localOf).filterNot { it.isOnline }.distinctBy { it.key }; if (local.isNotEmpty()) trashRequest = local }

    fun tag(t: List<Track>) {
        val local = t.map(::localOf).filterNot { it.isOnline }
        if (local.isEmpty()) offer("Streams can't be tagged; downloaded songs can.", "Download") { download(t) } else nav.push(Route.Tagger(local))
    }

    /** Downloads a release (with Playa) as it's found on YouTube Music. */
    private fun getRelease(r: Release) {
        if (app.settings.offlineOnly.value) return offline { getRelease(r) }
        snack("Finding \"${r.title}\" to download…")
        app.scope.launch {
            try {
                val t = app.artists.tracks(r)
                // Numbered, and filed under whose album it is: else it's a heap of songs, and nothing can tell if one is missing.
                val n = app.downloads.add(t) { x -> TagSet(title = x.title, artist = x.artist.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim(), album = r.title, albumArtist = r.artist, date = r.date, track = x.trackNo, trackTotal = t.size) }
                offer(when (n) { 0 -> "Already in Downloads"; 1 -> "Downloading"; else -> "Downloading $n" }, "Show") { section("Downloads") }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: IllegalStateException) { notFound(r)
            } catch (e: Exception) { trouble(e) { getRelease(r) } }
        }
    }

    /** Finds a song that isn't on the phone, by its name and length, then streams or downloads it. */
    fun getSong(title: String, artist: String, album: String, ms: Long, download: Boolean) {
        if (app.settings.offlineOnly.value) return offline { getSong(title, artist, album, ms, download) }
        snack("Finding \"$title\"…")
        app.scope.launch {
            try {
                val t = withContext(Dispatchers.IO) { SongSearch.find(Track.web("", title, artist, ms, null, album)) { q -> Online.search(q, Source.YT_MUSIC) } }?.copy(album = album)
                if (t == null) offer("YouTube Music doesn't have \"$title\" by that name and length.", "Search") { search("$artist $title") }
                else if (download) download(listOf(t)) else start(listOf(t), from = Origin("album", album))
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { trouble(e) { getSong(title, artist, album, ms, download) } }
        }
    }

    /**
     * Downloads what's missing from an album ([which]: only these): its songs as YouTube Music has the
     * album, each else looked for by itself, tagged and filed as the ones that are here.
     */
    fun getMissing(al: Album, gaps: AlbumGaps.Gaps, which: List<app.playa.tagger.ReleaseTrack> = gaps.absent) {
        if (which.isEmpty()) return
        if (app.settings.offlineOnly.value) return offline { getMissing(al, gaps, which) }
        snack(if (which.size == 1) "Finding \"${which[0].tags.title}\"…" else "Finding the ${which.size} missing songs…")
        app.scope.launch {
            try {
                val first = al.tracks.first()
                val got = withContext(Dispatchers.IO) {
                    val whole = runCatching { app.artists.tracks(Release("album:${al.id}", al.name, al.artist, "Album", which[0].tags.date)) }.getOrDefault(emptyList())
                    which.map { g -> g to (whole.firstOrNull { t -> AlbumGaps.same(named(t), g.tags.title) && (g.lengthMs <= 0 || t.durationMs <= 0 || abs(t.durationMs - g.lengthMs) < 20_000) }
                        ?: SongSearch.find(Track.web("", g.tags.title, al.artist, g.lengthMs, null)) { q -> Online.search(q, Source.YT_MUSIC) }) }
                }
                val found = got.mapNotNull { (g, t) -> t?.let { it to g } }.distinctBy { it.first.key }
                val lost = got.filter { it.second == null }.map { it.first.tags.title }
                val by = found.associate { (t, g) -> t.key to g.tags.copy(album = al.name, albumArtist = al.artist) }
                val n = if (found.isEmpty()) 0 else app.downloads.add(found.map { it.first }, beside = first.uri) { by[it.key] }
                when {
                    found.isEmpty() -> offer(if (which.size == 1) "YouTube Music doesn't have \"${which[0].tags.title}\"." else "YouTube Music has none of the missing songs.", "Search") { search("${al.artist} ${which[0].tags.title}") }
                    lost.isEmpty() -> offer(if (n == 0) "Already in Downloads" else if (n == 1) "Downloading" else "Downloading $n", "Show") { section("Downloads") }
                    else -> offer("Downloading $n. Not on YouTube Music: ${lost.take(3).joinToString(", ")}${if (lost.size > 3) " and ${lost.size - 3} more" else ""}.", "Show") { section("Downloads") }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { trouble(e) { getMissing(al, gaps, which) } }
        }
    }
    /** A stream's title without who's on it ("(feat. …)"), as albums list it. */
    private fun named(t: Track) = Names.shown(t).second.replace(Regex("""(?i)\s*[(\[](feat|ft|with)\b[^)\]]*[)\]]"""), "").trim()

    private fun notFound(r: Release) = offer("YouTube Music doesn't have \"${r.title}\" by that name.", "Search") { search("${r.artist} ${r.title}") }

    /**
     * A mix of music you don't have: YouTube Music's radio from a few of your most played (or
     * random) tracks, keeping only artists who aren't in your library.
     */
    fun discoverMix() {
        if (app.settings.offlineOnly.value) return offline { discoverMix() }
        snack("Starting a discovery mix…")
        app.scope.launch {
            try {
                val songs = app.library.library.value.songs
                val mine = songs.mapTo(HashSet()) { Owned.norm(it.artist) }
                val top = dao.mostPlayedOnce(30).map(::localOf).filterNot { it.isOnline }
                val seeds = (top.shuffled().take(3) + songs.shuffled().take(3)).distinctBy { it.key }.take(3)
                val mix = withContext(Dispatchers.IO) {
                    seeds.flatMap { s -> runCatching { Online.mix(s, 40) }.getOrDefault(emptyList()) }
                }.filter { t -> Owned.norm(t.artist.replace(Regex("(?i)\\s*-\\s*topic$"), "")).let { a -> a.isNotEmpty() && mine.none { m -> m == a || (m.length > 3 && (m in a || a in m)) } } }
                    .distinctBy { it.uri }.shuffled()
                if (mix.isEmpty()) return@launch offer("No new artists turned up this time.", "Retry") { discoverMix() }
                start(mix.take(50), from = Origin("discover", "Discover")); snack("Discovery mix: ${minOf(mix.size, 50)} tracks")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { trouble(e) { discoverMix() } }
        }
    }

    /** Hands [query] to Seeker as a search. */
    fun soulseekQuery(query: String) {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(SEEKER).putExtra(Intent.EXTRA_TEXT, query)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (i.resolveActivity(app.packageManager) != null) app.startActivity(i)
        else offer("Seeker isn't installed on this phone.", "Search") { search(query) }
    }

    /**
     * Hands a search to Seeker, the Android Soulseek client, which accepts shared text as a search.
     * Several tracks from one album search for the album; otherwise the first track.
     */
    fun soulseek(t: List<Track>) {
        if (t.isEmpty()) return
        fun clean(s: String?) = s?.takeUnless { it.isBlank() || it == "Unknown artist" }?.replace(Regex("(?i)\\s*-\\s*topic$"), "")
        // Soulseek matches file names, so "(Radio Edit - feat. …)" and "[Official Video]" only get in the way.
        fun bare(s: String) = s.replace(Regex("""\s*[(\[][^)\]]*[)\]]"""), "").replace(Regex("""(?i)\s+(feat|ft)\.?\s.*$"""), "").trim()
        val album = t.mapNotNull { it.album }.distinct().singleOrNull()
        val q = if (t.size > 1 && album != null) listOfNotNull(clean(t.first().artist), bare(album)).joinToString(" ")
            else listOfNotNull(clean(t.first().artist), bare(t.first().title)).joinToString(" ")
        // Seeker only reads a shared search when its screen starts fresh; if it's already open the
        // search is ignored. Clearing its task restarts the screen (its downloads keep running).
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(SEEKER).putExtra(Intent.EXTRA_TEXT, q)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (i.resolveActivity(app.packageManager) != null) app.startActivity(i)
        else offer("Seeker isn't installed on this phone.", "Playa") { downloadInApp(t) }
    }

    companion object { const val SEEKER = "com.companyname.andriodapp1" }
}

val LocalActions = staticCompositionLocalOf<Actions> { error("no actions") }

/** What an action is called on screen. Settings and backups keep the long names, so a choice made before still holds. */
fun brief(action: String) = BRIEF[action] ?: action
private val BRIEF = mapOf("Play next" to "Next", "Add to queue" to "Queue", "Add to playlist" to "+ Playlist", "Add to library" to "+ Library")

/** One stage of a swipe: how far it must go, what it says, what it does. */
class SwipeAction(val label: String, val run: () -> Unit)

/**
 * Apple Music's swipes. Left to right: a short swipe runs [lead][0] (play next), a long one
 * [lead][1] (add to queue). Right to left runs [trail]: the playlists, or in the queue, remove. The label shows on the black behind the row; a tick of
 * haptics marks each stage as it's reached.
 */
@Composable
fun SwipeRow(lead: List<SwipeAction>, trail: SwipeAction?, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val x = remember { Animatable(0f) }
    val d = LocalDensity.current
    val stages = with(d) { listOf(72.dp.toPx(), 170.dp.toPx()) }
    fun stage(v: Float): Int = when {
        v > 0 && lead.isNotEmpty() -> stages.indexOfLast { v > it }.let { if (it >= lead.size) lead.size - 1 else it }
        v < 0 && trail != null -> if (-v > stages[0]) 0 else -1
        else -> -1
    }
    var shown by remember { mutableIntStateOf(-1) }
    Box(Modifier.fillMaxWidth()) {
        val dx = x.value
        if (dx != 0f) {
            val st = stage(dx)
            val action = if (dx > 0) lead.getOrNull(st.coerceAtLeast(0)) else trail
            val live = st >= 0
            Row(Modifier.matchParentSize().background(if (live) (if (dx > 0) P.ink else P.accent) else P.card).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val c = if (live) (if (dx > 0) P.paper else P.onAccent) else P.graphite
                if (dx > 0) Text(action?.label?.uppercase() ?: "", style = Type.kicker.copy(color = c))
                Spacer(Modifier.weight(1f))
                if (dx < 0) Text(action?.label?.uppercase() ?: "", style = Type.kicker.copy(color = c))
            }
        }
        Box(Modifier.offset { IntOffset(x.value.roundToInt(), 0) }.background(LocalGround.current ?: P.paper)
            .pointerInput(lead.size, trail != null) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        val st = stage(x.value)
                        if (st >= 0) { haptic.performHapticFeedback(HapticFeedbackType.Confirm); if (x.value > 0) lead[st].run() else trail?.run() }
                        shown = -1
                        scope.launch { x.animateTo(0f, Motion.standard(120)) }
                    },
                    onDragCancel = { scope.launch { x.animateTo(0f) } },
                ) { change, delta ->
                    var next = x.value + delta
                    if (lead.isEmpty()) next = next.coerceAtMost(0f)
                    if (trail == null) next = next.coerceAtLeast(0f)
                    val st = stage(next) + if (next < 0) 10 else 0
                    if (st != shown) { if (stage(next) >= 0) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); shown = st }
                    scope.launch { x.snapTo(next) }
                    change.consume()
                }
            }) { content() }
    }
}

/** Where a track row sits, which decides what a right-to-left swipe removes it from. */
sealed interface RowPlace {
    data object Library : RowPlace
    data object Search : RowPlace
    /** A shared playlist's song: it follows the site, so it can't be removed here. */
    data object Shared : RowPlace
    /** [pos] is the row's place in the stored playlist when the page is sorted differently. */
    data class InPlaylist(val id: Long, val pos: Int = -1) : RowPlace
    /** A row of the queue: left to right plays it next ([next]), right to left takes it out ([remove]). */
    class InQueue(val remove: () -> Unit, val next: () -> Unit, val suggested: Boolean = false) : RowPlace
}

/** ◇ online only, ◆ on the phone (downloaded), ★ starred. */
fun mark(local: Boolean, starred: Boolean) = when { starred -> "★"; local -> "◆"; else -> "◇" }

/**
 * The ◇ / ◆ / ★ beside a row. A button on tracks (files and streams), albums and your playlists: tap to star or unstar.
 */
@Composable
fun Mark(local: Boolean, starKey: String?, modifier: Modifier = Modifier, canStar: Boolean = local, tint: Color? = null, onStar: (() -> Unit)? = null) {
    val a = LocalActions.current
    val haptic = LocalHapticFeedback.current
    val on = starKey != null && starKey in a.stars
    val canStar = canStar && starKey != null
    Box(modifier.size(width = 34.dp, height = 40.dp)
        .then(if (canStar) Modifier.tap { haptic.performHapticFeedback(if (on) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn); onStar?.invoke() ?: a.toggleStar(starKey!!) } else Modifier),
        contentAlignment = Alignment.Center) {
        Text(mark(local, on), style = Type.name.copy(color = tint ?: if (on) P.accent else P.graphite, fontSize = 15.sp))
    }
}

/**
 * Square pixels lighting one after another around a 3×3 grid with an empty centre: the buffering
 * sign. No circles.
 */
@Composable
fun PixelSpinner(modifier: Modifier = Modifier, color: Color = P.ink) {
    // Read only while drawing, so the sign turning redraws itself and nothing around it.
    val tick0 = produceState(0) { while (true) { kotlinx.coroutines.delay(90); value = (value + 1) % 8 } }
    val ring = remember { listOf(0 to 0, 1 to 0, 2 to 0, 2 to 1, 2 to 2, 1 to 2, 0 to 2, 0 to 1) }
    androidx.compose.foundation.Canvas(modifier) {
        val tick = tick0.value
        val g = size.minDimension / 14f
        val s = (size.minDimension - 2 * g) / 3f
        val ox = (size.width - 3 * s - 2 * g) / 2; val oy = (size.height - 3 * s - 2 * g) / 2
        ring.forEachIndexed { i, (cx, cy) ->
            // The head is bright, two cells behind it fade, the rest stay dim.
            val behind = (tick - i + 8) % 8
            val alpha = when (behind) { 0 -> 1f; 1 -> 0.6f; 2 -> 0.35f; else -> 0.14f }
            drawRect(color.copy(alpha = alpha), androidx.compose.ui.geometry.Offset(ox + cx * (s + g), oy + cy * (s + g)), androidx.compose.ui.geometry.Size(s, s))
        }
    }
}

/** Something under way: the buffering sign and what it's doing, on one line. */
@Composable
fun Loading(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        PixelSpinner(Modifier.size(18.dp), P.accent)
        Text(text, style = Type.meta, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp))
    }
}

/**
 * A track in any list. Tap plays (or toggles while selecting); hold selects.
 * Swipes follow Apple Music: left to right adds, right to left removes.
 */
@UnstableApi
@Composable
fun TrackRow(
    t: Track, list: List<Track>, index: Int, playing: Boolean,
    place: RowPlace = RowPlace.Library, onTap: (() -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
    /** Shown in place of the artwork, as on an album page ("03", "2-03"). */
    number: String? = null,
    /** The line under the title; the artist unless given. Null hides it (an album's own tracks). */
    sub: String? = t.artist,
    /** Plays only this track rather than the whole list (search results). */
    single: Boolean = false,
) {
    val a = LocalActions.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val inPlaylist = (place as? RowPlace.InPlaylist)?.id
    val stored = (place as? RowPlace.InPlaylist)?.pos?.takeIf { it >= 0 } ?: index
    // An online search shows the site's own tracks: a file that looks like one doesn't stand in for it.
    val exact = place == RowPlace.Search
    val local = if (exact) !t.isOnline else a.isLocal(t)
    val saved = local || t.key in a.savedStreams
    val starKey = if (exact) "t:${t.key}" else a.starKey(t)
    val pick = Pick("t:${inPlaylist ?: ""}:$index:${t.key}", t.title, { listOf(t) }, inPlaylist = inPlaylist, position = stored, starKey = starKey, stream = !local, outside = !saved && inPlaylist == null)
    val selected = a.selection.has(pick.id)
    // Apple Music: a short swipe plays it next, a longer one adds it to the end of the queue.
    val short by a.app.settings.swipeShort.collectAsStateWithLifecycle()
    val long by a.app.settings.swipeLong.collectAsStateWithLifecycle()
    fun act(name: String) = if (name == "Add to queue") SwipeAction(brief(name)) { a.enqueue(listOf(t), exact) } else SwipeAction(brief(name)) { a.playNext(listOf(t), exact) }
    val lead = if (place is RowPlace.InQueue) listOf(SwipeAction("Next", place.next))
    else listOfNotNull(act(short), long.takeIf { it != "None" && it != short }?.let(::act))
    // Right to left: in the queue it comes out; anywhere else the playlists open, to add it (or,
    // where it's already in one, take it out), and a stream not on the phone can be downloaded.
    // Files on the phone are never deleted by a swipe; that's in the long-press menu only.
    val trail = if (place is RowPlace.InQueue) SwipeAction("Remove", place.remove)
        else SwipeAction(if (saved) "+ Playlist" else "+ Library") { a.addToPlaylist = listOf(t) }
    // Anywhere a track is listed: in the accent while it's in the queue; inverted (ink ground,
    // paper words) while it's the one playing.
    val own = if (exact) t.key else a.localOf(t).key
    val isPlaying = playing || (a.playingKey != null && (a.playingKey == t.key || a.playingKey == own || a.playingOwn == own))
    val queued = place is RowPlace.InQueue || t.key in a.queueKeys || own in a.queueKeys
    val inverted = isPlaying && !selected
    // Autoplay's suggestions, still waiting: grey.
    val suggestion = (place as? RowPlace.InQueue)?.suggested == true
    val titleColor = when { inverted -> P.paper; suggestion -> P.graphite; queued -> P.accent; else -> P.ink }
    val subColor = when { inverted -> P.paper.copy(alpha = 0.8f); suggestion -> P.graphite.copy(alpha = 0.7f); queued -> P.accent.copy(alpha = 0.75f); else -> P.graphite }
    SwipeRow(lead, trail) {
        Row(
            Modifier.fillMaxWidth()
                .background(when { selected -> P.ink.copy(alpha = 0.12f); inverted -> P.ink; else -> Color.Transparent })
                .dragSelect(pick, if (place is RowPlace.InQueue) "queue" else "page") {
                    if (a.selection.active) a.selection.toggle(pick)
                    else { onTap?.invoke() ?: if (single) a.play(listOf(t), 0, exact) else a.play(list, index, exact); inPlaylist?.let { id -> a.app.scope.launch { a.dao.played(id) } } }
                }.padding(start = EDGE, end = if (trailing != null) 0.dp else EDGE, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (number != null) Box(Modifier.size(width = 46.dp, height = 40.dp), contentAlignment = Alignment.CenterStart) {
                // A track number is part of the interface, so it's in the interface face.
                if (selected) Tick(true) else Text(number, style = Type.body.copy(color = when { inverted -> P.paper; queued -> P.accent; else -> P.graphite }), textAlign = TextAlign.Center, modifier = Modifier.width(46.dp))
            } else Box { Artwork(t.artUri, 46.dp); if (selected) Box(Modifier.size(46.dp).background(Color(0x99000000)), contentAlignment = Alignment.Center) { Tick(true) } }
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp)) {
                // Long names wrap rather than end in "…"; uploads show their artist and song, not the channel.
                val (shArtist, shTitle) = app.playa.data.Names.shown(t)
                Text(shTitle, style = Type.name.copy(color = titleColor), maxLines = 3, overflow = TextOverflow.Ellipsis)
                val sub = if (sub == t.artist) shArtist else sub
                if (sub != null) Text(sub, style = Type.nameSmall.copy(color = subColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Mark(local, starKey, canStar = true, tint = if (inverted) P.paper else if (queued && starKey !in a.stars) subColor else null) { a.toggleStar(t, starKey) }
            Text(if (t.durationMs > 0) fmt(t.durationMs) else "", style = Type.nameSmall.copy(color = subColor), textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 44.dp))
            trailing?.invoke()
        }
    }
}

/**
 * Under a track listed beneath its artist (an album, an artist's page or heading): only who
 * else is on it, or nothing. "Burial & Four Tet" under Burial gives "Four Tet".
 */
fun featuring(artist0: String, main0: String): String? {
    // YouTube's automatic channels are "Name - Topic": that's still the artist.
    val topic = Regex("(?i)\\s*-\\s*topic$")
    val artist = artist0.replace(topic, "").trim(); val main = main0.replace(topic, "").trim()
    if (artist.isBlank() || artist.equals(main, true)) return null
    // "Lowell" isn't "Low" plus someone.
    if (!artist.startsWith(main, true) || artist[main.length].isLetterOrDigit()) return artist
    return artist.substring(main.length).trim()
        .replace(Regex("^(,|&|\\+|(x|and|with|feat\\.?|ft\\.?|featuring)\\s)\\s*", RegexOption.IGNORE_CASE), "")
        .trim().trimStart(',', '&').trim().ifBlank { null }
}

/** A row for albums and playlists, selectable by holding. The mark and runtime sit on the right. */
@Composable
fun GroupRow(pick: Pick, title: String, sub: String, art: Any?, runtimeMs: Long = 0, local: Boolean = true, onOpen: () -> Unit) {
    val a = LocalActions.current
    val haptic = LocalHapticFeedback.current
    val selected = a.selection.has(pick.id)
    Row(
        Modifier.fillMaxWidth().background(if (selected) P.ink.copy(alpha = 0.12f) else Color.Transparent)
            .tapOrHold(onTap = { if (a.selection.active) a.selection.toggle(pick) else onOpen() },
                onHold = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); a.selection.toggle(pick) })
            .padding(horizontal = EDGE, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            if (art != null) Artwork(art, 52.dp) else Box(Modifier.size(52.dp).border(0.5.dp, P.hairline), contentAlignment = Alignment.Center) { Text("≡", style = Type.nameBig.copy(color = P.graphite)) }
            if (selected) Box(Modifier.size(52.dp).background(Color(0x99000000)), contentAlignment = Alignment.Center) { Tick(true) }
        }
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp)) {
            Text(title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Mark(local, pick.starKey)
        Text(if (runtimeMs > 0) fmt(runtimeMs) else "", style = Type.nameSmall, textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 44.dp))
    }
}

/** Sub-heading inside long lists: a letter, a year or a month. */
@Composable
fun ListHeading(text: String, trailing: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().background(P.paper).padding(start = EDGE, end = EDGE, top = if (trailing != null) 6.dp else 14.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = Type.kicker.copy(color = P.graphite), modifier = Modifier.weight(1f))
            trailing?.invoke()
        }
        Rule(modifier = Modifier.padding(top = 4.dp))
    }
}

/** "Added to X", "Already in X", or "Added 3 · skipped 2 duplicates". */
fun addedMessage(total: Int, skipped: Int, name: String): String = when {
    skipped == 0 -> if (total == 1) "Added to $name" else "Added $total to $name"
    skipped == total -> if (total == 1) "Already in $name, skipped" else "All $total already in $name, skipped"
    else -> "Added ${total - skipped} to $name · skipped $skipped duplicate${if (skipped == 1) "" else "s"}"
}

/** Shuffle for a list's page, as an icon. Its songs are what plays it in order, so it has no Play. */
@UnstableApi
@Composable
fun ShuffleButton(tracks: List<Track>, onPlay: () -> Unit = {}) {
    val a = LocalActions.current
    IconBtn(Glyph.Shuffle, "Shuffle", tint = P.accent, enabled = tracks.isNotEmpty()) { onPlay(); a.start(tracks, tracks.indices.random(), shuffled = true) }
}

/** Play, for a page whose songs don't play all of it (an artist). */
@UnstableApi
@Composable
fun PlayAllButton(tracks: List<Track>) {
    val a = LocalActions.current
    IconBtn(Glyph.Play, "Play", tint = P.accent, iconSize = 30.dp, enabled = tracks.isNotEmpty()) { a.start(tracks) }
}

/** "2 h 1 min", "45 min": how long a list plays. */
fun span(ms: Long): String { val m = (ms + 30_000) / 60_000; return if (m < 60) "$m min" else if (m % 60 == 0L) "${m / 60} h" else "${m / 60} h ${m % 60} min" }
fun songs(n: Int) = if (n == 1) "1 song" else "$n songs"

/**
 * Swapping downloads for streams: each file beside the stream found for it, and what happens.
 * Nothing changes until Replace; the files are then deleted (folders chosen with the picker have no trash).
 */
@UnstableApi
@Composable
fun StreamSwapPopup() {
    val a = LocalActions.current
    val list = a.swapping ?: return
    val ok = list.mapNotNull { (f, s) -> s?.let { f to it } }
    Popup({ a.swapping = null }) {
        Text(if (list.size == 1) "SWAP FOR A STREAM" else "SWAP ${list.size} FOR STREAMS", style = Type.kicker)
        Text("The file is deleted; the stream takes its place in playlists, stars, history and the queue. A deleted file can't be brought back, only downloaded again.", style = Type.meta)
        Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
            list.forEach { (f, s) ->
                Text(f.title, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(if (s == null) "No matching stream found: kept as it is" else "→ ${s.artist} – ${s.title} · ${fmt(s.durationMs)} (file ${fmt(f.durationMs)})",
                    style = Type.nameSmall.copy(color = if (s == null) P.accent else P.graphite), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
            }
        }
        PopupButtons {
            LinkText(if (ok.isEmpty()) "Close" else "Cancel", color = P.graphite) { a.swapping = null }
            if (ok.isNotEmpty()) LinkText("Replace") {
                a.swapping = null
                a.app.scope.launch {
                    val n = a.swapToStreams(ok)
                    if (n == ok.size) a.snack(if (n == 1) "Now a stream" else "$n are now streams")
                    else a.offer("${if (ok.size - n == 1) "1 file" else "${ok.size - n} files"} couldn't be deleted from the phone.", "Files") { a.section("Files") }
                }
            }
        }
    }
}

/** Renames a saved stream: its title and artist, kept if it's saved again from a search. */
@Composable
fun RenamePopup() {
    val a = LocalActions.current
    val t = a.renaming ?: return
    var title by remember(t.key) { mutableStateOf(t.title) }
    var artist by remember(t.key) { mutableStateOf(t.artist) }
    val ok = title.isNotBlank()
    fun save() {
        if (!ok) return
        val ti = title.trim(); val ar = artist.trim()
        a.renaming = null
        a.app.scope.launch { a.dao.renameStream(t, ti, ar) }
        a.player.retitle(t.key, ti, ar)
        a.snack("Renamed")
    }
    Popup({ a.renaming = null }) {
        Text("RENAME", style = Type.kicker)
        Field(title, { title = it }, "Title")
        Field(artist, { artist = it }, "Artist", onSubmit = { save() })
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { a.renaming = null }
            LinkText("Save", enabled = ok) { save() }
        }
    }
}
