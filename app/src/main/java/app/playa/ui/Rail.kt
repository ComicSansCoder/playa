package app.playa.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Short rail label for a heading: "A", "’24" for 2024, "Dec" for "December 2026". */
fun railLabel(h: String): String = when {
    h.length <= 2 -> h
    h.toIntOrNull() != null -> "’" + h.takeLast(2)
    h == "Year unknown" -> "?"
    h == "Earlier" -> "…"
    else -> h.take(3)
}

/**
 * A long list under sticky sub-headings, with a scroll rail on one edge: touch or drag the
 * rail to jump to a heading, and a large label shows where you'll land.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun <T> IndexedList(
    groups: List<Pair<String, List<T>>>,
    key: (Int, T) -> Any,
    top: (@Composable () -> Unit)? = null,
    /** Tapping a heading (an artist's name) does this. */
    onHeading: ((String) -> Unit)? = null,
    /** Show the heading even when there's only one group (an artist's name over their albums). */
    alwaysHeadings: Boolean = false,
    /** What the rail shows for a heading; headings with the same label share one rail stop (artists by letter). */
    railKey: (String) -> String = ::railLabel,
    /** The fewest stops worth a rail. */
    minStops: Int = 5,
    /** The list's scroll state, for a caller that reacts to scrolling. */
    state: androidx.compose.foundation.lazy.LazyListState = rememberLazyListState(),
    row: @Composable (Int, T) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val headings = groups.size > 1 || (alwaysHeadings && groups.isNotEmpty())
    // Where each heading sits in the LazyColumn.
    val positions = remember(groups, top != null) {
        var i = if (top != null) 1 else 0
        groups.map { (_, items) -> i.also { i += (if (headings) 1 else 0) + items.size } }
    }
    var active by remember { mutableIntStateOf(-1) }
    var railHeight by remember { mutableIntStateOf(1) }
    var fingerY by remember { mutableFloatStateOf(0f) }
    // Rail stops: (label, first group with it).
    val stops = remember(groups) { groups.indices.groupBy { railKey(groups[it].first) }.map { (k, v) -> k to v.first() } }
    val showRail = stops.size >= minStops

    fun jump(y: Float) {
        fingerY = y.coerceIn(0f, railHeight.toFloat())
        val g = ((fingerY / railHeight) * stops.size).toInt().coerceIn(0, stops.size - 1)
        if (g != active) { active = g; haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); scope.launch { state.scrollToItem(positions[stops[g].second]) } }
    }

    // The rail sits on the edge chosen in Settings (right unless changed).
    val left = LocalActions.current.app.settings.railSide.collectAsStateWithLifecycle().value == "Left"
    val rail: @Composable () -> Unit = {
        // In the page's margin; what can be touched is a little wider.
        Box(Modifier.width(24.dp).fillMaxHeight()) {
            Column(Modifier.fillMaxSize().padding(vertical = 6.dp).padding(start = if (left) 0.dp else 9.dp, end = if (left) 9.dp else 0.dp).onSizeChanged { railHeight = it.height.coerceAtLeast(1) }
                .pointerInput(groups) {
                    detectTapGestures(onPress = { o -> jump(o.y); tryAwaitRelease(); active = -1 })
                }
                .pointerInput(groups) {
                    detectVerticalDragGestures(onDragStart = { jump(it.y) }, onDragEnd = { active = -1 }, onDragCancel = { active = -1 }) { c, _ -> jump(c.position.y); c.consume() }
                },
                verticalArrangement = Arrangement.SpaceEvenly, horizontalAlignment = Alignment.CenterHorizontally) {
                // When there are more headings than room, show every nth label; the rail still reaches all of them.
                val step = ((stops.size + 27) / 28).coerceAtLeast(1)
                // They have the page's margin and no more, however large the text is.
                val scale = LocalDensity.current.fontScale.let { if (it > 1.2f) 1.2f / it else 1f }
                stops.forEachIndexed { i, (h, _) ->
                    if (i % step == 0) Text(h, style = Type.meta.copy(fontSize = 11.sp * scale, lineHeight = 15.sp * scale, color = if (i == active) P.accent else P.graphite),
                        textAlign = TextAlign.Center, maxLines = 1)
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state = state) {
            if (top != null) item(key = "top") { top() }
            var offset = 0
            groups.forEach { (head, items) ->
                val start = offset
                if (headings) stickyHeader(key = "h:$head") { if (onHeading != null) Box(Modifier.tap { onHeading(head) }) { ListHeading(head) } else ListHeading(head) }
                itemsIndexed(items, key = { i, t -> key(start + i, t) }) { i, t -> row(start + i, t) }
                offset += items.size
            }
        }
        if (showRail) Box(Modifier.align(if (left) Alignment.CenterStart else Alignment.CenterEnd)) { rail() }
    // The landing label: a large square beside the finger.
    if (active >= 0 && showRail) {
        val d = LocalDensity.current
        run {
            Box(Modifier.align(if (left) Alignment.TopStart else Alignment.TopEnd)
                .offset { IntOffset((if (left) 1 else -1) * with(d) { 40.dp.roundToPx() }, (fingerY - with(d) { 36.dp.toPx() }).roundToInt().coerceAtLeast(0)) }
                .size(72.dp).background(P.card).border(1.dp, P.accent), contentAlignment = Alignment.Center) {
                val label = stops[active].first.let { if (it.startsWith("’")) groups[stops[active].second].first else it }
                Text(label, style = Type.headline.copy(color = P.accent, fontSize = if (label.length > 2) 18.sp else 34.sp), textAlign = TextAlign.Center)
            }
        }
    }
}
}
