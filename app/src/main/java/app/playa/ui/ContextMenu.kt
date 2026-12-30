package app.playa.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** An icon in a menu: done at once, with one tap. [on]: it's so already (starred, pinned, on the phone). */
class Quick(val label: String, val icon: ImageVector, val on: Boolean = false, val enabled: Boolean = true, val run: () -> Unit)

/**
 * A context menu: what it's about ([name], [sub] and its picture), the [words] that lead somewhere
 * or are rarely wanted (the likeliest last, by the thumb), and the [quick] actions, which are the
 * same four in every menu. [corner]: beside the name (Pin on a playlist, Link on a stream).
 */
class MenuOf(val name: String, val sub: String, val words: List<Pair<String, () -> Unit>>, val quick: List<Quick>, val corner: List<Quick> = emptyList(),
             val art: @Composable (Modifier) -> Unit)

/** The one context menu, drawn by the root over everything ([ContextMenuHost]). */
class MenuState {
    var now by mutableStateOf<MenuOf?>(null); private set
    /** What the finger is over, sliding from the button. */
    var hovered by mutableStateOf<String?>(null)
    val places = HashMap<String, LayoutCoordinates>()
    val open get() = now != null
    fun show(m: MenuOf) { places.clear(); hovered = null; now = m }
    fun close() { now = null; hovered = null }
    /** Which option is at [p] on the screen. */
    fun at(p: Offset): String? = places.entries.firstOrNull { (_, c) ->
        c.isAttached && c.positionOnScreen().let { Rect(it.x, it.y, it.x + c.size.width, it.y + c.size.height) }.contains(p)
    }?.key
    fun pick(key: String) {
        val m = now ?: return
        val run = m.words.firstOrNull { it.first == key }?.second ?: (m.quick + m.corner).firstOrNull { it.label == key && it.enabled }?.run ?: return
        close(); run()
    }
}

/**
 * Opens the context menu [build] makes: tap, and it stays until something is chosen; or hold, slide
 * to an option and let go.
 */
@Composable
fun ContextButton(build: () -> MenuOf, modifier: Modifier = Modifier, content: @Composable (open: Boolean) -> Unit) {
    val menu = LocalActions.current.menu
    val make by rememberUpdatedState(build)
    var mine by remember { mutableStateOf(false) }
    val open = mine && menu.open
    Box(modifier.semantics(mergeDescendants = true) { role = Role.Button; onClick { mine = true; menu.show(make()); true } }
        .holdMenu({ mine = true; menu.show(make()) }, menu::at, { menu.hovered }, { menu.hovered = it }, menu::pick, menu::close), contentAlignment = Alignment.Center) { content(open) }
}

/** The ⋮ of a list's page or a song's. */
@Composable
fun ContextDots(build: () -> MenuOf, modifier: Modifier = Modifier) =
    ContextButton(build, modifier.size(48.dp)) { open -> Icon(Glyph.More, "Options", tint = if (open) P.accent else P.graphite) }

/** The menu itself: the page darkens towards the bottom of the screen, where the menu is. */
@Composable
fun ContextMenuHost(menu: MenuState) {
    var last by remember { mutableStateOf<MenuOf?>(null) }
    menu.now?.let { last = it }
    val shown = animateFloatAsState(if (menu.open) 1f else 0f, tween(if (menu.open) 170 else 110, 0, Motion.DECELERATE), label = "menu")
    val gone by remember { derivedStateOf { shown.value == 0f } }
    val m = last
    if (m == null || gone && !menu.open) return
    val ground = P.ground
    val rise = with(LocalDensity.current) { 28.dp.toPx() }
    val fade = with(LocalDensity.current) { 122.dp.toPx() }
    Box(Modifier.fillMaxSize().semantics { paneTitle = m.name }) {
        // Everywhere else: any touch closes the menu, and is spent on that. Nothing under it stirs.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = shown.value }.background(ground.copy(alpha = 0.5f)).pointerInput(menu) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false).consume()
                menu.close()
                do { val e = awaitPointerEvent(); e.changes.forEach { it.consume() } } while (e.changes.any { it.pressed })
            }
        }.semantics { contentDescription = "Close the menu"; role = Role.Button; onClick { menu.close(); true } })
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().graphicsLayer { alpha = shown.value; translationY = (1f - shown.value) * rise }
            .drawBehind {
                drawRect(Brush.verticalGradient(0f to ground.copy(alpha = 0f), 0.5f to ground.copy(alpha = 0.72f), 1f to ground, startY = 0f, endY = fade))
            }) {
            Spacer(Modifier.height(122.dp))
            // A gap between two options does nothing; it doesn't close the menu either.
            Column(Modifier.fillMaxWidth().pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false).consume() } }
                .verticalScroll(rememberScrollState(), reverseScrolling = true).navigationBarsPadding().padding(horizontal = EDGE).padding(bottom = 10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    m.art(Modifier.size(56.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(m.name, style = Type.name.copy(fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 24.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (m.sub.isNotBlank()) Text(m.sub, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    m.corner.forEach { q -> QuickIcon(menu, q, Modifier.offset(x = 12.dp).size(48.dp)) }
                }
                Spacer(Modifier.height(10.dp))
                // Two to a row; an odd one out is at the top, so the row by the thumb is full.
                val rows = if (m.words.size % 2 == 0) m.words.chunked(2) else listOf(m.words.take(1)) + m.words.drop(1).chunked(2)
                rows.forEach { r ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        r.forEachIndexed { i, (word, _) -> if (i > 0) Hint(24.dp); Word(menu, word, Modifier.weight(1f).padding(start = if (i > 0) 18.dp else 0.dp)) }
                    }
                }
                if (m.words.isNotEmpty()) Rule(modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    m.quick.forEachIndexed { i, q -> if (i > 0) Hint(20.dp); QuickIcon(menu, q, Modifier.weight(1f).height(60.dp)) }
                }
            }
        }
    }
}

/** A short upright line between two options: "|". */
@Composable
private fun Hint(height: androidx.compose.ui.unit.Dp) = Box(Modifier.size(width = 1.dp, height = height).background(P.hairline))

@Composable
private fun Word(menu: MenuState, word: String, modifier: Modifier) {
    DisposableEffect(word) { onDispose { menu.places.remove(word) } }
    // Large text grows the words too, but two still fit side by side.
    val scale = LocalDensity.current.fontScale
    val color = when { menu.hovered == word -> P.accent; word in GRAVE -> P.graphite; else -> P.ink }
    Box(modifier.heightIn(min = 50.dp).onGloballyPositioned { menu.places[word] = it }.tap { menu.pick(word) }.semantics { role = Role.Button }, contentAlignment = Alignment.CenterStart) {
        Text(word, style = Type.headline.copy(color = color, fontSize = (25f * minOf(scale, 1.2f) / scale).sp), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}
/** Words that take something away are grey. */
private val GRAVE = setOf("Delete", "Remove", "Block")

@Composable
private fun QuickIcon(menu: MenuState, q: Quick, modifier: Modifier) {
    DisposableEffect(q.label) { onDispose { menu.places.remove(q.label) } }
    val color = when { !q.enabled -> P.off.copy(alpha = 0.5f); menu.hovered == q.label || q.on -> P.accent; else -> P.ink }
    Box(modifier.onGloballyPositioned { if (q.enabled) menu.places[q.label] = it }.then(if (q.enabled) Modifier.tap { menu.pick(q.label) } else Modifier)
        .semantics { role = Role.Button; if (q.on) stateDescription = "On" }, contentAlignment = Alignment.Center) { Icon(q.icon, q.label, Modifier.size(26.dp), tint = color) }
}

/**
 * Tap: [open]. Hold: [open] at once, then the option under the finger ([at], by its place on the
 * screen) is [hover]ed, and chosen ([pick]) when the finger lifts; let go anywhere else, the menu stays.
 * If the finger turns out to be swiping back, Android takes it over: [cancel].
 */
@Composable
fun Modifier.holdMenu(open: () -> Unit, at: (Offset) -> String?, hovered: () -> String?, hover: (String?) -> Unit, pick: (String) -> Unit, cancel: () -> Unit): Modifier {
    val haptic = LocalHapticFeedback.current
    var anchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val opened by rememberUpdatedState(open)
    val place by rememberUpdatedState(at)
    val chosen by rememberUpdatedState(pick)
    val dropped by rememberUpdatedState(cancel)
    val edge = with(LocalDensity.current) { BACK_EDGE.toPx() }
    val wide = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width
    return onGloballyPositioned { anchor = it }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            // A finger resting at the very edge is about to swipe back.
            val x = anchor?.takeIf { it.isAttached }?.let { it.positionOnScreen().x + down.position.x } ?: edge
            when (awaitHold(down, holds = x >= edge && x <= wide - edge)) {
                Hold.TAP -> { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); opened(); return@awaitEachGesture }
                Hold.NONE -> return@awaitEachGesture
                Hold.HELD -> {}
            }
            opened()
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            while (true) {
                val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                val over = anchor?.takeIf { it.isAttached }?.let { place(it.positionOnScreen() + c.position) }
                if (over != hovered()) { if (over != null) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); hover(over) }
                val lifted = !c.pressed
                if (lifted && c.isConsumed) { hover(null); dropped(); break }
                c.consume()
                if (lifted) {
                    hover(null)
                    if (over != null) { haptic.performHapticFeedback(HapticFeedbackType.Confirm); chosen(over) }
                    break
                }
            }
        }
    }
}
/** This close to the screen's side, a touch is most likely the start of Android's back swipe. */
val BACK_EDGE = 16.dp
enum class Hold { TAP, HELD, NONE }

/** What a touch turns out to be: a tap, a hold ([holds]: if one can start here), or neither: it moved off, or Android took it for its back gesture. */
suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.awaitHold(down: androidx.compose.ui.input.pointer.PointerInputChange, holds: Boolean = true): Hold {
    val slop = viewConfiguration.touchSlop
    suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.end(): Hold {
        while (true) {
            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return Hold.NONE
            if (c.isConsumed) return Hold.NONE
            if (!c.pressed) return Hold.TAP
            if ((c.position - down.position).getDistance() > slop) return Hold.NONE
        }
    }
    return if (!holds) end() else withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { end() } ?: Hold.HELD
}
