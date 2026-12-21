package app.playa.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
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

/**
 * A scroll rail for long pages, in the buffering sign's square pixels: a column of dim squares
 * along the edge (the side chosen for the A–Z rail) and a snake of lit ones where the page is,
 * its head bright in the direction of travel. It lights up while the page moves; touch or drag
 * it to jump. Short pages don't get one.
 */
@Composable
fun Modifier.snakeRail(state: LazyListState): Modifier {
    val left = LocalActions.current.app.settings.railSide.collectAsState().value == "Left"
    val accent = P.accent; val dim = P.graphite
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    val active = state.isScrollInProgress || dragging
    val glow by animateFloatAsState(if (active) 1f else 0f, tween(if (active) 120 else 900), label = "rail")
    return this.drawWithContent {
        drawContent()
        if (!state.long()) return@drawWithContent
        val info = state.layoutInfo
        val total = info.totalItemsCount; val shown = info.visibleItemsInfo.size
        val cell = 4.dp.toPx(); val step = cell + 2.dp.toPx()
        val top = 8.dp.toPx(); val n = ((size.height - 16.dp.toPx()) / step).toInt().coerceAtLeast(8)
        val x = if (left) 4.dp.toPx() else size.width - 4.dp.toPx() - cell
        val first = info.visibleItemsInfo.first()
        val within = if (first.size > 0) (-first.offset).toFloat() / first.size else 0f
        val frac = ((state.firstVisibleItemIndex + within) / (total - shown).coerceAtLeast(1)).coerceIn(0f, 1f)
        val len = (n * shown / total).coerceIn(4, n / 3)
        val start = ((n - len) * frac).roundToInt()
        val forward = state.lastScrolledForward
        for (i in 0 until n) {
            val k = i - start
            val a = if (k in 0 until len) {
                // The head leads (bottom when going down), the tail fades behind it.
                val fromHead = if (forward) len - 1 - k else k
                (if (fromHead == 0) 1f else if (fromHead == 1) 0.7f else 0.45f) * (0.45f + 0.55f * glow)
            } else 0.08f + 0.1f * glow
            drawRect((if (k in 0 until len) accent else dim).copy(alpha = a), Offset(x, top + i * step), Size(cell, cell))
        }
    }.pointerInput(state, left) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val edge = 18.dp.toPx()
            val onRail = if (left) down.position.x < edge else down.position.x > size.width - edge
            if (!onRail || !state.long()) return@awaitEachGesture
            down.consume(); dragging = true
            var last = -1
            fun jump(y: Float) {
                val total = state.layoutInfo.totalItemsCount
                val to = ((y / size.height).coerceIn(0f, 1f) * (total - 1)).roundToInt()
                if (to != last) { last = to; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); scope.launch { state.scrollToItem(to) } }
            }
            jump(down.position.y)
            try {
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                    c.consume()
                    if (!c.pressed) break
                    jump(c.position.y)
                }
            } finally { dragging = false }
        }
    }
}
