package app.playa.ui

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.MusicNote
import androidx.compose.material.icons.sharp.PlayArrow
import androidx.compose.material.icons.sharp.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.changedToUp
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
import app.playa.data.Track
import app.playa.data.Owned
import app.playa.discover.Release
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import app.playa.data.Star
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.transformations
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.playa.online.Online
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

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
    SubcomposeAsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = m,
        filterQuality = if (dither) FilterQuality.None else FilterQuality.Low,
        loading = { Blank() }, error = { Blank() })
}

/** The made-up one-bit picture for a playlist. */
@Composable
fun rememberPlaylistArt(id: Long, name: String): ImageBitmap = remember(id, name) { Dither.generated(id * 31 + name.hashCode()).asImageBitmap() }

@Composable
private fun Blank() = Box(Modifier.fillMaxSize().background(Color(0xFF111111)).border(0.5.dp, P.hairline), contentAlignment = Alignment.Center) {
    Icon(Icons.Sharp.MusicNote, null, tint = P.hairline)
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
    private var group = ""
    fun register(p: Pick, group: String, at: androidx.compose.ui.layout.LayoutCoordinates) { rows[p.id] = Row(p, group, at) }
    fun unregister(id: String) { rows.remove(id) }
    private fun span(r: Row): ClosedFloatingPointRange<Float>? = r.at.takeIf { it.isAttached }?.let { val y = it.positionInWindow().y; y..(y + it.size.height) }

    /** The hold landed on [p]: it toggles, and the drag selects (or unselects) like it. */
    fun beginDrag(p: Pick) {
        before = rows.keys.associateWith { has(it) }
        toggle(p); adding = has(p.id)
        val r = rows[p.id]; group = r?.group ?: ""
        anchorY = r?.let(::span)?.let { (it.start + it.endInclusive) / 2 } ?: 0f
    }
    /** The finger is at window height [y]: rows between it and where the hold began follow it; rows left behind go back. True if anything changed. */
    fun dragTo(y: Float): Boolean {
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
 * passed over ([group] keeps the queue and the page beneath it apart).
 */
@Composable
fun Modifier.dragSelect(pick: Pick, group: String, onTap: () -> Unit): Modifier {
    val sel = LocalActions.current.selection
    val haptic = LocalHapticFeedback.current
    val tap by rememberUpdatedState(onTap)
    val p by rememberUpdatedState(pick)
    var at by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    DisposableEffect(pick.id) { onDispose { sel.unregister(pick.id) } }
    return this.onGloballyPositioned { at = it; sel.register(p, group, it) }.pointerInput(pick.id) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id)
            if (held == null) {
                if (currentEvent.changes.all { it.changedToUp() }) tap()
                return@awaitEachGesture
            }
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            sel.beginDrag(p)
            while (true) {
                val ev = awaitPointerEvent()
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                val lifted = !c.pressed
                at?.takeIf { it.isAttached }?.let { if (sel.dragTo(it.localToWindow(c.position).y)) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
                c.consume()
                if (lifted) break
            }
        }
    }
}

/** What every screen can do; provided once at the root. */
@UnstableApi
class Actions(val app: PlayaApp, val nav: Nav, val snack: (String) -> Unit, val undoable: (String, () -> Unit) -> Unit = { m, _ -> snack(m) }) {
    val selection = Selection()
    var addToPlaylist by mutableStateOf<List<Track>?>(null)
    /** Streams are listed in the library (Settings), so they can be starred and renamed; kept current by the root. */
    var streamsInLibrary by mutableStateOf(false)
    /** A stream being renamed (see the root). */
    var renaming by mutableStateOf<Track?>(null)

    /** Copies a stream's page address. */
    fun copyLink(t: Track) {
        val cm = app.getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText(t.title, t.uri))
        snack("Link copied")
    }

    /** Keys of everything starred; kept current by the root. */
    var stars by mutableStateOf<Set<String>>(emptySet())
    val player get() = app.player
    val dao get() = app.db.dao()

    /** The file on the phone for [t]: itself if it's a file, the matching file if it's a stream you already own. */
    fun localOf(t: Track): Track = if (t.isOnline) app.library.owned(t) ?: t else t
    /** On the phone (downloaded), either as a file or because the same song is. */
    fun isLocal(t: Track) = !localOf(t).isOnline
    fun starKey(t: Track) = "t:${localOf(t).key}"
    fun starred(t: Track) = starKey(t) in stars

    fun play(list: List<Track>, i: Int) = player.playTracks(list, i)
    fun playNext(t: List<Track>) { player.playNext(t); snack(if (t.size == 1) "Playing next" else "${t.size} tracks playing next") }
    fun enqueue(t: List<Track>) { player.enqueue(t); snack(if (t.size == 1) "Added to queue" else "${t.size} tracks added to queue") }

    /** Stars or unstars [keys]; only things on the phone can be starred. */
    fun setStar(keys: List<String>, on: Boolean) {
        if (keys.isEmpty()) return
        app.scope.launch { if (on) dao.star(keys.map { Star(it) }) else dao.unstar(keys) }
    }
    fun toggleStar(key: String) = setStar(listOf(key), key !in stars)

    /**
     * The library is the files on the phone, so adding a stream to it means downloading it:
     * Seeker gets the search. Songs already on the phone say so.
     */
    fun addToLibrary(t: List<Track>) {
        val missing = t.filterNot { isLocal(it) }
        if (missing.isEmpty()) return snack("Already in your library")
        when (app.settings.addVia.value) {
            "Playa", "In-app" -> downloadInApp(missing)
            "Seeker" -> soulseek(missing)
            else -> libraryChoice = missing
        }
    }
    /** Streams waiting for "Playa or Seeker?" (see the root). */
    var libraryChoice by mutableStateOf<List<Track>?>(null)

    /** Takes a stream out of every playlist it's in, which takes it out of the library. Undoable. */
    suspend fun removeStream(t: Track) {
        val ids = dao.playlistsWith(t.key)
        if (ids.isEmpty()) return snack("It isn't in any playlist")
        val before = ids.associateWith { dao.orderedKeys(it) }
        before.forEach { (id, keys) -> dao.replaceEntries(id, keys.filter { it != t.key }) }
        undoable(if (ids.size == 1) "Removed from playlist and library" else "Removed from ${ids.size} playlists and library") {
            app.scope.launch { before.forEach { (id, keys) -> dao.replaceEntries(id, keys) } }
        }
    }

    /** Saves streams as files with NewPipe; progress is in the Downloads section. */
    fun downloadInApp(t: List<Track>) {
        if (app.settings.offlineOnly.value) return snack("Offline only is on")
        val n = app.downloads.add(t.filter { it.isOnline })
        snack(when (n) { 0 -> "Already downloading"; 1 -> "Downloading"; else -> "Downloading $n" })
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

    /** Downloading means asking Soulseek: hands the search to Seeker. */
    fun download(t: List<Track>) = addToLibrary(t)

    fun tag(t: List<Track>) {
        val local = t.map(::localOf).filterNot { it.isOnline }
        if (local.isEmpty()) snack("Only files on the phone can be tagged") else nav.push(Route.Tagger(local))
    }

    /** Plays (or with [download], saves with Playa) a release found by its title on YouTube Music. */
    fun getRelease(r: Release, download: Boolean) {
        if (app.settings.offlineOnly.value) return snack("Offline only is on.")
        snack(if (download) "Finding \"${r.title}\" to download…" else "Finding \"${r.title}\"…")
        app.scope.launch {
            try {
                val t = withContext(Dispatchers.IO) { app.artists.tracksOnline(r) }
                if (t.isEmpty()) return@launch snack("No tracks found for \"${r.title}\"")
                if (download) downloadInApp(t) else player.playTracks(t)
            } catch (e: Exception) { snack(Online.explain(e)) }
        }
    }

    /**
     * A mix of music you don't have: YouTube Music's radio from a few of your most played (or
     * random) tracks, keeping only artists who aren't in your library.
     */
    fun discoverMix() {
        if (app.settings.offlineOnly.value) return snack("Offline only is on")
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
                if (mix.isEmpty()) return@launch snack("No new artists found this time. Try again.")
                player.playTracks(mix.take(50)); snack("Discovery mix: ${minOf(mix.size, 50)} tracks")
            } catch (e: Exception) { snack(Online.explain(e)) }
        }
    }

    /** Hands [query] to Seeker as a search. */
    fun soulseekQuery(query: String) {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(SEEKER).putExtra(Intent.EXTRA_TEXT, query)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (i.resolveActivity(app.packageManager) != null) app.startActivity(i)
        else snack("Seeker isn't installed")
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
        else snack("Seeker isn't installed")
    }

    companion object { const val SEEKER = "com.companyname.andriodapp1" }
}

val LocalActions = staticCompositionLocalOf<Actions> { error("no actions") }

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
            Row(Modifier.matchParentSize().background(if (live) (if (dx > 0) P.ink else P.accent) else Color.Black).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val c = if (live) Color.Black else P.graphite
                if (dx > 0) Text(action?.label?.uppercase() ?: "", style = Type.kicker.copy(color = c))
                Spacer(Modifier.weight(1f))
                if (dx < 0) Text(action?.label?.uppercase() ?: "", style = Type.kicker.copy(color = c))
            }
        }
        Box(Modifier.offset { IntOffset(x.value.roundToInt(), 0) }.background(P.paper)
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
    class InQueue(val remove: () -> Unit, val next: () -> Unit) : RowPlace
}

/** ◇ online only, ◆ on the phone (downloaded), ★ starred. */
fun mark(local: Boolean, starred: Boolean) = when { starred -> "★"; local -> "◆"; else -> "◇" }

/**
 * The ◇ / ◆ / ★ beside a row. On things that are on the phone it's a button: tap to star or unstar.
 */
@Composable
fun Mark(local: Boolean, starKey: String?, modifier: Modifier = Modifier, canStar: Boolean = local) {
    val a = LocalActions.current
    val haptic = LocalHapticFeedback.current
    val on = starKey != null && starKey in a.stars
    val canStar = canStar && starKey != null
    Box(modifier.size(width = 34.dp, height = 40.dp)
        .then(if (canStar) Modifier.tap { haptic.performHapticFeedback(if (on) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn); a.toggleStar(starKey!!) } else Modifier),
        contentAlignment = Alignment.Center) {
        Text(mark(local, on), style = Type.name.copy(color = if (on) P.accent else P.graphite, fontSize = 15.sp))
    }
}

/**
 * Square pixels lighting one after another around a 3×3 grid with an empty centre: the buffering
 * sign. No circles.
 */
@Composable
fun PixelSpinner(modifier: Modifier = Modifier, color: Color = P.ink) {
    val tick by produceState(0) { while (true) { kotlinx.coroutines.delay(90); value = (value + 1) % 8 } }
    val ring = remember { listOf(0 to 0, 1 to 0, 2 to 0, 2 to 1, 2 to 2, 1 to 2, 0 to 2, 0 to 1) }
    androidx.compose.foundation.Canvas(modifier) {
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
    val local = a.isLocal(t)
    // Streams can be starred too while they're listed in the library.
    val starKey = if (local || a.streamsInLibrary) a.starKey(t) else null
    val pick = Pick("t:${inPlaylist ?: ""}:$index:${t.key}", t.title, { listOf(t) }, inPlaylist = inPlaylist, position = stored, starKey = starKey, stream = !local)
    val selected = a.selection.has(pick.id)
    // Apple Music: a short swipe plays it next, a longer one adds it to the end of the queue.
    val lead = if (place is RowPlace.InQueue) listOf(SwipeAction("Play next", place.next))
    else listOf(
        SwipeAction("Play next") { a.playNext(listOf(t)) },
        SwipeAction("Add to queue") { a.enqueue(listOf(t)) },
    )
    // Right to left: in the queue it comes out; anywhere else the playlists open, to add it (or,
    // where it's already in one, take it out), and a stream not on the phone can be downloaded.
    // Files on the phone are never deleted by a swipe; that's in the long-press menu only.
    val trail = if (place is RowPlace.InQueue) SwipeAction("Remove from queue", place.remove)
        else SwipeAction(if (local) "Add to playlist" else "Add to library") { a.addToPlaylist = listOf(t) }
    SwipeRow(lead, trail) {
        Row(
            Modifier.fillMaxWidth()
                .background(if (selected) P.ink.copy(alpha = 0.12f) else Color.Transparent)
                .dragSelect(pick, if (place is RowPlace.InQueue) "queue" else "page") {
                    if (a.selection.active) a.selection.toggle(pick)
                    else { onTap?.invoke() ?: if (single) a.play(listOf(t), 0) else a.play(list, index); inPlaylist?.let { id -> a.app.scope.launch { a.dao.played(id) } } }
                }.padding(start = 18.dp, end = if (trailing != null) 4.dp else 10.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (number != null) Box(Modifier.size(width = 46.dp, height = 40.dp), contentAlignment = Alignment.CenterStart) {
                // A track number is part of the interface, so it's in the interface face.
                Text(if (selected) "✓" else number, style = Type.body.copy(color = if (playing || selected) P.accent else P.graphite), textAlign = TextAlign.Center, modifier = Modifier.width(46.dp))
            } else Box { Artwork(t.artUri, 46.dp); if (selected) Box(Modifier.size(46.dp).background(Color(0x99000000)), contentAlignment = Alignment.Center) { Text("✓", style = Type.action.copy(color = P.ink)) } }
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp)) {
                Text(t.title, style = Type.name.copy(color = if (playing) P.accent else P.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (sub != null) Text(sub, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Mark(local, starKey, canStar = starKey != null)
            Text(if (t.durationMs > 0) fmt(t.durationMs) else "", style = Type.nameSmall, textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 44.dp))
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
            .padding(start = 18.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            if (art != null) Artwork(art, 52.dp) else Box(Modifier.size(52.dp).border(0.5.dp, P.hairline), contentAlignment = Alignment.Center) { Text("≡", style = Type.nameBig.copy(color = P.graphite)) }
            if (selected) Box(Modifier.size(52.dp).background(Color(0x99000000)), contentAlignment = Alignment.Center) { Text("✓", style = Type.action.copy(color = P.ink)) }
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
    Column(Modifier.fillMaxWidth().background(P.paper).padding(start = 18.dp, end = 18.dp, top = if (trailing != null) 6.dp else 14.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = Type.kicker.copy(color = P.graphite), modifier = Modifier.weight(1f))
            trailing?.invoke()
        }
        Rule(modifier = Modifier.padding(top = 4.dp))
    }
}

/**
 * Adding to playlists, opened by a swipe from right to left or by "Add to playlist": the
 * playlists as a row of squares, each marked ✓ when it already holds what's being added. Tap a
 * square to add to it, tap a ✓ one to take it out again. Library playlists hold only songs on the
 * phone, so streams you don't own can go only into online playlists; streams you do own are
 * added as the file. Streams not on the phone also get Playa and Seeker, to download them.
 */
@UnstableApi
@Composable
fun AddToPlaylistPopup() {
    val a = LocalActions.current
    val raw = a.addToPlaylist ?: return
    val tracks = remember(raw) { raw.map(a::localOf).distinctBy { it.key } }
    val keys = remember(tracks) { tracks.map { it.key } }
    val streams = remember(tracks) { tracks.filter { it.isOnline } }
    val needsOnline = streams.isNotEmpty()
    val scope = rememberCoroutineScope()
    val all by a.dao.playlists().collectAsState(null)
    val holding by a.dao.holding(keys).collectAsState(emptyList())
    val held = remember(holding) { holding.associate { it.playlistId to it.n } }
    val sort by a.app.settings.playlistSort.collectAsState()
    val pinned by a.app.settings.pinned.collectAsState()
    val lists = remember(all, sort, pinned, needsOnline) {
        val l = (all ?: emptyList()).filter { !needsOnline || it.online }
        val sorted = when (sort) {
            "Modified" -> l.sortedByDescending { maxOf(it.modifiedAt, it.createdAt) }
            "A–Z" -> l.sortedBy { it.name.lowercase() }
            else -> l.sortedWith(compareByDescending<app.playa.data.PlaylistSummary> { it.playedAt }.thenByDescending { it.modifiedAt })
        }
        sorted.filter { "pl:${it.id}" in pinned } + sorted.filterNot { "pl:${it.id}" in pinned }
    }
    var creating by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val dismiss = { a.addToPlaylist = null }
    Popup(dismiss) {
        Text(when {
            streams.isNotEmpty() && streams.size == tracks.size -> "ADD TO LIBRARY"
            tracks.size == 1 -> "ADD TO PLAYLIST"
            else -> "ADD ${tracks.size} TRACKS"
        }, style = Type.kicker)
        if (tracks.size == 1) {
            Text(tracks[0].title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(tracks[0].artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (needsOnline) Text(if (streams.size == tracks.size) "Into an online playlist, or download it." else "Streams can go only into online playlists.",
            style = Type.meta, modifier = Modifier.padding(top = 4.dp))
        LazyRow(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            item(key = "new") {
                Column(Modifier.width(96.dp).tap { creating = true }) {
                    Box(Modifier.size(96.dp).border(1.dp, P.graphite), contentAlignment = Alignment.Center) { Text("+", style = Type.headline.copy(color = P.accent)) }
                    Text(if (needsOnline) "New online" else "New", style = Type.nameSmall.copy(color = P.ink), maxLines = 2, modifier = Modifier.padding(top = 4.dp))
                }
            }
            items(lists, key = { it.id }) { p ->
                val n = held[p.id] ?: 0
                val full = n >= keys.size
                Column(Modifier.width(96.dp).tap {
                    haptic.performHapticFeedback(if (full) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn)
                    scope.launch {
                        if (full) { a.dao.removeKeys(p.id, keys); a.snack("Removed from ${p.name}") }
                        else a.snack(addedMessage(tracks.size, a.dao.append(p.id, tracks), p.name))
                    }
                }) {
                    Box(Modifier.size(96.dp)) {
                        PlaylistArt("pl:${p.id}", p.name, if (p.online) "online" else "library", Modifier.fillMaxSize())
                        if (n > 0) Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
                            Text(if (full) "✓" else "$n/${keys.size}", style = Type.headline.copy(color = P.accent))
                        }
                        Text(if (p.online) "◇" else "◆", style = Type.body.copy(color = P.ink, fontSize = 12.sp),
                            modifier = Modifier.align(Alignment.TopEnd).background(Color(0xAA000000)).padding(horizontal = 4.dp))
                    }
                    Text(p.name, style = Type.nameSmall.copy(color = if (n > 0) P.accent else P.ink), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (needsOnline) {
                Text("DOWNLOAD", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(end = 6.dp))
                LinkText("Playa") { dismiss(); a.downloadInApp(streams) }
                LinkText("Seeker") { dismiss(); a.soulseek(streams) }
            }
            Spacer(Modifier.weight(1f))
            LinkText("Done", color = P.graphite) { dismiss() }
        }
    }
    if (creating) NamePopup(if (needsOnline) "NEW ONLINE PLAYLIST" else "NEW PLAYLIST", a.app.settings.playlistPrefix.value) { n ->
        creating = false
        if (n != null) scope.launch { val name = a.app.settings.prefixed(n); a.dao.createWith(name, tracks, online = needsOnline); a.snack("Added to $name") }
    }
}

/** Add to library: download in Playa, or search Seeker (Soulseek) for a better copy. */
@UnstableApi
@Composable
fun LibraryChoicePopup() {
    val a = LocalActions.current
    val t = a.libraryChoice ?: return
    val dismiss = { a.libraryChoice = null }
    Popup(dismiss) {
        Text("DOWNLOAD", style = Type.kicker)
        if (t.size == 1) {
            Text(t[0].title, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(t[0].artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else Text("${t.size} tracks", style = Type.name)
        Row(Modifier.padding(top = 6.dp)) {
            LinkText("Playa", Modifier.weight(1f)) { dismiss(); a.downloadInApp(t) }
            LinkText("Seeker", Modifier.weight(1f)) { dismiss(); a.soulseek(t) }
        }
    }
}

/** "Added to X", "Already in X", or "Added 3 · skipped 2 duplicates". */
fun addedMessage(total: Int, skipped: Int, name: String): String = when {
    skipped == 0 -> if (total == 1) "Added to $name" else "Added $total to $name"
    skipped == total -> if (total == 1) "Already in $name, skipped" else "All $total already in $name, skipped"
    else -> "Added ${total - skipped} to $name · skipped $skipped duplicate${if (skipped == 1) "" else "s"}"
}

/** Play and Shuffle as two equal square buttons, centred on the page. */
@UnstableApi
@Composable
fun PlayShuffle(tracks: List<Track>, modifier: Modifier = Modifier, onPlay: () -> Unit = {}) {
    val a = LocalActions.current
    Row(modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        @Composable fun Btn(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, go: () -> Unit) {
            Row(Modifier.weight(1f).border(1.dp, if (tracks.isEmpty()) P.hairline else P.graphite).then(if (tracks.isEmpty()) Modifier else Modifier.tap(go)).padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp), tint = if (tracks.isEmpty()) P.hairline else P.accent)
                Text(label, style = Type.action.copy(color = if (tracks.isEmpty()) P.hairline else P.accent), modifier = Modifier.padding(start = 6.dp))
            }
        }
        Btn("Play", Icons.Sharp.PlayArrow) { onPlay(); a.player.playTracks(tracks) }
        Btn("Shuffle", Icons.Sharp.Shuffle) { onPlay(); a.player.playTracks(tracks, tracks.indices.random(), shuffled = true) }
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
        Row {
            LinkText("Save", enabled = ok) { save() }
            LinkText("Cancel", color = P.graphite) { a.renaming = null }
        }
    }
}
