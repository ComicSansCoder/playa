package app.playa.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.*
import androidx.compose.material.icons.automirrored.sharp.QueueMusic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.offset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.sp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import kotlinx.coroutines.launch

/** Loads (or decodes) the waveform for [t]; null until ready, or if there is none. */
@UnstableApi
@Composable
fun rememberWave(t: Track?): FloatArray? {
    val a = LocalActions.current
    var wave by remember(t?.key) { mutableStateOf<FloatArray?>(null) }
    LaunchedEffect(t?.key) { wave = t?.let { runCatching { a.app.waveforms.get(it) }.getOrNull() } }
    return wave
}

/**
 * SoundCloud-style waveform: thin square bars, played part in the accent, the rest in grey,
 * with a faint mirrored reflection. Tap or drag to seek. Without a waveform it's a flat line.
 */
@Composable
fun Waveform(
    wave: FloatArray?, progress: Float, modifier: Modifier = Modifier, height: Dp = 64.dp,
    bar: Dp = 2.dp, gap: Dp = 1.dp, reflection: Boolean = true, onSeek: ((Float) -> Unit)? = null,
    onScrub: ((Float?) -> Unit)? = null, played: Color = P.accent, unplayedColor: Color = Color(0xFF5A5A58),
) {
    val accent = played
    val grow = remember { Animatable(0f) }
    LaunchedEffect(wave) { grow.snapTo(0f); if (wave != null) grow.animateTo(1f, Motion.enter(600)) }
    var scrub by remember { mutableStateOf<Float?>(null) }
    val gestures = if (onSeek == null) Modifier else Modifier
        .pointerInput(Unit) { detectTapGestures { onSeek((it.x / size.width).coerceIn(0f, 1f)) } }
        .pointerInput(Unit) {
            detectHorizontalDragGestures(
                onDragStart = { scrub = (it.x / size.width).coerceIn(0f, 1f); onScrub?.invoke(scrub) },
                onDragEnd = { scrub?.let(onSeek); scrub = null; onScrub?.invoke(null) },
                onDragCancel = { scrub = null; onScrub?.invoke(null) },
            ) { c, _ -> scrub = (c.position.x / size.width).coerceIn(0f, 1f); onScrub?.invoke(scrub) }
        }
    Canvas(modifier.fillMaxWidth().height(height).then(gestures)) {
        val shown = scrub ?: progress
        val step = (bar + gap).toPx()
        val n = (size.width / step).toInt().coerceAtLeast(1)
        val top = if (reflection) size.height * 0.72f else size.height
        val unplayed = unplayedColor
        for (i in 0 until n) {
            val f = i / n.toFloat()
            val amp = if (wave == null) 0.04f else wave[(f * wave.size).toInt().coerceIn(0, wave.size - 1)] * grow.value
            val h = (amp * top).coerceAtLeast(1.dp.toPx())
            val c = if (f <= shown) accent else unplayed
            val x = i * step
            drawRect(c, Offset(x, top - h), Size(bar.toPx(), h))
            if (reflection) drawRect(c.copy(alpha = 0.28f), Offset(x, top + 1.dp.toPx()), Size(bar.toPx(), (h * 0.38f).coerceAtMost(size.height - top)))
        }
        if (scrub != null) drawRect(Color.White, Offset(shown * size.width, 0f), Size(1.dp.toPx(), size.height))
    }
}

/**
 * Now Playing as a sheet that follows the finger: [pos] is 1 when closed (below the screen) and
 * 0 when open. Dragging moves it directly; letting go settles it by position and speed.
 */
class Sheet(private val scope: kotlinx.coroutines.CoroutineScope) {
    val pos = Animatable(1f)
    var heightPx = 1f
    val isOpen get() = pos.value < 1f
    /** Whether the current drag started from the closed sheet (dragging up) or the open one. */
    var opening = false
    fun begin() { opening = pos.value > 0.5f }
    fun drag(dyPx: Float) { scope.launch { pos.snapTo((pos.value + dyPx / heightPx).coerceIn(0f, 1f)) } }
    fun settle(velocityY: Float) {
        // Easy to dismiss: a flick, or a fifth of the way down. Opening needs a bit more.
        val target = when { velocityY < -500f -> 0f; velocityY > 400f -> 1f; pos.value > 0.2f && pos.value < 0.8f -> if (opening) 0f else 1f; pos.value <= 0.2f -> 0f; else -> 1f }
        scope.launch { pos.animateTo(target, tween(140, 0, Motion.DECELERATE)) }
    }
    fun show() { scope.launch { pos.animateTo(0f, tween(150, 0, Motion.DECELERATE)) } }
    fun hide() { scope.launch { pos.animateTo(1f, tween(120, 0, Motion.DECELERATE)) } }
}

/**
 * The Playing bar: art on the left (tap to pause or play), title and artist beside it, and a
 * grey-black waveform along the bottom. Swipe the art or text sideways to skip, swipe the waveform
 * to seek, tap the text or swipe up for Now Playing. Hidden when nothing is playing.
 */
@UnstableApi
@Composable
fun PlayingBar(ui: PlayerUi, sheet: Sheet) {
    val onOpen = { sheet.show() }
    val a = LocalActions.current
    val t = ui.track ?: return
    val wave = rememberWave(t)
    val d = LocalDensity.current
    val far = with(d) { 64.dp.toPx() }
    val shift = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var seekPreview by remember { mutableStateOf<Long?>(null) }
    val haptic = LocalHapticFeedback.current

    Column(Modifier.fillMaxWidth().background(Color.Black)) {
        Rule()
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 6.dp)
            .pointerInput(Unit) {
                // Sideways on the art or text: next / previous. Up: Now Playing rises with the finger.
                var dx = 0f; var dy = 0f; var axis = 0 // 0 undecided, 1 sideways, 2 up and down
                val vt = androidx.compose.ui.input.pointer.util.VelocityTracker()
                detectDragGestures(
                    onDragStart = { dx = 0f; dy = 0f; axis = 0; vt.resetTracking(); sheet.begin() },
                    onDragEnd = {
                        when (axis) {
                            2 -> sheet.settle(vt.calculateVelocity().y)
                            1 -> { if (dx < -far) { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd); ui.p.seekToNextMediaItem() } else if (dx > far) { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd); ui.p.seekToPreviousMediaItem() } }
                        }
                        scope.launch { shift.animateTo(0f, Motion.standard(220)) }
                    },
                    onDragCancel = { if (axis == 2) sheet.settle(0f); scope.launch { shift.snapTo(0f) } },
                ) { c, drag ->
                    dx += drag.x; dy += drag.y; c.consume()
                    vt.addPosition(c.uptimeMillis, c.position)
                    if (axis == 0) axis = if (kotlin.math.abs(dy) > kotlin.math.abs(dx)) 2 else 1
                    if (axis == 2) sheet.drag(drag.y) else scope.launch { shift.snapTo((dx * 0.5f).coerceIn(-far, far)) }
                }
            }
            .offset { IntOffset(shift.value.roundToInt(), 0) },
            verticalAlignment = Alignment.CenterVertically) {
            // Tap the art to pause or play. Everything else is on the + at the right (a ★ when it's starred).
            Box(Modifier.size(52.dp).tap { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.toggle() }, contentAlignment = Alignment.Center) {
                Artwork(t.artUri, 52.dp)
                if (ui.buffering && t.isOnline) Box(Modifier.size(52.dp).background(Color(0xAA000000)), contentAlignment = Alignment.Center) { PixelSpinner(Modifier.size(30.dp)) }
                else if (!ui.playing) Box(Modifier.size(52.dp).background(Color(0x88000000)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Sharp.Pause, "Paused", Modifier.size(28.dp), tint = Color.White)
                }
            }
            Column(Modifier.weight(1f).tap(onOpen).padding(start = 12.dp)) {
                Text(t.title, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(seekPreview?.let { "${fmt(it)} / ${fmt(ui.durationMs)}" } ?: t.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            PlusButton(trackOptions(a, t, full = false), size = 44.dp, iconSize = 26.dp, starred = a.starred(t))
        }
        // Grey-black waveform, bottom-most. Dragging it seeks back or ahead from where it was.
        var startPos by remember { mutableLongStateOf(0L) }
        var acc by remember { mutableFloatStateOf(0f) }
        Box(Modifier.fillMaxWidth().height(26.dp).pointerInput(Unit) {
            detectHorizontalDragGestures(
                onDragStart = { startPos = ui.positionMs; acc = 0f },
                onDragEnd = { seekPreview?.let { ui.p.seekTo(it) }; seekPreview = null },
                onDragCancel = { seekPreview = null },
            ) { c, delta -> acc += delta; c.consume()
                if (ui.durationMs > 0) seekPreview = (startPos + (acc / size.width) * ui.durationMs).toLong().coerceIn(0, ui.durationMs) }
        }, contentAlignment = Alignment.BottomCenter) {
            val f = seekPreview?.let { if (ui.durationMs > 0) it.toFloat() / ui.durationMs else 0f } ?: ui.fraction
            Waveform(wave, f, height = 22.dp, bar = 1.5.dp, gap = 1.dp, reflection = false, played = Color(0xFFB8B6B0), unplayedColor = Color(0xFF2E2E2D))
        }
    }
}

/**
 * The + menu for the playing track. On the playing bar: add to library (streams), add to a
 * playlist, star (files). In the full player also: play again next, add to queue.
 */
@UnstableApi
private fun trackOptions(a: Actions, t: Track, full: Boolean, sleep: (() -> Unit)? = null): List<Pair<String, () -> Unit>> = buildList {
    val local = a.isLocal(t)
    // The library is what's on the phone: a stream gets there by downloading it.
    if (!local) add("Add to library" to { a.addToLibrary(listOf(t)) })
    add((if (local) "Add to playlist" else "Add to online playlist") to { a.addToPlaylist = listOf(t) })
    if (local || a.streamsInLibrary) { val key = a.starKey(t); add((if (key in a.stars) "Unstar" else "Star") to { a.toggleStar(key) }) }
    if (t.isOnline) add("Copy link" to { a.copyLink(t) })
    if (!local && a.streamsInLibrary) add("Rename" to { a.renaming = t })
    if (full) {
        add("Play again next" to { a.playNext(listOf(t)) })
        add("Add to queue" to { a.enqueue(listOf(t)) })
        sleep?.let { add("Sleep timer" to it) }
    }
}

/** Choices for the sleep timer, and turning it off. */
@UnstableApi
@Composable
private fun SleepPopup(onClose: () -> Unit) {
    val a = LocalActions.current
    val at by a.app.sleep.at.collectAsState()
    var pick by remember { mutableIntStateOf(a.app.sleep.lastMinutes) }
    Popup(onClose) {
        Text("SLEEP", style = Type.kicker)
        MinuteWheel(pick, { pick = it }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LinkText("Start") { a.app.sleep.set(pick); onClose() }
            LinkText("End of track") { a.app.sleep.set(0); onClose() }
            if (at != null) LinkText("Off", color = P.graphite) { a.app.sleep.set(null); onClose() }
        }
    }
}

private val wheelMinutes = (1..10).toList() + (15..180 step 5)

/**
 * A wheel of minutes: drag or fling it and it settles on the number in the middle, which is
 * large; the ones above and below shrink and fade as they turn away. A tick on each number.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MinuteWheel(value: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
    val row = 46.dp
    val start = wheelMinutes.indexOf(value).coerceAtLeast(0)
    val state = rememberLazyListState(start)
    val fling = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(state)
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val rowPx = with(LocalDensity.current) { row.toPx() }
    // The row at the centre: the first visible one, or the next once it's more than half gone.
    val centre by remember { derivedStateOf { (state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > rowPx / 2) 1 else 0).coerceIn(wheelMinutes.indices) } }
    LaunchedEffect(centre) {
        if (wheelMinutes[centre] != value) { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); onChange(wheelMinutes[centre]) }
    }
    Box(modifier.height(row * 5), contentAlignment = Alignment.Center) {
        // The window the chosen number sits in.
        Column(Modifier.fillMaxWidth().height(row)) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(P.accent))
            Spacer(Modifier.weight(1f))
            Box(Modifier.fillMaxWidth().height(1.dp).background(P.accent))
        }
        LazyColumn(Modifier.fillMaxSize(), state = state, flingBehavior = fling, contentPadding = PaddingValues(vertical = row * 2),
            horizontalAlignment = Alignment.CenterHorizontally) {
            itemsIndexed(wheelMinutes) { i, m ->
                val away = remember(i) { derivedStateOf {
                    val info = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == i } ?: return@derivedStateOf 2f
                    val mid = (state.layoutInfo.viewportStartOffset + state.layoutInfo.viewportEndOffset) / 2f
                    ((info.offset + info.size / 2f - mid) / rowPx).coerceIn(-2.5f, 2.5f)
                } }
                val d = kotlin.math.abs(away.value)
                Box(Modifier.height(row).fillMaxWidth().tap { scope.launch { state.animateScrollToItem(i) } }.graphicsLayer {
                    val sc = 1f - 0.22f * d
                    scaleX = sc; scaleY = sc; alpha = (1f - 0.35f * d).coerceAtLeast(0.1f)
                    rotationX = -away.value * 22f
                }, contentAlignment = Alignment.Center) {
                    Text(if (i == centre) "$m min" else "$m", style = Type.nameBig.copy(color = if (i == centre) P.accent else P.ink))
                }
            }
        }
    }
}

/** Time left on the sleep timer ("23:10", or "end of track"); empty when it's off. */
@UnstableApi
@Composable
private fun sleepLeft(): String {
    val a = LocalActions.current
    val at by a.app.sleep.at.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(at) { while (at != null) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) } }
    return when (val t = at) {
        null -> ""
        app.playa.playback.SleepTimer.END_OF_TRACK -> "☾ end of track"
        else -> "☾ " + fmt((t - now).coerceAtLeast(0))
    }
}

@Composable
private fun CtlButton(icon: ImageVector, label: String, size: Dp = 56.dp, iconSize: Dp = 30.dp, tint: Color = Color.White, onClick: () -> Unit) {
    Box(Modifier.size(size).tap(onClick), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(iconSize), tint = tint) }
}

/** Now Playing: edge-to-edge art (or the queue), white controls on black, no circles. */
@UnstableApi
@Composable
fun NowPlaying(ui: PlayerUi, sheet: Sheet) {
    val onClose = { sheet.hide() }
    val a = LocalActions.current
    val haptic = LocalHapticFeedback.current
    fun openArtist(t: Track) {
        // Streams' channels are often "Artist - Topic".
        val artist = a.localOf(t).artist.replace(Regex("(?i)\\s*-\\s*topic$"), "").trim()
        if (artist.isBlank() || artist == "Unknown artist") return a.snack("No artist for this track")
        sheet.hide(); a.nav.stack.clear(); a.nav.push(Route.ArtistPage(artist))
    }
    fun openAlbum(t: Track) {
        val id = a.localOf(t).albumId
        if (a.app.library.library.value.albums.none { it.id == id }) return a.snack("This album isn't on the phone")
        sheet.hide(); a.nav.stack.clear(); a.nav.push(Route.AlbumPage(id))
    }
    val t = ui.track
    val wave = rememberWave(t)
    // What fills the space above the controls: the art, the queue or the lyrics.
    var view by remember { mutableStateOf("art") }
    // Lyrics are looked up only once asked for (and then for each track while they stay wanted).
    var wantLyrics by remember { mutableStateOf(false) }
    val look = rememberLyrics(t, wantLyrics)
    val lyrics = look.lyrics?.takeIf { look.state == LyricsLookup.State.Found }
    LaunchedEffect(look, look.state, wantLyrics) {
        when (look.state) {
            LyricsLookup.State.Found -> if (wantLyrics && view != "queue") view = "lyrics"
            LyricsLookup.State.None -> if (view == "lyrics") view = "art"
            else -> {}
        }
    }
    var scrub by remember { mutableStateOf<Float?>(null) }
    val sleepOn by a.app.settings.sleepTimer.collectAsState()
    var sleepAsk by remember { mutableStateOf(false) }
    if (sleepAsk) SleepPopup { sleepAsk = false }
    // Dragging is handled by the fixed screen behind the sheet (see the root), so the finger's
    // movement isn't measured against something that's moving with it.
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CtlButton(Icons.Sharp.KeyboardArrowDown, "Close", 48.dp, 30.dp, P.ink) { onClose() }
                Text("NOW PLAYING", style = Type.kicker, modifier = Modifier.weight(1f))
                // Grey while looking and when there are none; a tap then says which.
                val grey = look.state == LyricsLookup.State.Loading || look.state == LyricsLookup.State.None
                if (t != null) Text("LYRICS", style = Type.kicker.copy(color = when { view == "lyrics" -> P.accent; grey -> P.graphite.copy(alpha = 0.6f); else -> P.ink }),
                    modifier = Modifier.tap {
                        when (look.state) {
                            LyricsLookup.State.Idle -> wantLyrics = true
                            LyricsLookup.State.Loading -> { wantLyrics = true; a.snack("Searching lyrics…") }
                            LyricsLookup.State.None -> a.snack(if (look.instrumental) "Instrumental: no lyrics" else "Lyrics unavailable")
                            LyricsLookup.State.Found -> if (view == "lyrics") { view = "art"; wantLyrics = false } else { view = "lyrics"; wantLyrics = true }
                        }
                    }.padding(horizontal = 10.dp, vertical = 14.dp))
                CtlButton(if (view == "queue") Icons.Sharp.Image else Icons.AutoMirrored.Sharp.QueueMusic, if (view == "queue") "Show art" else "Show queue", 48.dp, 26.dp,
                    if (view == "queue") P.accent else P.ink) { view = if (view == "queue") "art" else { wantLyrics = false; "queue" } }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    view == "queue" -> QueueList(ui)
                    view == "lyrics" && t != null && lyrics != null -> LyricsView(t, lyrics, ui)
                    else -> Artwork(t?.artUri, null, Modifier.fillMaxWidth().aspectRatio(1f))
                }
            }
            Column(Modifier.padding(horizontal = 18.dp)) {
                Spacer(Modifier.height(12.dp))
                Text(t?.title ?: "", style = Type.nameBig, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        // Tap the artist for their tracks on the phone, the album for its page.
                        Text(t?.artist ?: "", style = Type.name.copy(color = P.accent), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.tap { t?.let { openArtist(it) } })
                        Text(t?.album ?: if (t?.isOnline == true) "streaming" else "", style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.tap { t?.let { openAlbum(it) } })
                    }
                    if (t != null) {
                        // One + for everything: tap for the menu, or hold and slide to an option.
                        PlusButton(trackOptions(a, t, full = true, sleep = if (sleepOn) ({ sleepAsk = true }) else null), starred = a.starred(t))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Waveform(wave, ui.fraction, height = 64.dp, onSeek = { f -> if (ui.durationMs > 0) ui.p.seekTo((f * ui.durationMs).toLong()) }, onScrub = { scrub = it })
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(fmt(scrub?.let { (it * ui.durationMs).toLong() } ?: ui.positionMs), style = Type.nameSmall)
                    Text(sleepLeft(), style = Type.nameSmall.copy(color = P.graphite), modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Text(fmt(ui.durationMs), style = Type.nameSmall)
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CtlButton(Icons.Sharp.Shuffle, "Shuffle", tint = if (ui.shuffle) Color.White else Color(0xFF6A6A68)) { ui.p.shuffleModeEnabled = !ui.shuffle }
                    CtlButton(Icons.Sharp.SkipPrevious, "Previous", 64.dp, 40.dp) { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.p.seekToPrevious() }
                    Box(Modifier.size(80.dp).tap { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.toggle() }, contentAlignment = Alignment.Center) {
                        if (ui.buffering && t?.isOnline == true) PixelSpinner(Modifier.size(46.dp), Color.White)
                        else Icon(if (ui.playing) Icons.Sharp.Pause else Icons.Sharp.PlayArrow, "Play or pause", Modifier.size(56.dp), tint = Color.White)
                    }
                    CtlButton(Icons.Sharp.SkipNext, "Next", 64.dp, 40.dp) { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.p.seekToNext() }
                    CtlButton(if (ui.repeat == Player.REPEAT_MODE_ONE) Icons.Sharp.RepeatOne else Icons.Sharp.Repeat, "Repeat",
                        tint = if (ui.repeat == Player.REPEAT_MODE_OFF) Color(0xFF6A6A68) else Color.White) { ui.cycleRepeat() }
                }
            }
        }
    }
}

/** Where a queue entry at [at] goes to play right after the entry at [cur] (its index once moved). */
fun nextSlot(at: Int, cur: Int) = if (at > cur) cur + 1 else cur

/**
 * The queue, in place of the art. Drag a row by its ≡ handle to move it; swipe right to left to
 * remove; hold to select; tap to play.
 */
@UnstableApi
@Composable
private fun QueueList(ui: PlayerUi) {
    val a = LocalActions.current
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (ui.index - 2).coerceAtLeast(0))
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var dragging by remember { mutableIntStateOf(-1) }
    var offset by remember { mutableFloatStateOf(0f) }
    var rowH by remember { mutableIntStateOf(1) }
    // One copy of the queue for this pass: the list reads it again while measuring, and rows and
    // keys must come from the same copy (a mix arriving mid-frame made them disagree).
    val queue = ui.queue
    // Keys that stay with a track as it moves, so the row being dragged keeps its gesture.
    val rows = remember(queue) { val seen = HashMap<String, Int>(); queue.map { t -> val n = seen.merge(t.key, 1, Int::plus)!!; "${t.key}#$n" to t } }
    val current = ui.index
    LazyColumn(Modifier.fillMaxSize(), state = state) {
        item(key = "queue-head") {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                // Count and length on one line, even beside both buttons.
                Text("${queue.size} · ${fmt(queue.sumOf { it.durationMs })}", style = Type.kicker.copy(color = P.graphite), maxLines = 1, softWrap = false, modifier = Modifier.weight(1f))
                // Everything but the playing track goes, before and after it; Undo puts it all back.
                if (queue.size > 1) LinkText("Clear", color = P.graphite) {
                    val all = ui.p.queueTracks
                    val cur = ui.p.currentMediaItemIndex.coerceIn(0, all.size - 1)
                    val before = all.take(cur); val after = all.drop(cur + 1)
                    if (after.isNotEmpty()) ui.p.removeMediaItems(cur + 1, all.size)
                    if (before.isNotEmpty()) ui.p.removeMediaItems(0, cur)
                    val n = before.size + after.size
                    a.undoable(if (n == 1) "Cleared 1 track" else "Cleared $n tracks") {
                        ui.p.insert(0, before); ui.p.insert(before.size + 1, after)
                    }
                }
                // To a new playlist or an existing one; songs already in it aren't added twice.
                LinkText("Save") { a.addToPlaylist = ui.p.queueTracks.distinctBy { it.key } }
            }
        }
        itemsIndexed(rows, key = { _, r -> r.first }) { i, (_, t) ->
            val index by rememberUpdatedState(i)
            val lifted = i == dragging
            Box(Modifier
                .zIndex(if (lifted) 1f else 0f)
                .graphicsLayer { if (lifted) { translationY = offset; shadowElevation = 0f } }
                .onSizeChanged { rowH = it.height.coerceAtLeast(1) }
                .background(if (lifted) Color(0xFF1A1A1A) else Color.Transparent)) {
                TrackRow(t, queue, i, playing = i == current,
                    place = RowPlace.InQueue(
                        remove = {
                            val at = index
                            if (at < ui.p.mediaItemCount) {
                                ui.p.removeMediaItem(at)
                                a.undoable("Removed from queue") { ui.p.insert(at, listOf(t)) }
                            }
                        },
                        // Already in the queue: a swipe moves it rather than adding it again.
                        next = {
                            val at = index; val cur = ui.p.currentMediaItemIndex
                            if (at < ui.p.mediaItemCount && at != cur) {
                                ui.p.moveMediaItem(at, nextSlot(at, cur))
                                a.snack("Playing next")
                            }
                        },
                    ),
                    onTap = { if (index < ui.p.mediaItemCount) { ui.p.seekTo(index, 0); ui.p.play() } },
                    trailing = {
                        Box(Modifier.size(width = 44.dp, height = 46.dp).pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { dragging = index; offset = 0f; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) },
                                onDragEnd = { dragging = -1; offset = 0f },
                                onDragCancel = { dragging = -1; offset = 0f },
                            ) { c, d ->
                                c.consume()
                                offset += d.y
                                // Past half a row: move the track one place and carry on dragging it.
                                while (offset > rowH / 2f && dragging < ui.p.mediaItemCount - 1) { ui.p.moveMediaItem(dragging, dragging + 1); dragging++; offset -= rowH; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick) }
                                while (offset < -rowH / 2f && dragging > 0) { ui.p.moveMediaItem(dragging, dragging - 1); dragging--; offset += rowH; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick) }
                            }
                        }, contentAlignment = Alignment.Center) {
                            Text("≡", style = Type.nameBig.copy(color = if (lifted) P.accent else P.graphite))
                        }
                    })
            }
        }
    }
}
