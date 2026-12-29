package app.playa.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Long enough for a rail: more than three screens' worth of rows. */
private fun LazyListState.long() = layoutInfo.visibleItemsInfo.size.let { v -> v > 0 && layoutInfo.totalItemsCount > v * 3 }

/** The rail's squares: the mini player's buffering sign is 30 dp, three cells and two gaps of a 14th each. */
private class RailGrid(height: Float, density: androidx.compose.ui.unit.Density) {
    val g = with(density) { 30.dp.toPx() } / 14f
    val cell = (with(density) { 30.dp.toPx() } - 2 * g) / 3f
    val step = cell + g
    val top = with(density) { 8.dp.toPx() }
    val n = ((height - 2 * top) / step).toInt().coerceAtLeast(8)
}

/** How far down the page is, 0 at the top and 1 at the end. */
private fun LazyListState.progress(): Float {
    val info = layoutInfo
    val total = info.totalItemsCount; val shown = info.visibleItemsInfo.size
    if (shown == 0 || total == 0) return 0f
    if (!canScrollForward) return 1f
    val first = info.visibleItemsInfo.first()
    val within = if (first.size > 0) (-first.offset).toFloat() / first.size else 0f
    return ((firstVisibleItemIndex + within) / (total - shown).coerceAtLeast(1)).coerceIn(0f, 1f)
}

/**
 * A scroll rail for long pages, in the buffering sign's square pixels (the mini player's size), in
 * a strip as wide as the library's letter rail on the side chosen for it. The snake grows down
 * from the top to where the page is: three squares at the top, the whole rail at the end, its
 * head (the lowest square) brightest. Drag it up or down and its head follows the finger. It waits
 * for a vertical drag, so a back swipe from the edge passes through. Short pages don't get one.
 */
@Composable
fun Modifier.snakeRail(state: LazyListState): Modifier {
    val left = LocalActions.current.app.settings.railSide.collectAsStateWithLifecycle().value == "Left"
    val accent = P.accent
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    // Once a page is long it keeps its strip, so the rows don't reflow back and forth.
    var long by remember(state) { mutableStateOf(false) }
    if (!long && state.long()) long = true
    val active = state.isScrollInProgress || dragging
    val glow by animateFloatAsState(if (active) 1f else 0f, tween(if (active) 120 else 900), label = "rail")
    val strip = 26.dp
    return this.drawWithContent {
        drawContent()
        if (!long) return@drawWithContent
        val r = RailGrid(size.height, this)
        val w = strip.toPx()
        val x = if (left) (w - r.cell) / 2 else size.width - w + (w - r.cell) / 2
        val len = 3 + ((r.n - 3) * state.progress()).roundToInt()
        for (k in 0 until len) {
            val a = (if (k == len - 1) 1f else 0.9f) * (0.85f + 0.15f * glow)
            drawRect(accent.copy(alpha = a), Offset(x, r.top + k * r.step), Size(r.cell, r.cell))
        }
    }.pointerInput(state, left, long) {
        if (!long) return@pointerInput
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val w = strip.toPx()
            val onRail = if (left) down.position.x < w else down.position.x > size.width - w
            if (!onRail) return@awaitEachGesture
            // Wait for a clearly vertical drag; anything sideways (the back gesture) is left alone.
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                val c = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (!c.pressed || c.isConsumed) return@awaitEachGesture
                val d = c.position - down.position
                if (kotlin.math.abs(d.x) > slop) return@awaitEachGesture
                if (kotlin.math.abs(d.y) > slop) { c.consume(); break }
            }
            dragging = true
            var last = -1
            // The head follows the finger: three squares down is the top of the page, the rail's end its end.
            fun jump(y: Float) {
                val r = RailGrid(size.height.toFloat(), this)
                val total = state.layoutInfo.totalItemsCount; val shown = state.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
                val frac = ((y - r.top - 2.5f * r.step) / ((r.n - 3) * r.step)).coerceIn(0f, 1f)
                val to = if (frac >= 1f) total - 1 else (frac * (total - shown)).roundToInt()
                if (to != last) { last = to; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); scope.launch { state.scrollToItem(to) } }
            }
            try {
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                    c.consume()
                    jump(c.position.y)   // the lift counts too: it's where the finger ended up
                    if (!c.pressed) break
                }
            } finally { dragging = false }
        }
    }.then(if (long) Modifier.padding(start = if (left) strip else 0.dp, end = if (left) 0.dp else strip) else Modifier)
}
