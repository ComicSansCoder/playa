package app.playa.ui

import androidx.compose.animation.core.animateDecay
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.ui.draw.clipToBounds
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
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
    LaunchedEffect(t?.key) { if (t != null) a.app.waveforms.follow(t) { wave = it } }
    return wave
}

/** A song's waveform across the width: thin square bars, the part that's been played in [played]. Without one it's a flat line. */
@Composable
fun Waveform(wave: FloatArray?, progress: Float, modifier: Modifier = Modifier, height: Dp, bar: Dp, gap: Dp, played: Color, unplayed: Color) {
    val grow = rememberGrowth(wave)
    Canvas(modifier.fillMaxWidth().height(height)) {
        val step = (bar + gap).toPx()
        val n = (size.width / step).toInt().coerceAtLeast(1)
        for (i in 0 until n) {
            val f = i / n.toFloat()
            val h = (barHeight(wave, f, 1f / n, grow.value) * size.height).coerceAtLeast(1.dp.toPx())
            drawRect(if (f <= progress) played else unplayed, Offset(i * step, size.height - h), Size(bar.toPx(), h))
        }
    }
}

/** How tall the bar at [f] (0 to 1) of the song is: the middle of what the bar covers, [w] of the song. */
private fun barHeight(wave: FloatArray?, f: Float, w: Float, grown: Float): Float {
    if (wave == null) return 0.04f
    val from = (f * wave.size).toInt().coerceIn(0, wave.size - 1); val to = ((f + w) * wave.size).toInt().coerceIn(from + 1, wave.size)
    var sum = 0f; for (i in from until to) sum += wave[i]
    return sum / (to - from) * grown
}

/** Bars rise when a waveform arrives. */
@Composable
private fun rememberGrowth(wave: FloatArray?): Animatable<Float, androidx.compose.animation.core.AnimationVector1D> {
    val grow = remember { Animatable(0f) }
    // Once: a song still being read fills in without starting over.
    LaunchedEffect(wave == null) { grow.snapTo(0f); if (wave != null) grow.animateTo(1f, Motion.enter(600)) }
    return grow
}

/** How much of a song is across the screen: the same for every song, so they all move at one speed. */
private const val WAVE_MS = 90_000f

/**
 * Now Playing's waveform, as SoundCloud has it: the song slides past a line that stays in the middle,
 * played on its left, to come on its right; a minute and a half is in sight. Drag it to seek (what's
 * under the line plays when it's let go), flick it to go far, or tap a place to go there. Moved by
 * hand it sounds like a record (see [app.playa.playback.Scratch]), if that's on.
 */
@UnstableApi
@Composable
private fun SlidingWave(ui: PlayerUi, wave: FloatArray?, height: Dp, onScrub: (Float?) -> Unit) {
    val a = LocalActions.current
    val grow = rememberGrowth(wave)
    val scope = rememberCoroutineScope()
    var width by remember { mutableIntStateOf(1) }
    val perMs = width / WAVE_MS
    val points = app.playa.playback.Waveforms.points(ui.durationMs)
    val step = app.playa.playback.Waveforms.POINT_MS * perMs
    // How far the song has slid, in whole pixels: it's drawn again only when that changes.
    var slid by remember { mutableIntStateOf(0) }
    val place = remember(ui.track?.key) { Glide(ui.positionMs.toFloat()) }
    var held by remember { mutableStateOf(false) }
    val scratch = a.app.scratch
    // By hand, up to just before the end: a flick that ran off it would start the next song.
    val length by rememberUpdatedState((ui.durationMs - 1_500f).coerceAtLeast(0f))
    fun go(ms: Float) {
        if (length <= 0) return
        val to = ms.coerceIn(0f, length)
        place.jump(to); place.heard(to, System.nanoTime()); ui.p.seekTo(to.toLong())
    }
    LaunchedEffect(place, ui.positionMs) { if (!held) place.heard(ui.positionMs.toFloat(), System.nanoTime()) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(place, ui.playing && !ui.buffering, if (ui.playing) 0L else ui.positionMs, held, perMs) {
        if (held) return@LaunchedEffect
        val runs = ui.playing && !ui.buffering
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            place.resume(System.nanoTime())
            while (true) {
                val far = place.step(System.nanoTime(), runs)
                slid = (place.at * perMs).roundToInt()
                // A jump is glided over frame by frame; ordinary playing moves a dozen pixels a second.
                if (far) withFrameNanos { } else if (runs) kotlinx.coroutines.delay(40) else break
            }
        }
    }
    // Gone from the screen in the middle of it: the record is let go.
    DisposableEffect(place) { onDispose { if (scratch.on) { scratch.stop(); ui.p.hush(false) } } }
    val played = P.accent; val coming = P.off; val line = P.ink
    Canvas(Modifier.fillMaxWidth().height(height).clipToBounds().onSizeChanged { width = it.width.coerceAtLeast(1) }
        .pointerInput(place, perMs) {
            val decay = androidx.compose.animation.splineBasedDecay<Float>(this)
            var roll: kotlinx.coroutines.Job? = null
            var at = 0f
            fun moved() { slid = (at * perMs).roundToInt(); scratch.move(at); onScrub(if (length > 0) at / length else 0f) }
            fun letGo() { go(at); scratch.stop(); ui.p.hush(false); held = false; onScrub(null) }
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // A finger on a rolling record stops it where it is.
                val rolling = roll?.isActive == true
                roll?.cancel(); roll = null
                val t = ui.track
                val canHear = !rolling && t != null && a.app.settings.scratch.value && scratch.ready(t, slid / perMs)
                val vt = androidx.compose.ui.input.pointer.util.VelocityTracker()
                vt.addPosition(down.uptimeMillis, down.position)
                val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { c, _ -> c.consume() }
                if (drag == null) {
                    if (canHear) scratch.stop()
                    if (rolling) letGo()
                    // A tap: to the place under the finger.
                    else if (currentEvent.changes.all { !it.pressed && !it.isConsumed }) go((slid + down.position.x - size.width / 2f) / perMs)
                    return@awaitEachGesture
                }
                if (!rolling) {
                    held = true; at = slid / perMs
                    if (canHear && t != null && scratch.start(t)) ui.p.hush(true)
                }
                val ok = horizontalDrag(drag.id) { c -> val dx = c.position.x - c.previousPosition.x; vt.addPosition(c.uptimeMillis, c.position); c.consume(); at = (at - dx / perMs).coerceIn(0f, length); moved() }
                val v = if (ok) vt.calculateVelocity().x else 0f
                if (kotlin.math.abs(v) < 350f) letGo()
                else roll = scope.launch {
                    var last = 0f
                    try {
                        androidx.compose.animation.core.AnimationState(0f, v).animateDecay(decay) { val d = value - last; last = value; at = (at - d / perMs).coerceIn(0f, length); moved(); if (at <= 0f || at >= length) cancelAnimation() }
                        letGo()
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                }
            }
        }) {
        val mid = (size.width / 2).roundToInt().toFloat()
        val top = size.height * 0.72f
        val bar = (step * 0.66f).coerceAtLeast(1f)
        val first = ((slid - mid) / step).toInt().coerceAtLeast(0)
        val last = ((slid + size.width - mid) / step).toInt().coerceAtMost(points - 1)
        for (i in first..last) {
            val x = mid + i * step - slid
            val h = (barHeight(wave, i / points.toFloat(), 0f, grow.value) * top).coerceAtLeast(1.dp.toPx())
            val c = if (x < mid) played else coming
            drawRect(c, Offset(x, top - h), Size(bar, h))
            drawRect(c.copy(alpha = 0.28f), Offset(x, top + 1.dp.toPx()), Size(bar, (h * 0.38f).coerceAtMost(size.height - top)))
        }
        drawRect(line, Offset(mid, 0f), Size(1.dp.toPx(), size.height))
    }
}

/**
 * Where a song is between the player's reports, which come a few times a second and a little
 * unevenly: it runs on by the clock, leans towards what's reported, and glides to a new place.
 */
class Glide(var at: Float) {
    private var told = at
    private var toldAt = 0L
    private var last = 0L
    /** The player says it's at [ms]. */
    fun heard(ms: Float, now: Long) { told = ms; toldAt = now }
    fun jump(ms: Float) { at = ms }
    fun resume(now: Long) { last = now; if (toldAt == 0L) toldAt = now }
    /** Moves on to [now]; true while it's still gliding somewhere else. */
    fun step(now: Long, playing: Boolean): Boolean {
        val dt = (now - last) / 1e6f; last = now
        val goal = if (playing) told + ((now - toldAt) / 1e6f).coerceIn(0f, 1_000f) else told
        if (playing) at += dt
        val off = goal - at
        if (kotlin.math.abs(off) > 1_500f) { at += off * 0.22f; return true }
        if (!playing) { at = goal; return false }
        at += off * 0.06f
        return false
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

    Column(Modifier.fillMaxWidth().background(P.card)) {
        Rule()
        Row(Modifier.fillMaxWidth().padding(start = EDGE, end = 8.dp, top = 8.dp, bottom = 6.dp)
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
            // Tap the art to pause or play; hold it to peek at what's next. Everything else is on the
            // + at the right (a ★ when it's starred).
            // Holding the art opens the peek; sliding onto a track and letting go plays it (like a
            // tab switcher), letting go anywhere else just closes it.
            val peek = remember { PeekState() }
            if (peek.open) QueuePeek(ui, peek)
            var artAt by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
            Box(Modifier.size(52.dp).onGloballyPositioned { artAt = it }.pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val held = awaitLongPressOrCancellation(down.id)
                    if (held == null) {
                        if (currentEvent.changes.all { it.changedToUp() } && currentEvent.changes.none { it.isConsumed }) {
                            haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.toggle()
                        }
                        return@awaitEachGesture
                    }
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    peek.open = true; peek.hovered = -1
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        // Android took the finger over for its back gesture: nothing was chosen.
                        if (!c.pressed && c.isConsumed) { peek.open = false; peek.hovered = -1; break }
                        c.consume()
                        val at = artAt?.takeIf { it.isAttached }?.let { it.positionOnScreen() + c.position }
                        val over = at?.let { p -> peek.rows.entries.firstOrNull { it.value.contains(p) }?.key } ?: -1
                        if (over != peek.hovered) { if (over >= 0) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); peek.hovered = over }
                        if (!c.pressed) {
                            val pick = peek.hovered
                            peek.open = false; peek.hovered = -1
                            if (pick >= 0 && pick < ui.p.mediaItemCount) { haptic.performHapticFeedback(HapticFeedbackType.Confirm); ui.p.seekTo(pick, 0); ui.p.play() }
                            break
                        }
                    }
                }
            }, contentAlignment = Alignment.Center) {
                Artwork(t.artUri, 52.dp)
                if (ui.buffering && t.isOnline) Box(Modifier.size(52.dp).background(Color(0xAA000000)), contentAlignment = Alignment.Center) { PixelSpinner(Modifier.size(30.dp)) }
                else if (!ui.playing) Box(Modifier.size(52.dp).background(Color(0x88000000)), contentAlignment = Alignment.Center) {
                    Icon(Glyph.Play, "Play", Modifier.size(32.dp), tint = Color.White)
                }
            }
            Column(Modifier.weight(1f).tap(onOpen).padding(start = 12.dp)) {
                // Too long for the bar: it scrolls slowly instead of ending in "…".
                Text(app.playa.data.Names.shown(t).second, style = Type.name, maxLines = 1, modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 2000, velocity = 24.dp))
                Text(seekPreview?.let { "${fmt(it)} / ${fmt(ui.durationMs)}" } ?: app.playa.data.Names.shown(t).first, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            PlusButton({ songMenu(a, t) }, size = 44.dp, iconSize = 26.dp, starred = a.starred(t), sign = librarySign(a, t))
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
            Waveform(wave, f, height = 22.dp, bar = 1.5.dp, gap = 1.dp, played = P.graphite, unplayed = P.hairline)
        }
    }
}

/** The queue peek: open while the art is held; which queue entry the finger is over; where each row is on screen. */
class PeekState {
    var open by mutableStateOf(false)
    var hovered by mutableIntStateOf(-1)
    val rows = HashMap<Int, androidx.compose.ui.geometry.Rect>()
}

/** While the playing bar's art is held: the next few tracks, over the screen just above the bar. */
@UnstableApi
@Composable
private fun QueuePeek(ui: PlayerUi, peek: PeekState) {
    val first = ui.index + 1
    val next = ui.queue.drop(first).take(6)
    val d = LocalDensity.current
    androidx.compose.ui.window.Popup(alignment = Alignment.BottomStart, offset = IntOffset(0, -with(d) { 96.dp.roundToPx() })) {
        Column(Modifier.nightLight().padding(horizontal = 10.dp).fillMaxWidth().background(P.card).border(0.5.dp, P.accent).padding(vertical = 10.dp)) {
            Text(if (next.isEmpty()) "NOTHING NEXT" else "UP NEXT · SLIDE TO A TRACK TO PLAY IT", style = Type.kicker.copy(color = P.accent, fontSize = 11.sp), modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
            next.forEachIndexed { k, t ->
                val q = first + k
                val on = peek.hovered == q
                DisposableEffect(q) { onDispose { peek.rows.remove(q) } }
                Row(Modifier.fillMaxWidth().onGloballyPositioned { c -> val p = c.positionOnScreen(); peek.rows[q] = androidx.compose.ui.geometry.Rect(p.x, p.y, p.x + c.size.width, p.y + c.size.height) }
                    .background(if (on) P.accent else Color.Transparent).padding(horizontal = 14.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(t.artUri, 36.dp)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(t.title, style = Type.name.copy(color = if (on) P.onAccent else P.accent), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.artist, style = Type.nameSmall.copy(color = if (on) P.onAccent else P.graphite), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(fmt(t.durationMs).takeIf { t.durationMs > 0 } ?: "", style = Type.nameSmall.copy(color = if (on) P.onAccent else P.graphite))
                }
            }
            val more = ui.queue.size - ui.index - 1 - next.size
            if (more > 0) Text("and $more more", style = Type.meta, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
        }
    }
}

/** ◇ for a stream that's already in the library, where the button would otherwise be a +. */
@UnstableApi
private fun librarySign(a: Actions, t: Track) = if (t.key in a.savedStreams && !a.isLocal(t)) "◇" else null

/** Choices for the sleep timer, and turning it off. */
@UnstableApi
@Composable
fun SleepPopup(onClose: () -> Unit) {
    val a = LocalActions.current
    val at by a.app.sleep.at.collectAsStateWithLifecycle()
    var pick by remember { mutableIntStateOf(a.app.sleep.lastMinutes) }
    Popup(onClose) {
        Text("SLEEP", style = Type.kicker)
        MinuteWheel(pick, { pick = it }, Modifier.fillMaxWidth().padding(vertical = 8.dp))
        PopupButtons {
            if (at != null) LinkText("Off", color = P.graphite) { a.app.sleep.set(null); onClose() } else LinkText("Cancel", color = P.graphite) { onClose() }
            LinkText("Start") { a.app.sleep.set(pick); onClose() }
        }
    }
}

/** 0: the end of the track. */
private val wheelMinutes = listOf(0) + (1..10) + (15..180 step 5)

@Composable
private fun MinuteWheel(value: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier) =
    NumberWheel(wheelMinutes, value, onChange, modifier, label = { if (it == 0) "End of track" else "$it" }, chosen = { if (it == 0) "End of track" else "$it min" })

/** Time left on the sleep timer ("23:10", or "end of track"); empty when it's off. */
@UnstableApi
@Composable
private fun sleepLeft(): String {
    val a = LocalActions.current
    val at by a.app.sleep.at.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(at) { while (at != null) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) } }
    return when (val t = at) {
        null -> ""
        app.playa.playback.SleepTimer.END_OF_TRACK -> "☾ end of track"
        else -> "☾ " + fmt((t - now).coerceAtLeast(0))
    }
}

@Composable
private fun CtlButton(icon: ImageVector, label: String, size: Dp = 56.dp, iconSize: Dp = 30.dp, tint: Color = P.ink, onClick: () -> Unit) {
    Box(Modifier.size(size).tap(onClick), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(iconSize), tint = tint) }
}

/** A word among the icons at the top. */
@Composable
private fun WordButton(word: String, tint: Color, onClick: () -> Unit) {
    Box(Modifier.height(48.dp).tap(onClick).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) { Text(word, style = Type.action.copy(color = tint, fontSize = 17.sp), maxLines = 1) }
}

/** Now Playing: edge-to-edge art (or the queue), white controls on black, no circles. */
@UnstableApi
@Composable
fun NowPlaying(ui: PlayerUi, sheet: Sheet) {
    val onClose = { sheet.hide() }
    val a = LocalActions.current
    val haptic = LocalHapticFeedback.current
    fun leave(open: () -> Unit) { if (a.nav.leads(open)) sheet.hide() }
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
    // A long YouTube stream's description and chapters.
    val about = hasAbout(t, ui.durationMs)
    LaunchedEffect(about) { if (!about && view == "about") view = "art" }
    var scrub by remember { mutableStateOf<Float?>(null) }
    val sleepOn by a.app.settings.sleepTimer.collectAsStateWithLifecycle()
    var sleepAsk by remember { mutableStateOf(false) }
    if (sleepAsk) SleepPopup { sleepAsk = false }
    // Dragging is handled by the fixed screen behind the sheet (see the root), so the finger's
    // movement isn't measured against something that's moving with it.
    // Its own ground (black, or paper in light mode), not the page's: Settings is a shade lighter.
    Box(Modifier.fillMaxSize().background(P.ground)) {
      CompositionLocalProvider(LocalGround provides P.ground) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CtlButton(Glyph.Down, "Close", 48.dp, 30.dp, P.ink) { onClose() }
                Spacer(Modifier.weight(1f))
                if (about) CtlButton(Glyph.Info, "Description and chapters", 48.dp, 26.dp, if (view == "about") P.accent else P.ink) { view = if (view == "about") "art" else { wantLyrics = false; "about" } }
                // Grey while looking and when there are none; a tap then says which.
                val grey = look.state == LyricsLookup.State.Loading || look.state == LyricsLookup.State.None
                if (t != null) WordButton("Lyrics", when { view == "lyrics" -> P.accent; grey -> P.off; else -> P.ink }) {
                    when (look.state) {
                        LyricsLookup.State.Idle -> wantLyrics = true
                        LyricsLookup.State.Loading -> { wantLyrics = true; a.snack("Looking for the lyrics…") }
                        LyricsLookup.State.None -> if (look.instrumental) a.snack("This one is an instrumental.") else if (a.app.settings.offlineOnly.value) a.offline { look.again(); wantLyrics = true }
                            else a.offer("LRCLIB has no lyrics for this song yet.", "Web") { a.web("${app.playa.data.Names.shown(t).let { (x, y) -> "$x $y" }} lyrics") }
                        LyricsLookup.State.Found -> if (view == "lyrics") { view = "art"; wantLyrics = false } else { view = "lyrics"; wantLyrics = true }
                    }
                }
                CtlButton(if (view == "queue") Glyph.Picture else Glyph.Queue, if (view == "queue") "Show art" else "Queue", 48.dp, 26.dp,
                    if (view == "queue") P.accent else P.ink) { view = if (view == "queue") "art" else { wantLyrics = false; "queue" } }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    view == "queue" -> Column(Modifier.fillMaxSize()) { QueueHead(ui) { leave { a.open(it) } }; Box(Modifier.weight(1f)) { QueueList(ui) } }
                    view == "lyrics" && t != null && lyrics != null -> LyricsView(t, lyrics, ui)
                    view == "about" && about && t != null -> AboutView(t, ui)
                    else -> SwipeCover(ui)
                }
            }
            Column(Modifier.padding(horizontal = 18.dp)) {
                Spacer(Modifier.height(12.dp))
                // Tap the title for the track and its album.
                Text(t?.let { app.playa.data.Names.shown(it).second } ?: "", style = Type.nameBig, maxLines = 4, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.tap { t?.let { leave { a.nav.push(Route.TrackInfo(it)) } } })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        // Tap the artist for their tracks on the phone, the album for its page.
                        Text(t?.let { app.playa.data.Names.shown(it).first } ?: "", style = Type.name.copy(color = P.accent), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.tap { t?.let { leave { a.openArtist(it) } } })
                        Text(t?.album ?: if (t?.isOnline == true) "streaming" else "", style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.tap { t?.let { leave { a.openAlbum(it) } } })
                    }
                    if (t != null) {
                        // One + for everything: tap for the menu, or hold and slide to an option.
                        PlusButton(modifier = Modifier.offset(x = 10.dp), menu = { songMenu(a, t, playing = true, sleep = if (sleepOn) ({ sleepAsk = true }) else null, go = { leave(it) }) }, starred = a.starred(t), sign = librarySign(a, t))
                    }
                }
                Spacer(Modifier.height(10.dp))
                SlidingWave(ui, wave, 64.dp) { scrub = it }
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(fmtPos(scrub?.let { (it * ui.durationMs).toLong() } ?: ui.positionMs), style = Type.nameSmall)
                    Text(sleepLeft(), style = Type.nameSmall.copy(color = P.graphite), modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Text(fmt(ui.durationMs), style = Type.nameSmall)
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    CtlButton(Glyph.Shuffle, "Shuffle", tint = if (ui.shuffle) P.ink else P.off) { ui.p.shuffleModeEnabled = !ui.shuffle }
                    CtlButton(Glyph.Previous, "Previous", 64.dp, 40.dp) { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.p.seekToPrevious() }
                    Box(Modifier.size(80.dp).tap { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.toggle() }, contentAlignment = Alignment.Center) {
                        if (ui.buffering && t?.isOnline == true) PixelSpinner(Modifier.size(46.dp), P.ink)
                        else Icon(if (ui.playing) Glyph.Pause else Glyph.Play, "Play or pause", Modifier.size(56.dp), tint = P.ink)
                    }
                    CtlButton(Glyph.Skip, "Next", 64.dp, 40.dp) { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); ui.p.seekToNext() }
                    CtlButton(if (ui.repeat == Player.REPEAT_MODE_ONE) Glyph.RepeatOne else Glyph.Repeat, "Repeat",
                        tint = if (ui.repeat == Player.REPEAT_MODE_OFF) P.off else P.ink) { ui.cycleRepeat() }
                }
            }
        }
      }
    }
}

/**
 * The end of the queue: a line with ∞ while autoplay is on, ○ while it's off. Tap it to switch.
 * While autoplay is choosing, it says so under the line.
 */
@UnstableApi
@Composable
private fun AutoplayLine() {
    val a = LocalActions.current
    val on by a.app.settings.autoplay.collectAsStateWithLifecycle()
    val busy by a.app.autoplay.busy.collectAsStateWithLifecycle()
    val note by a.app.autoplay.note.collectAsStateWithLifecycle()
    val haptic = LocalHapticFeedback.current
    val c = if (on) P.accent else P.hairline
    Column(Modifier.fillMaxWidth().tap {
        haptic.performHapticFeedback(if (on) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn)
        a.app.settings.setAutoplay(!on); a.snack(if (on) "Autoplay off" else "Autoplay on")
    }.padding(horizontal = 18.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).height(1.dp).background(c))
            Text(if (on) "∞" else "○", style = Type.headline.copy(color = if (on) P.accent else P.graphite), modifier = Modifier.padding(horizontal = 14.dp))
            Box(Modifier.weight(1f).height(1.dp).background(c))
        }
        if (on && busy) Row(Modifier.align(Alignment.CenterHorizontally).padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            PixelSpinner(Modifier.size(16.dp), P.accent)
            Text("Finding more…", style = Type.meta, modifier = Modifier.padding(start = 8.dp))
        } else if (on && note != null) Text(note!!, style = Type.meta, modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 6.dp))
    }
}

/** Where a queue entry at [at] goes to play right after the entry at [cur] (its index once moved). */
fun nextSlot(at: Int, cur: Int) = if (at > cur) cur + 1 else cur

/**
 * Over the queue, wherever it's scrolled: where it came from (tap it to go there), and that autoplay
 * has taken it further; how much there is; Clear and Save.
 */
@UnstableApi
@Composable
private fun QueueHead(ui: PlayerUi, open: (app.playa.playback.VlcPlayer.Origin) -> Unit) {
    val a = LocalActions.current
    val origin by ui.p.origin.collectAsStateWithLifecycle()
    val extended by ui.p.extended.collectAsStateWithLifecycle()
    val queue = ui.queue
    Column(Modifier.fillMaxWidth().padding(horizontal = EDGE)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(origin?.takeIf { it.key != "file" && it.key != "album" && it.key != "discover" }?.let { o -> Modifier.tap { open(o) } } ?: Modifier) {
                    Text(origin?.name?.ifEmpty { "Playlist" } ?: "Queued by hand", style = Type.name.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (extended) Text(" + autoplay", style = Type.name.copy(color = P.accent), maxLines = 1, softWrap = false)
                }
                Text("${songs(queue.size)} · ${span(queue.sumOf { it.durationMs })}", style = Type.nameSmall, maxLines = 1)
            }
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
        Rule()
    }
}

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
    // Past half a row: the track moves one place and the drag carries on with it.
    fun settle() {
        while (offset > rowH / 2f && dragging in 0 until ui.p.mediaItemCount - 1) { ui.p.moveMediaItem(dragging, dragging + 1); dragging++; offset -= rowH; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick) }
        while (offset < -rowH / 2f && dragging > 0) { ui.p.moveMediaItem(dragging, dragging - 1); dragging--; offset += rowH; haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick) }
    }
    // Where the finger is, and the list's edges, for scrolling while a row is held near the top or bottom.
    var fingerY by remember { mutableFloatStateOf(0f) }
    var box by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val density = LocalDensity.current.density
    val held = dragging >= 0
    LaunchedEffect(held) {
        if (!held) return@LaunchedEffect
        var since = -1L; var last = 0L
        while (dragging >= 0) {
            val now = withFrameMillis { it }
            val frame = if (last == 0L) 16f else (now - last).toFloat().coerceIn(1f, 50f); last = now
            val b = box ?: continue
            if (!EdgeScroll.inZone(fingerY, b.top, b.bottom, density)) { since = -1L; continue }
            if (since < 0) since = now
            val used = state.scrollBy(EdgeScroll.step(fingerY, b.top, b.bottom, now - since, frame, density))
            // The list moved under the held row: it follows the finger, and moves place as it passes others.
            offset += used
            settle()
        }
    }
    val suggested by a.app.autoplay.added.collectAsStateWithLifecycle()
    // Where the suggestions start: the run of autoplay's tracks at the end, after the one playing.
    val split = run { var s = rows.size; while (s - 1 > current && rows[s - 1].second.key in suggested) s--; s }
    val queueRow: @Composable (Int, Track, Boolean) -> Unit = { i, t, auto ->
            val index by rememberUpdatedState(i)
            val lifted = i == dragging
            Box(Modifier
                .zIndex(if (lifted) 1f else 0f)
                .graphicsLayer { if (lifted) { translationY = offset; shadowElevation = 0f } }
                .onSizeChanged { rowH = it.height.coerceAtLeast(1) }
                .background(if (lifted) P.lifted else Color.Transparent)) {
                TrackRow(t, queue, i, playing = i == current,
                    place = RowPlace.InQueue(suggested = auto,
                        remove = {
                            val at = index
                            if (at < ui.p.mediaItemCount) {
                                ui.p.removeMediaItem(at); if (auto) a.app.autoplay.removed(t)
                                a.undoable("Removed from queue") { ui.p.insert(at, listOf(t)) }
                            }
                        },
                        // Already in the queue: a swipe moves it rather than adding it again.
                        next = {
                            val at = index; val cur = ui.p.currentMediaItemIndex
                            if (at < ui.p.mediaItemCount && at != cur) {
                                ui.p.moveMediaItem(at, nextSlot(at, cur))
                                a.snack("Plays next")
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
                                settle()
                            }
                        }, contentAlignment = Alignment.Center) {
                            Text("≡", style = Type.nameBig.copy(color = when { lifted -> P.accent; i == current -> P.paper; auto -> P.graphite.copy(alpha = 0.6f); else -> P.accent.copy(alpha = 0.6f) }))
                        }
                    })
            }
    }
    LaunchedEffect(Unit) { if (a.app.settings.autoplay.value) a.tip("autoplay", "At the end of the queue, ∞ adds more songs by itself. Tap it to stop.") }
    // The rows leave the rail its margin: their handles would be under the finger there.
    val railLeft = a.app.settings.railSide.collectAsStateWithLifecycle().value == "Left"
    LazyColumn(Modifier.fillMaxSize().snakeRail(state).padding(start = if (railLeft) EDGE else 0.dp, end = if (railLeft) 0.dp else EDGE)
        .onGloballyPositioned { box = it.boundsInWindow() }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    ev.changes.firstOrNull()?.let { c -> box?.let { b -> fingerY = b.top + c.position.y } }
                }
            }
        }, state = state) {
        // Autoplay's suggestions wait at the end, grey, under the ∞ line (which turns autoplay on and off).
        itemsIndexed(rows.subList(0, split), key = { _, r -> r.first }) { i, (_, t) -> queueRow(i, t, false) }
        item(key = "autoplay-line") { AutoplayLine() }
        itemsIndexed(rows.subList(split, rows.size), key = { _, r -> r.first }) { j, (_, t) -> queueRow(split + j, t, true) }
    }
}


/**
 * The cover in Now Playing: drag it sideways for the next or previous song. Down closes Now Playing
 * (the root sees to that), and wins unless the finger clearly goes sideways: a thumb's swipe down
 * starts with a little of both.
 */
@UnstableApi
@Composable
private fun SwipeCover(ui: PlayerUi) {
    val shift = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val far = with(LocalDensity.current) { 90.dp.toPx() }
    Artwork(ui.track?.artUri, null, Modifier.fillMaxWidth().aspectRatio(1f).offset { IntOffset(shift.value.roundToInt(), 0) }
        .pointerInput(Unit) {
            fun home() { scope.launch { shift.animateTo(0f, Motion.standard(220)) } }
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val slop = viewConfiguration.touchSlop
                var off = 0f
                // Undecided: nothing is taken, so the swipe down behind this can have it.
                while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (c.isConsumed || !c.pressed) return@awaitEachGesture
                    val d = c.position - down.position
                    when (swipeOf(d.x, d.y, slop)) { true -> { c.consume(); off = d.x; break }; false -> return@awaitEachGesture; null -> {} }
                }
                var ticked = false
                var lifted = false
                while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    val to = c.position.x - down.position.x - off
                    c.consume()
                    if (!c.pressed) { lifted = true; break }
                    if (!ticked && kotlin.math.abs(to) > far) { ticked = true; haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) }
                    scope.launch { shift.snapTo(to) }
                }
                if (lifted) { if (shift.value < -far) ui.p.seekToNextMediaItem() else if (shift.value > far) ui.p.seekToPreviousMediaItem() }
                home()
            }
        })
}

/** Whether a swipe that has gone [dx], [dy] is sideways (true) or up or down (false); null while it's too short to say. */
fun swipeOf(dx: Float, dy: Float, slop: Float): Boolean? {
    val x = kotlin.math.abs(dx); val y = kotlin.math.abs(dy)
    // Past the slop downwards the swipe behind has begun: it isn't taken back from it.
    return when { y > slop -> false; x > slop * 1.5f && x > y * 1.5f -> true; else -> null }
}
