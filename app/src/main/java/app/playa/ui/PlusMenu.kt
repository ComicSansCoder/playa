package app.playa.ui

import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Add
import androidx.compose.material.icons.sharp.MoreVert
import androidx.compose.foundation.border
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/**
 * The + button. Tap: the menu opens and stays until an option is tapped (or you tap outside).
 * Hold: the menu opens; slide to an option and let go to choose it, without lifting in between.
 * [starred]: the track is starred, so the button is a ★ (same menu).
 */
@Composable
fun PlusButton(items: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier, size: Dp = 48.dp, iconSize: Dp = 28.dp, tint: Color = P.ink, starred: Boolean = false,
               /** Shown in place of the + (◇: a stream that's in the library). */
               sign: String? = null) {
    HoldMenu(items, modifier.size(size)) { open ->
        if (starred) Text("★", style = Type.body.copy(color = P.accent, fontSize = (iconSize.value * 0.85f).sp), modifier = Modifier.alpha(if (open) 0.6f else 1f))
        else if (sign != null) Text(sign, style = Type.body.copy(color = if (open) P.accent else tint, fontSize = (iconSize.value * 0.85f).sp))
        else Icon(Icons.Sharp.Add, "Add and more", Modifier.size(iconSize), tint = if (open) P.accent else tint)
    }
}

/** The ⋮ button with [items] behind it, tap or hold-and-slide. */
@Composable
fun MoreButton(items: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier, tint: Color = P.ink) {
    HoldMenu(items, modifier.size(48.dp)) { open -> Icon(Icons.Sharp.MoreVert, "Options", tint = if (open) P.accent else tint) }
}

/** A button that looks like [LinkText] and opens [items]: tap, or hold and slide. */
@Composable
fun MenuButton(text: String, items: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier, color: Color = P.accent, active: String? = null, enabled: Boolean = true, width: Dp? = null) {
    if (!enabled) { LinkText(text, modifier, color, enabled = false) {}; return }
    HoldMenu(items, modifier.padding(vertical = 4.dp), active = active) { open ->
        Box(Modifier.then(if (width != null) Modifier.width(width) else Modifier).heightIn(min = CONTROL).border(1.dp, if (open || color == P.accent) P.accent else P.hairline).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            Text(text, style = Type.action.copy(color = if (open) P.accent else color), maxLines = 1)
        }
    }
}

/**
 * Anything that opens a menu. Tap: the menu opens and stays until an option is tapped (or you tap
 * outside). Hold: it opens at once; slide to an option and let go to choose it. [active] is shown
 * inverted (the current choice).
 */
@Composable
fun HoldMenu(items: List<Pair<String, () -> Unit>>, modifier: Modifier = Modifier, active: String? = null, /** Lined up with the button's left edge rather than its right. */ start: Boolean = false, content: @Composable (open: Boolean) -> Unit) {
    val haptic = LocalHapticFeedback.current
    val edge = with(androidx.compose.ui.platform.LocalDensity.current) { EDGE.roundToPx() }
    var open by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf<String?>(null) }
    val bounds = remember { mutableMapOf<String, Rect>() }
    var anchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val current by rememberUpdatedState(items)
    fun itemAt(local: Offset): String? {
        val a = anchor?.takeIf { it.isAttached } ?: return null
        val p = a.positionOnScreen() + local
        return bounds.entries.firstOrNull { it.value.contains(p) }?.key
    }
    fun pick(label: String) { open = false; hovered = null; current.firstOrNull { it.first == label }?.second?.invoke() }

    Box(modifier.onGloballyPositioned { anchor = it }.semantics(mergeDescendants = true) { role = Role.Button; onClick { open = true; true } }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id)
            if (held == null) {
                if (currentEvent.changes.all { it.changedToUp() }) { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); open = !open }
                return@awaitEachGesture
            }
            open = true
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            while (true) {
                val ev = awaitPointerEvent()
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                val over = itemAt(c.position)
                if (over != hovered) { if (over != null) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); hovered = over }
                val lifted = !c.pressed
                c.consume()
                if (lifted) {
                    // Let go on an option: choose it. Anywhere else: the menu stays open to tap.
                    hovered?.let { haptic.performHapticFeedback(HapticFeedbackType.Confirm); pick(it) }
                    hovered = null
                    break
                }
            }
        }
    }, contentAlignment = Alignment.Center) {
        content(open)
        if (open) Popup(popupPositionProvider = remember(start, edge) { AboveOrBelow(start, edge) }, onDismissRequest = { open = false; hovered = null }, properties = PopupProperties(focusable = true)) {
            Column(Modifier.widthIn(min = 200.dp).nightLight().background(MenuGrey).verticalScroll(rememberScrollState())) {
                items.forEach { (label, _) ->
                    val on = label == active
                    // "✓ Starred": something that's on, with the same tick as a setting.
                    Row(Modifier.widthIn(min = 200.dp)
                        .onGloballyPositioned { val p = it.positionOnScreen(); bounds[label] = Rect(p.x, p.y, p.x + it.size.width, p.y + it.size.height) }
                        .background(when { label == hovered -> P.accent.copy(alpha = 0.35f); on -> P.ink; else -> Color.Transparent })
                        .tap { pick(label) }.padding(horizontal = 18.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(label.removePrefix("✓ "), style = Type.body.copy(color = if (on) P.paper else P.ink))
                        if (label.startsWith("✓ ")) Tick(true, Modifier.padding(start = 14.dp))
                    }
                }
            }
        }
    }
}


/** Right-aligned with the button (or left); below it if there's room, else above (as on the playing bar). */
private class AboveOrBelow(val start: Boolean, /** The page's margin: a menu keeps it too. */ val edge: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (if (start) anchorBounds.left else anchorBounds.right - popupContentSize.width).coerceIn(0, (windowSize.width - popupContentSize.width - edge).coerceAtLeast(0))
        val below = anchorBounds.bottom
        val y = if (below + popupContentSize.height <= windowSize.height) below else (anchorBounds.top - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}

/** The gear of Quick settings: a ring with eight square teeth and a dot, drawn so it's sharp at any size. */
@Composable
fun Gear(modifier: Modifier = Modifier, tint: Color = P.ink) = androidx.compose.foundation.Canvas(modifier.size(24.dp)) {
    val u = size.minDimension / 24f
    val mid = androidx.compose.ui.geometry.Offset(size.width / 2, size.height / 2)
    repeat(8) { i ->
        rotate(i * 45f, mid) { drawRect(tint, androidx.compose.ui.geometry.Offset(mid.x - 1.5f * u, mid.y - 11f * u), androidx.compose.ui.geometry.Size(3f * u, 4f * u)) }
    }
    drawCircle(tint, 7.2f * u, mid, style = androidx.compose.ui.graphics.drawscope.Stroke(1.9f * u))
    drawCircle(tint, 2f * u, mid)
}

/**
 * The order of a page's songs as one quiet word and an arrow: tap (or hold and slide) for the others;
 * choosing the one that's on turns it round.
 */
@Composable
fun SortButton(sort: String, down: Boolean, options: List<String>, modifier: Modifier = Modifier, onSort: (String) -> Unit, onFlip: () -> Unit) {
    HoldMenu(options.map { o -> o to { if (o == sort) onFlip() else onSort(o) } }, modifier, active = sort, start = true) { open ->
        Text("$sort ${if (down) "↓" else "↑"}", style = Type.action.copy(color = if (open) P.accent else P.ink), maxLines = 1, modifier = Modifier.padding(vertical = 11.dp).padding(end = 12.dp))
    }
}
