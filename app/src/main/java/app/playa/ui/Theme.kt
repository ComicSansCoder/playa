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
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.playa.R

/**
 * The colours of the moment. Dark: true black so an OLED screen leaves its pixels off. Light:
 * warm paper and near-black ink. Settings sits on a slightly different ground to stand apart.
 */
object P {
    var light by mutableStateOf(false); private set
    var paper by mutableStateOf(Color(0xFF000000))
    /** The ground without Settings' own shade: Now Playing sits on it, whatever page it opens over. */
    var ground by mutableStateOf(Color(0xFF000000))
    var ink by mutableStateOf(Color(0xFFEDEBE6)); private set
    var graphite by mutableStateOf(Color(0xFFA8A6A0)); private set
    var hairline by mutableStateOf(Color(0xFF3A3A38)); private set
    var scrim by mutableStateOf(Color(0xDD000000)); private set
    /** Pop-ups and the playing bar. */
    var card by mutableStateOf(Color.Black); private set
    /** Menus, and the ground of something raised (a row being dragged, a message). */
    var raised by mutableStateOf(Color(0xFF2B2B2A)); private set
    var lifted by mutableStateOf(Color(0xFF1A1A1A)); private set
    /** Words and ticks on the accent colour. */
    var onAccent by mutableStateOf(Color.Black); private set
    /** Controls that are off (shuffle, repeat). */
    var off by mutableStateOf(Color(0xFF6A6A68)); private set
    var accent by mutableStateOf(Color(0xFFE8877F))

    fun use(light: Boolean) {
        this.light = light
        if (light) {
            ink = Color(0xFF1C1B19); graphite = Color(0xFF5F5D58); hairline = Color(0xFFD3D0C9); scrim = Color(0x88000000)
            card = Color(0xFFFFFFFF); raised = Color(0xFFE6E3DC); lifted = Color(0xFFEDEAE3); onAccent = Color.White; off = Color(0xFFAAA7A0)
        } else {
            ink = Color(0xFFEDEBE6); graphite = Color(0xFFA8A6A0); hairline = Color(0xFF3A3A38); scrim = Color(0xDD000000)
            card = Color.Black; raised = Color(0xFF2B2B2A); lifted = Color(0xFF1A1A1A); onAccent = Color.Black; off = Color(0xFF6A6A68)
        }
    }
}

/** The ground rows are drawn on, where it isn't [P.paper] (Now Playing over Settings). */
val LocalGround = staticCompositionLocalOf<Color?> { null }

/** Accent colours offered in Settings (Snoopy's dark-theme set). */
val ACCENTS: Map<String, Color> = linkedMapOf(
    "red" to Color(0xFFE8877F), "blue" to Color(0xFF8AB4F8), "green" to Color(0xFF81C995),
    "purple" to Color(0xFFC3A6F0), "orange" to Color(0xFFF2A35E), "pink" to Color(0xFFF48FB1),
)
/** The same accents, deep enough to read on light paper. */
val ACCENTS_LIGHT: Map<String, Color> = linkedMapOf(
    "red" to Color(0xFFB23B32), "blue" to Color(0xFF1F5FBF), "green" to Color(0xFF2A7A46),
    "purple" to Color(0xFF6E45B5), "orange" to Color(0xFFB35A0E), "pink" to Color(0xFFB0306A),
)

/**
 * Night light: everything drawn in shades of the light of a [kelvin] lamp (1,000 K is candle-deep
 * orange), by brightness, so nothing disappears. Applied to the whole screen and to pop-ups.
 */
object Night {
    /** Colour temperature while on; 0 when off. */
    var kelvin by mutableIntStateOf(0)

    /** RGB (0–1) of a black body at [k] kelvin (Tanner Helland's fit). */
    fun rgb(k: Int): Triple<Float, Float, Float> {
        val t = k / 100.0
        val r = if (t <= 66) 255.0 else 329.698727446 * Math.pow(t - 60, -0.1332047592)
        val g = if (t <= 66) 99.4708025861 * kotlin.math.ln(t) - 161.1195681661 else 288.1221695283 * Math.pow(t - 60, -0.0755148492)
        val b = if (t >= 66) 255.0 else if (t <= 19) 0.0 else 138.5177312231 * kotlin.math.ln(t - 10) - 305.0447927307
        fun c(v: Double) = (v.coerceIn(0.0, 255.0) / 255.0).toFloat()
        return Triple(c(r), c(g), c(b))
    }

    fun filter(k: Int): android.graphics.RenderEffect {
        val (r, g, b) = rgb(k)
        // Brightness (Rec. 601) times the lamp's colour, on every channel.
        val l = floatArrayOf(0.299f, 0.587f, 0.114f)
        val m = android.graphics.ColorMatrix(floatArrayOf(
            l[0] * r, l[1] * r, l[2] * r, 0f, 0f,
            l[0] * g, l[1] * g, l[2] * g, 0f, 0f,
            l[0] * b, l[1] * b, l[2] * b, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ))
        return android.graphics.RenderEffect.createColorFilterEffect(android.graphics.ColorMatrixColorFilter(m))
    }
}

/** Puts the night light over everything drawn inside (when it's on). */
fun Modifier.nightLight(): Modifier = composed {
    val k = Night.kelvin
    val fx = remember(k) { if (k > 0) Night.filter(k).asComposeRenderEffect() else null }
    if (fx == null) this else graphicsLayer { renderEffect = fx }
}

/** Whatever is typed or edited, and nothing else. */
val Mono = FontFamily(Font(R.font.plex_mono))
/** Everything else: the interface, and the names of songs, artists, albums and playlists. */
val Serif = FontFamily(
    Font(R.font.plex_serif), Font(R.font.plex_serif_semibold, FontWeight.SemiBold), Font(R.font.plex_serif_bold, FontWeight.Bold),
    Font(R.font.plex_serif_italic, FontWeight.Normal, FontStyle.Italic),
)

object Type {
    val masthead get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 30.sp, letterSpacing = (-0.5).sp, color = P.ink)
    val headline get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp, color = P.ink)
    val body get() = TextStyle(fontFamily = Serif, fontSize = 17.sp, lineHeight = 24.sp, color = P.ink)
    val deck get() = TextStyle(fontFamily = Serif, fontStyle = FontStyle.Italic, fontSize = 16.sp, lineHeight = 22.sp, color = P.graphite)
    val kicker get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.4.sp, color = P.ink)
    val meta get() = TextStyle(fontFamily = Serif, fontSize = 14.sp, lineHeight = 19.sp, color = P.graphite)
    val action get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = P.accent)
    /** Names of things: files, songs, artists, albums. */
    val name get() = TextStyle(fontFamily = Serif, fontSize = 16.sp, lineHeight = 20.sp, color = P.ink)
    val nameSmall get() = TextStyle(fontFamily = Serif, fontSize = 13.sp, lineHeight = 17.sp, color = P.graphite)
    val nameBig get() = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 27.sp, color = P.ink)
    /** Typing boxes. */
    val typed get() = TextStyle(fontFamily = Mono, fontSize = 16.sp, lineHeight = 21.sp, color = P.ink)
}

/** Sharp corners everywhere: every Material shape is a rectangle. */
private val Square = androidx.compose.foundation.shape.CutCornerShape(0.dp)
private val Sharp = Shapes(Square, Square, Square, Square, Square)

@Composable
fun PlayaTheme(accent: String, settings: Boolean, light: Boolean = false, content: @Composable () -> Unit) {
    P.use(light)
    val a = (if (light) ACCENTS_LIGHT[accent] ?: ACCENTS_LIGHT.getValue("red") else ACCENTS[accent] ?: ACCENTS.getValue("red"))
    val ground = if (light) Color(0xFFF7F5F0) else Color.Black
    val paper = if (settings) (if (light) Color(0xFFEDEAE3) else Color(0xFF141414)) else ground
    P.accent = a; P.paper = paper; P.ground = ground
    MaterialTheme(
        colorScheme = (if (light) lightColorScheme(
            primary = a, onPrimary = P.onAccent, secondary = a, background = ground, surface = ground,
            onSurface = P.ink, onBackground = P.ink, surfaceVariant = ground, onSurfaceVariant = P.graphite,
            outline = P.hairline, outlineVariant = P.hairline, surfaceContainer = P.card,
            surfaceContainerHigh = P.lifted, surfaceContainerHighest = P.raised, surfaceContainerLow = ground,
        ) else darkColorScheme(
            primary = a, onPrimary = Color.Black, secondary = a, background = Color.Black, surface = Color.Black,
            onSurface = P.ink, onBackground = P.ink, surfaceVariant = Color.Black, onSurfaceVariant = P.graphite,
            outline = P.hairline, outlineVariant = P.hairline, surfaceContainer = Color.Black,
            surfaceContainerHigh = Color(0xFF0E0E0E), surfaceContainerHighest = Color(0xFF141414), surfaceContainerLow = Color.Black,
        )),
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
                Text(o, style = Type.action.copy(color = if (on) P.onAccent else P.graphite), maxLines = 1,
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
    val style = Type.typed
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
            if (checked) Text("✓", style = Type.meta.copy(color = P.onAccent))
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
            Modifier.fillMaxSize().nightLight().graphicsLayer { alpha = shown.value }.background(P.scrim).imePadding()
                .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.padding(20.dp).fillMaxWidth()
                    .graphicsLayer { val s = 0.92f + 0.08f * shown.value; scaleX = s; scaleY = s }
                    .background(P.card).border(0.5.dp, P.hairline)
                    .clickable(remember { MutableInteractionSource() }, null) {}
                    // Large text or a small screen: the buttons at the end can still be reached.
                    .verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(18.dp),
                content = content,
            )
        }
    }
}
