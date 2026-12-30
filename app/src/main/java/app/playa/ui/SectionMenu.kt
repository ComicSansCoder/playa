package app.playa.ui

import androidx.compose.foundation.border
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp

/**
 * The section menu under the masthead. Tap the title to open it and tap an item; or hold the
 * title, slide down to an item without lifting, and let go to open it.
 */
class SectionMenu(val items: List<String>, private val choose: (String) -> Unit) {
    var open by mutableStateOf(false)
    /** The item under the finger during a hold-and-slide. */
    var hovered by mutableStateOf<String?>(null)
    internal val bounds = mutableMapOf<String, Rect>()
    internal var anchor: LayoutCoordinates? = null

    fun pick(item: String) { open = false; hovered = null; choose(item) }

    internal fun itemAt(local: Offset): String? {
        val a = anchor ?: return null
        if (!a.isAttached) return null
        val root = a.positionInRoot() + local
        return bounds.entries.firstOrNull { it.value.contains(root) }?.key
    }
}

/** The masthead title, which opens [menu]. */
@Composable
fun MenuTitle(menu: SectionMenu, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val haptic = LocalHapticFeedback.current
    Box(modifier.onGloballyPositioned { menu.anchor = it }.pointerInput(menu) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id)
            if (held == null) {
                // A plain tap (released before the hold time, without sliding away).
                if (currentEvent.changes.all { it.changedToUp() }) menu.open = !menu.open
                return@awaitEachGesture
            }
            // Held: open, then follow the finger until it lifts.
            menu.open = true
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            while (true) {
                val ev = awaitPointerEvent()
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                val over = menu.itemAt(c.position)
                if (over != menu.hovered) { if (over != null) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); menu.hovered = over }
                // Check for the lift before consuming: a consumed change never reports changedToUp().
                val lifted = !c.pressed
                // Android took the finger over for its back gesture.
                if (lifted && c.isConsumed) { menu.hovered = null; menu.open = false; break }
                c.consume()
                if (lifted) {
                    menu.hovered?.let(menu::pick)
                    menu.hovered = null
                    break
                }
            }
        }
    }) { content() }
}

/** The open menu, drawn over the page below the masthead. [active] is inverted. */
@Composable
fun SectionMenuPanel(menu: SectionMenu, active: String?, modifier: Modifier = Modifier) {
    if (menu.open) Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { menu.open = false; menu.hovered = null })
    if (menu.open) Box(modifier) {
        Column(Modifier.widthIn(min = 220.dp).background(P.ground).border(1.dp, P.hairline)) {
            menu.items.forEach { item ->
                val on = item == active
                val hover = item == menu.hovered
                Text(item, style = Type.body.copy(color = if (on) P.paper else P.ink),
                    modifier = Modifier.widthIn(min = 220.dp)
                        .onGloballyPositioned { menu.bounds[item] = it.boundsInRoot() }
                        .background(when { hover -> P.accent.copy(alpha = 0.35f); on -> P.ink; else -> Color.Transparent })
                        .tap { menu.pick(item) }.padding(horizontal = 18.dp, vertical = 13.dp))
            }
        }
    }
}
