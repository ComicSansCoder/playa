package app.playa.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Where a row held at [at] and dragged [offset] px from its place belongs, and how far from that place it
 * then is. It takes a neighbour's place once past half of that neighbour, however tall each row is.
 * [height] is null for a row that isn't on screen: the held one goes no further until it is.
 */
internal fun passed(at: Int, offset: Float, count: Int, height: (Int) -> Int?): Pair<Int, Float> {
    var i = at; var o = offset
    while (i < count - 1) { val h = height(i + 1) ?: break; if (o <= h / 2f) break; i++; o -= h }
    if (i == at) while (i > 0) { val h = height(i - 1) ?: break; if (o >= -h / 2f) break; i--; o += h }
    return i to o
}

/** Dragging rows of a lazy list into a new order. Rows are known by their key, which stays with them as they move. */
class Reorder(private val list: LazyListState, private val scope: CoroutineScope) {
    /** The rows' keys in the order showing, the move to make, and what to do once the row is let go. */
    internal var keys: () -> List<String> = { emptyList() }
    internal var move: (Int, Int) -> Unit = { _, _ -> }
    internal var drop: () -> Unit = {}

    /** The row under the finger. */
    var held by mutableStateOf<String?>(null); private set
    /** The row that was let go, sliding into its place. */
    private var landing by mutableStateOf<String?>(null)
    private var offset by mutableFloatStateOf(0f)
    private var slide: Job? = null
    internal var finger = PointerId(-1)
    internal var fingerY = 0f
    internal var box: Rect? = null

    fun lifted(key: String) = key == held || key == landing
    fun shift(key: String) = if (lifted(key)) offset else 0f

    internal fun start(key: String, by: PointerId) { slide?.cancel(); landing = null; offset = 0f; finger = by; box?.let { fingerY = (it.top + it.bottom) / 2 }; held = key }

    internal fun by(dy: Float) {
        val key = held ?: return
        val now = keys(); val at = now.indexOf(key); if (at < 0) return
        val heights = list.layoutInfo.visibleItemsInfo.associate { it.key to it.size }
        val (to, left) = passed(at, offset + dy, now.size) { heights[now[it]] }
        offset = left
        if (to == at) return
        // The list keeps its first row in place by key; if that row is one that moves, the page would jump along.
        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        move(at, to)
    }

    internal fun end() {
        val key = held ?: return
        held = null; landing = key; drop()
        slide = scope.launch { animate(offset, 0f, animationSpec = tween(140)) { v, _ -> offset = v }; landing = null }
    }

    /** While a row is held near the top or bottom edge, the list scrolls under it. */
    internal suspend fun scrollAtEdges(density: Float) {
        var since = -1L; var last = 0L
        while (held != null) {
            val now = withFrameMillis { it }
            val frame = if (last == 0L) 16f else (now - last).toFloat().coerceIn(1f, 50f); last = now
            val b = box ?: continue
            if (!EdgeScroll.inZone(fingerY, b.top, b.bottom, density)) { since = -1L; continue }
            if (since < 0) since = now
            by(list.scrollBy(EdgeScroll.step(fingerY, b.top, b.bottom, now - since, frame, density)))
        }
    }
}

@Composable
fun rememberReorder(list: LazyListState, keys: List<String>, move: (Int, Int) -> Unit, drop: () -> Unit): Reorder {
    val scope = rememberCoroutineScope()
    val r = remember(list) { Reorder(list, scope) }
    val now by rememberUpdatedState(keys); val doMove by rememberUpdatedState(move); val doDrop by rememberUpdatedState(drop)
    remember(r) { r.keys = { now }; r.move = { a, b -> doMove(a, b) }; r.drop = { doDrop() }; r }
    val density = LocalDensity.current.density
    LaunchedEffect(r.held != null) { r.scrollAtEdges(density) }
    return r
}

/**
 * On the list itself: it follows the finger for the held row, whose own place may be off the screen for a
 * moment, and scrolls at its edges.
 */
fun Modifier.reorderArea(r: Reorder): Modifier = onGloballyPositioned { r.box = it.boundsInWindow() }.pointerInput(r) {
    awaitPointerEventScope {
        try {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                if (r.held == null) continue
                val c = e.changes.firstOrNull { it.id == r.finger }
                if (c == null || !c.pressed) { c?.consume(); r.end(); continue }
                r.box?.let { b -> r.fingerY = b.top + c.position.y }
                val dy = c.positionChange().y
                e.changes.forEach { it.consume() }
                r.by(dy)
            }
        } finally { r.end() }
    }
}

/** On a row's ≡: it lifts as soon as it's touched, so neither a scroll nor a long press on the row gets in first. */
fun Modifier.reorderHandle(r: Reorder, key: String, onLift: () -> Unit): Modifier = pointerInput(r, key) {
    awaitEachGesture {
        val down = awaitFirstDown(); down.consume()
        if (r.held == null) { r.start(key, down.id); onLift() }
    }
}

/** In a row: while held it stays drawn, even with its place just off the screen. */
@Composable
fun KeepWhileHeld(r: Reorder, key: String) {
    val pin = LocalPinnableContainer.current
    if (r.held == key) DisposableEffect(pin) { val h = pin?.pin(); onDispose { h?.release() } }
}
