package app.playa.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.playa.R

/** True black so an OLED screen leaves its pixels off. Settings sits on dark grey to stand apart. */
object P {
    var paper by mutableStateOf(Color(0xFF000000))
    val ink = Color(0xFFEDEBE6)
    val graphite = Color(0xFFA8A6A0)
    val hairline = Color(0xFF3A3A38)
    val scrim = Color(0xDD000000)
    var accent by mutableStateOf(Color(0xFFE8877F))
}

/** Accent colours offered in Settings (Snoopy's dark-theme set). */
val ACCENTS: Map<String, Color> = linkedMapOf(
    "red" to Color(0xFFE8877F), "blue" to Color(0xFF8AB4F8), "green" to Color(0xFF81C995),
    "purple" to Color(0xFFC3A6F0), "orange" to Color(0xFFF2A35E), "pink" to Color(0xFFF48FB1),
)

@OptIn(ExperimentalTextApi::class)
private fun serif(w: Int, italic: Boolean = false) = Font(
    if (italic) R.font.source_serif_italic else R.font.source_serif, weight = FontWeight(w),
    style = if (italic) FontStyle.Italic else FontStyle.Normal,
    variationSettings = FontVariation.Settings(FontVariation.weight(w)),
)

/** Interface text. */
val Serif = FontFamily(serif(400), serif(600), serif(700), serif(400, true))
/** Names of things: files, songs, artists, albums, playlists. */
val Mono = FontFamily(Font(R.font.courier_prime))

object Type {
    val masthead get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 30.sp, letterSpacing = (-0.5).sp, color = P.ink)
    val headline get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp, color = P.ink)
    val body get() = TextStyle(fontFamily = Serif, fontSize = 17.sp, lineHeight = 24.sp, color = P.ink)
    val deck get() = TextStyle(fontFamily = Serif, fontStyle = FontStyle.Italic, fontSize = 16.sp, lineHeight = 22.sp, color = P.graphite)
    val kicker get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.4.sp, color = P.ink)
    val meta get() = TextStyle(fontFamily = Serif, fontSize = 14.sp, lineHeight = 19.sp, color = P.graphite)
    val action get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = P.accent)
    val name get() = TextStyle(fontFamily = Mono, fontSize = 16.sp, lineHeight = 20.sp, color = P.ink)
    val nameSmall get() = TextStyle(fontFamily = Mono, fontSize = 13.sp, lineHeight = 17.sp, color = P.graphite)
    val nameBig get() = TextStyle(fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 27.sp, color = P.ink)
}

/** Sharp corners everywhere: every Material shape is a rectangle. */
private val Square = androidx.compose.foundation.shape.CutCornerShape(0.dp)
private val Sharp = Shapes(Square, Square, Square, Square, Square)

@Composable
fun PlayaTheme(accent: String, settings: Boolean, content: @Composable () -> Unit) {
    val target = ACCENTS[accent] ?: ACCENTS.getValue("red")
    val a = target
    val paper = if (settings) Color(0xFF141414) else Color.Black
    P.accent = a; P.paper = paper
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = a, onPrimary = Color.Black, secondary = a, background = Color.Black, surface = Color.Black,
            onSurface = P.ink, onBackground = P.ink, surfaceVariant = Color.Black, onSurfaceVariant = P.graphite,
            outline = P.hairline, outlineVariant = P.hairline, surfaceContainer = Color.Black,
            surfaceContainerHigh = Color(0xFF0E0E0E), surfaceContainerHighest = Color(0xFF141414), surfaceContainerLow = Color.Black,
        ),
        shapes = Sharp,
        typography = Typography(bodyLarge = Type.body, bodyMedium = Type.body, labelLarge = Type.action, labelSmall = Type.meta),
    ) { CompositionLocalProvider(LocalContentColor provides P.ink, content = content) }
}

/** Pixel's motion: emphasized-decelerate in, accelerate out, standard for moves. */
object Motion {
    val DECELERATE = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val ACCELERATE = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val STANDARD = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    fun <T> enter(ms: Int = 300, delay: Int = 0) = tween<T>(ms, delay, DECELERATE)
    fun <T> exit(ms: Int = 150) = tween<T>(ms, 0, ACCELERATE)
    fun <T> standard(ms: Int = 300) = tween<T>(ms, 0, STANDARD)

    /** Pages change at once: quick interactions over motion. */
    fun fadeThrough(): ContentTransform = EnterTransition.None togetherWith ExitTransition.None

    @Suppress("UNUSED_PARAMETER")
    fun sharedX(forward: Boolean, slidePx: Int): ContentTransform = EnterTransition.None togetherWith ExitTransition.None
}

fun Modifier.tap(onClick: () -> Unit): Modifier = composed {
    clickable(remember { MutableInteractionSource() }, indication = ripple(), onClick = onClick)
}

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.tapOrHold(onTap: () -> Unit, onHold: () -> Unit): Modifier = composed {
    combinedClickable(remember { MutableInteractionSource() }, indication = ripple(), onClick = onTap, onLongClick = onHold)
}

@Composable
fun Rule(thick: Boolean = false, modifier: Modifier = Modifier) =
    HorizontalDivider(modifier, thickness = if (thick) 2.dp else 0.5.dp, color = if (thick) P.ink else P.hairline)

@Composable
fun Kicker(text: String, modifier: Modifier = Modifier, trailing: (@Composable RowScope.() -> Unit)? = null) {
    Column(modifier.padding(top = 18.dp, bottom = 6.dp)) {
        Rule(thick = true)
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text.uppercase(), style = Type.kicker, modifier = Modifier.weight(1f))
            trailing?.invoke(this)
        }
    }
}

/**
 * A button: a square outline with its words inside, so it never reads as plain text. Accent for
 * the main action, grey for the others.
 */
@Composable
fun LinkText(text: String, modifier: Modifier = Modifier, color: Color = P.accent, enabled: Boolean = true, onClick: () -> Unit) {
    val c = if (enabled) color else P.hairline
    Box(modifier.padding(vertical = 4.dp, horizontal = 3.dp).border(1.dp, if (enabled && color == P.accent) c else P.hairline)
        .then(if (enabled) Modifier.tap(onClick) else Modifier).padding(horizontal = 12.dp, vertical = 7.dp)) {
        Text(text, style = Type.action.copy(color = c), maxLines = 1)
    }
}

/** Options side by side in one outlined strip; the current one filled with the accent. */
@Composable
fun Switcher(options: List<String>, selected: String, modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    Row(modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        Row(Modifier.border(1.dp, P.hairline)) {
            options.forEach { o ->
                val on = o == selected
                Text(o, style = Type.action.copy(color = if (on) Color.Black else P.graphite), maxLines = 1,
                    modifier = Modifier.background(if (on) P.accent else Color.Transparent).tap { onSelect(o) }.padding(horizontal = 12.dp, vertical = 7.dp))
            }
        }
    }
}

/** A bordered typing box in the typewriter face. */
@Composable
fun Field(
    value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier,
    number: Boolean = false, multiline: Boolean = false, plain: Boolean = false, onSubmit: (() -> Unit)? = null,
    /** A key or password: shown as dots, no suggestions, nothing learned by the keyboard. */
    secret: Boolean = false,
) {
    val fm = LocalFocusManager.current
    val style = Type.name.copy(fontSize = 16.sp, lineHeight = 21.sp)
    BasicTextField(
        value, { v -> if (multiline || '\n' !in v) onChange(v) else { onChange(v.replace("\n", "")); onSubmit?.invoke() ?: fm.clearFocus() } },
        modifier.fillMaxWidth(), textStyle = style, singleLine = !multiline, cursorBrush = SolidColor(P.accent),
        visualTransformation = if (secret) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            capitalization = if (number || plain || secret) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
            autoCorrectEnabled = !(number || plain || multiline || secret),
            keyboardType = if (secret) KeyboardType.Password else if (number) KeyboardType.Number else if (plain) KeyboardType.Uri else KeyboardType.Text,
            imeAction = if (multiline) ImeAction.Default else if (onSubmit != null) ImeAction.Search else ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onSearch = { onSubmit?.invoke() }, onDone = { fm.clearFocus() }),
        decorationBox = { inner ->
            Box(Modifier.padding(vertical = 5.dp).fillMaxWidth().border(1.dp, P.graphite).padding(horizontal = 10.dp, vertical = 9.dp)) {
                if (value.isEmpty()) Text(hint, style = style.copy(color = P.graphite), maxLines = 1, overflow = TextOverflow.Ellipsis)
                inner()
            }
        },
    )
}

/** Labelled field: a small serif label over a typing box. */
@Composable
fun LabeledField(label: String, value: String, modifier: Modifier = Modifier, number: Boolean = false, onChange: (String) -> Unit) {
    Column(modifier) {
        Text(label, style = Type.meta)
        Field(value, onChange, "", number = number)
    }
}

@Composable
fun Check(checked: Boolean, onChange: (Boolean) -> Unit) {
    val fill = if (checked) P.accent else Color.Transparent
    Box(Modifier.clickable(remember { MutableInteractionSource() }, ripple(bounded = false)) { onChange(!checked) }.padding(10.dp)) {
        Box(Modifier.size(20.dp).border(1.5.dp, if (checked) P.accent else P.graphite).background(fill), contentAlignment = Alignment.Center) {
            if (checked) Text("✓", style = Type.meta.copy(color = Color.Black))
        }
    }
}

@Composable
fun Toggle(label: String, on: Boolean, note: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().tap { onChange(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Check(on, onChange)
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(label, style = Type.body)
            if (note != null) Text(note, style = Type.meta)
        }
    }
}

/**
 * A plain pop-up in its own window, so it shows wherever it's called from (inside a list or not).
 * The scrim fades in while the card grows slightly into place. Tap outside to dismiss.
 */
@Composable
fun Popup(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    androidx.compose.ui.window.Dialog(onDismiss, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val shown = remember { Animatable(0f) }
        LaunchedEffect(Unit) { shown.animateTo(1f, Motion.enter()) }
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = shown.value }.background(P.scrim).imePadding()
                .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.padding(20.dp).fillMaxWidth()
                    .graphicsLayer { val s = 0.92f + 0.08f * shown.value; scaleX = s; scaleY = s }
                    .background(Color.Black).border(0.5.dp, P.hairline)
                    .clickable(remember { MutableInteractionSource() }, null) {}.padding(18.dp),
                content = content,
            )
        }
    }
}
