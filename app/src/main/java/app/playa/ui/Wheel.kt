package app.playa.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * A wheel of numbers: drag or fling it and it settles on the one in the middle, which is large;
 * the ones above and below shrink and fade as they turn away. A tick on each.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun NumberWheel(options: List<Int>, value: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier,
                label: (Int) -> String = { it.toString() }, chosen: (Int) -> String = label) {
    val row = 46.dp
    val start = options.indexOf(value).takeIf { it >= 0 } ?: options.indices.minBy { kotlin.math.abs(options[it] - value) }
    val state = rememberLazyListState(start)
    val fling = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(state)
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val rowPx = with(LocalDensity.current) { row.toPx() }
    val centre by remember { derivedStateOf { (state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > rowPx / 2) 1 else 0).coerceIn(options.indices) } }
    LaunchedEffect(centre) {
        if (options[centre] != value) { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); onChange(options[centre]) }
    }
    Box(modifier.height(row * 5), contentAlignment = Alignment.Center) {
        Column(Modifier.fillMaxWidth().height(row)) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(P.accent))
            Spacer(Modifier.weight(1f))
            Box(Modifier.fillMaxWidth().height(1.dp).background(P.accent))
        }
        LazyColumn(Modifier.fillMaxSize(), state = state, flingBehavior = fling, contentPadding = PaddingValues(vertical = row * 2),
            horizontalAlignment = Alignment.CenterHorizontally) {
            itemsIndexed(options) { i, m ->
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
                    Text(if (i == centre) chosen(m) else label(m), style = Type.nameBig.copy(color = if (i == centre) P.accent else P.ink))
                }
            }
        }
    }
}

/**
 * A setting on one line whose value is picked on a wheel: tap the value, turn the wheel, Done.
 */
@Composable
fun WheelSetting(label: String, value: Int, options: List<Int>, show: (Int) -> String, onSet: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.body, modifier = Modifier.weight(1f))
        MenuLikeButton(show(value)) { open = true }
    }
    if (open) {
        var pick by remember { mutableIntStateOf(value) }
        Popup({ open = false }) {
            Text(label.uppercase(), style = Type.kicker)
            NumberWheel(options, pick, { pick = it }, Modifier.fillMaxWidth().padding(vertical = 8.dp), label = show)
            PopupButtons {
                LinkText("Cancel", color = P.graphite) { open = false }
                LinkText("Set") { onSet(pick); open = false }
            }
        }
    }
}

/** Looks like the other value buttons in Settings (a bordered box), but just taps. */
@Composable
fun MenuLikeButton(text: String, onClick: () -> Unit) {
    LinkText("$text ▾", color = P.ink, onClick = onClick)
}

/** "22:30" for minutes after midnight. */
fun clock(m: Int) = "%02d:%02d".format(m / 60, m % 60)
