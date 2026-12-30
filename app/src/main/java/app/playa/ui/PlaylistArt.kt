package app.playa.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas

/**
 * A playlist's made-up picture. [kind] is "library", "online" or "auto"; Settings picks a style
 * (one-bit dithered pattern or a two-colour gradient) and an effect (none or holographic) for
 * each kind. Its [name] is what it's drawn from: the same name is the same picture, here and in the
 * widget. A picture of the user's own takes its place, dithered while offline.
 * Offline, online playlists lose the holographic sheen (like dithered covers, it says "offline").
 */
@androidx.media3.common.util.UnstableApi
@Composable
fun PlaylistArt(key: String, name: String, kind: String, modifier: Modifier = Modifier) {
    val s = LocalActions.current.app.settings
    val style by s.artStyle(kind).collectAsStateWithLifecycle()
    val effect by s.artEffect(kind).collectAsStateWithLifecycle()
    val motion by s.holoMotion.collectAsStateWithLifecycle()
    val colours by s.holoColours.collectAsStateWithLifecycle()
    val offline by s.offlineOnly.collectAsStateWithLifecycle()
    val pictures = LocalActions.current.app.pictures
    val made by pictures.made.collectAsStateWithLifecycle()
    val own = remember(key, made, offline) { pictures.of(key, offline) }
    if (own != null) return Image(own, null, modifier, contentScale = ContentScale.Crop, filterQuality = if (offline) FilterQuality.None else FilterQuality.Medium)
    val seed = artSeed(name)
    val holo = effect == "Holographic" && !(offline && kind == "online")
    val grad = style == "Gradient"
    val foil = remember(seed, grad, colours) { ArtCache.foil(seed, grad, colours == "Cover") }
    // Left alone (or with Playa in the background) the sheen fades away and stops: no sensor, no redrawing.
    val lively = Idle.lively
    val strength = androidx.compose.animation.core.animateFloatAsState(if (lively) 1f else 0f, tween(if (lively) 350 else 1600), label = "sheen")
    val sheen = holo && strength.value > 0f
    // With Tilt, the sensor stays on while Playa is in front even after the sheen fades, so picking the phone up brings it back.
    if (holo && motion == "Tilt" && Idle.resumed) rememberTilt()
    Box(modifier.then(if (sheen) Modifier.holographic(foil, motion, lively) { strength.value } else Modifier)) {
        if (grad) Box(Modifier.fillMaxSize().background(gradient(seed)))
        else {
            val bmp = remember(seed) { ArtCache.dither(seed) }
            // On light paper the picture is ink on paper, not white on black.
            Image(bmp, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.None, colorFilter = if (P.light) INK_ON_PAPER else null)
        }
    }
}

/** Turns black into the light theme's darker paper, and white into its ink. */
private val INK_ON_PAPER = run {
    fun line(paper: Float, ink: Float, at: Int) = FloatArray(5).also { it[at] = (ink - paper) / 255f; it[4] = paper }
    androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix(
        line(0xE6.toFloat(), 0x3A.toFloat(), 0) + line(0xE2.toFloat(), 0x38.toFloat(), 1) + line(0xD8.toFloat(), 0x34.toFloat(), 2) + floatArrayOf(0f, 0f, 0f, 1f, 0f)))
}

/**
 * Pictures and sheens already made, so opening the playlists row again (or scrolling it) doesn't
 * make every one afresh on the main thread. Small: a 64×64 picture each.
 */
private object ArtCache {
    private val pictures = android.util.LruCache<Long, androidx.compose.ui.graphics.ImageBitmap>(256)
    private val foils = android.util.LruCache<String, Foil>(256)
    fun dither(seed: Long) = pictures.get(seed) ?: Dither.generated(seed).asImageBitmap().also { pictures.put(seed, it) }
    fun foil(seed: Long, gradient: Boolean, fromCover: Boolean): Foil {
        val k = "$seed/$gradient/$fromCover"
        return foils.get(k) ?: Foil.make(seed, gradient, fromCover).also { foils.put(k, it) }
    }
}

/**
 * A list's picture as a plain bitmap, [px] square, for the home-screen widget: the same picture
 * as [PlaylistArt] draws, without its sheen.
 */
fun staticArt(s: app.playa.data.Settings, name: String, kind: String, px: Int): android.graphics.Bitmap {
    val seed = artSeed(name)
    if (s.artStyle(kind).value != "Gradient") return android.graphics.Bitmap.createScaledBitmap(Dither.generated(seed), px, px, false)
    val (a, b) = gradientColours(seed)
    val flip = java.util.Random(seed).let { it.nextFloat(); it.nextFloat(); it.nextBoolean() }
    val out = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
    val n = px.toFloat()
    val paint = android.graphics.Paint().apply {
        shader = if (flip) android.graphics.LinearGradient(0f, 0f, n, n, a.toArgb(), b.toArgb(), android.graphics.Shader.TileMode.CLAMP)
            else android.graphics.LinearGradient(n, 0f, 0f, n, b.toArgb(), a.toArgb(), android.graphics.Shader.TileMode.CLAMP)
    }
    android.graphics.Canvas(out).drawRect(0f, 0f, n, n, paint)
    return out
}

/** A name as a number, every letter of it counting (FNV-1a): what a playlist's picture, colours and movement are drawn from. */
fun artSeed(name: String): Long = name.trim().fold(-0x340d631b7bdddcdbL) { h, c -> (h xor c.code.toLong()) * 0x100000001b3L }

/** The gradient's two colours (also what "Cover" sheen colours are taken from). */
private fun gradientColours(seed: Long): Pair<Color, Color> {
    val r = java.util.Random(seed)
    val h1 = r.nextFloat() * 360f
    val h2 = (h1 + 60f + r.nextFloat() * 120f) % 360f
    return Color.hsv(h1, 0.55f, 0.75f) to Color.hsv(h2, 0.7f, 0.35f)
}

/** Two muted colours from the seed, corner to corner. */
private fun gradient(seed: Long): Brush {
    val (a, b) = gradientColours(seed)
    val flip = java.util.Random(seed).let { it.nextFloat(); it.nextFloat(); it.nextBoolean() }
    return if (flip) Brush.linearGradient(listOf(a, b)) else Brush.linearGradient(listOf(b, a), Offset(Float.POSITIVE_INFINITY, 0f), Offset(0f, Float.POSITIVE_INFINITY))
}

/**
 * Everything random about one playlist's sheen, drawn from its seed: two bands of colour that move
 * at their own speed and angle and are mixed into each other, a bright streak, and a few glints.
 * The bands follow two directions of tilt, not the same two for every playlist, and each playlist's
 * sheen trails the phone by a time of its own.
 * The mixed foil then tints the picture itself (the white dots of a dithered picture, the colours
 * of a gradient), so the picture shines rather than having a film laid over it.
 */
private class Foil(
    val a: List<Color>, val angleA: Float, val bandsA: Float, val speedA: Float,
    val b: List<Color>, val angleB: Float, val bandsB: Float, val speedB: Float, val mixB: BlendMode,
    val streakAngle: Float, val streakWidth: Float, val streakSpeed: Float, val streakAlpha: Float,
    val glints: List<FloatArray>, val apply: BlendMode, val still: Float,
    /** The two directions of tilt (radians: 0 side to side, a quarter turn forward and back) that move it, and how late, in ms. */
    val axisA: Float, val axisB: Float, val lagMs: Int,
    /** For Shimmer, which moves by itself: how long each direction takes, and where they begin. */
    val turnA: Int, val turnB: Int, val begin: Float,
) {
    /** A tilt of [x], [y] along this one's two directions. */
    fun along(x: Float, y: Float) = (kotlin.math.cos(axisA) * x + kotlin.math.sin(axisA) * y) to (kotlin.math.cos(axisB) * x + kotlin.math.sin(axisB) * y)

    companion object {
        fun make(seed: Long, gradient: Boolean, fromCover: Boolean): Foil {
            val r = java.util.Random(seed xor 0x5DEECE66DL)
            fun f(lo: Float, hi: Float) = lo + r.nextFloat() * (hi - lo)
            val palette: (Int) -> List<Color> = when {
                // Black-and-white art: chrome, from white through greys.
                fromCover && !gradient -> { n -> List(n) { i -> Color.hsv(0f, 0f, if (i % 2 == 0) 1f else f(0.45f, 0.8f)) } }
                // Gradient art: its own two hues, lifted to foil brightness, and the hue between them.
                fromCover -> { n ->
                    val (c1, c2) = gradientColours(seed)
                    val hues = listOf(c1, c2).map { c -> FloatArray(3).also { android.graphics.Color.colorToHSV(c.toArgb(), it) }[0] }
                    val mid = (hues[0] + ((hues[1] - hues[0] + 540f) % 360f - 180f) / 2 + 360f) % 360f
                    List(n) { i -> Color.hsv(listOf(hues[0], mid, hues[1])[i % 3], f(0.35f, 0.7f), 1f) }
                }
                // Random: a run of hues around the wheel, as wide or narrow as the seed says.
                else -> { n ->
                    val h0 = f(0f, 360f); val arc = f(90f, 300f)
                    List(n) { i -> Color.hsv((h0 + arc * i / (n - 1).coerceAtLeast(1)) % 360f, f(0.35f, 0.85f), 1f) }
                }
            }
            val a = palette(3 + r.nextInt(3)); val b = palette(2 + r.nextInt(3)).shuffled(r)
            val mixes = listOf(BlendMode.Screen, BlendMode.Lighten, BlendMode.Overlay, BlendMode.Hue, BlendMode.Softlight)
            val glints = List(r.nextInt(14)) { floatArrayOf(r.nextFloat(), r.nextFloat(), f(0.5f, 4f), f(0f, 6.28f), f(0.015f, 0.04f)) }
            // Any direction, and another at least a sixth of a turn from it, so it always moves both ways.
            val axes = f(0f, 6.28f).let { listOf(it, it + f(0.8f, 2.3f) * (if (r.nextBoolean()) 1 else -1)) }
            return Foil(
                a, f(0f, 3.14f), f(0.7f, 2.6f), f(0.6f, 1.6f) * (if (r.nextBoolean()) 1 else -1),
                b, f(0f, 3.14f), f(0.5f, 2f), f(0.3f, 1.8f) * (if (r.nextBoolean()) 1 else -1), mixes[r.nextInt(mixes.size)],
                f(0.4f, 1.2f), f(0.08f, 0.3f), f(0.8f, 2f) * (if (r.nextBoolean()) 1 else -1), f(0.35f, 0.8f),
                glints,
                // Dots take the foil's colour; a gradient is lit by it.
                if (gradient) listOf(BlendMode.Overlay, BlendMode.Softlight, BlendMode.Color)[r.nextInt(3)] else BlendMode.Multiply,
                f(-1f, 1f),
                axes[0], axes[1], (250 + r.nextInt(2250)), 3200 + r.nextInt(3600), 4100 + r.nextInt(5200), f(0f, 1f),
            )
        }
    }
}

/** A band of [colours] across the square at [angle], [bands] repeats wide, shifted by [shift] (0–1 = one repeat). */
private fun band(colours: List<Color>, angle: Float, bands: Float, shift: Float, w: Float, h: Float): Brush {
    val dx = kotlin.math.cos(angle); val dy = kotlin.math.sin(angle)
    val len = (kotlin.math.abs(dx) * w + kotlin.math.abs(dy) * h) / bands
    val cx = w / 2 + dx * shift * len; val cy = h / 2 + dy * shift * len
    return Brush.linearGradient(colours + colours.first(), Offset(cx - dx * len / 2, cy - dy * len / 2), Offset(cx + dx * len / 2, cy + dy * len / 2), TileMode.Mirror)
}

/** The sheen. Tilt moves each layer with the phone (side to side and forward and back), Shimmer by itself, Static not at all. */
@Composable
private fun Modifier.holographic(foil: Foil, motion: String, moving: Boolean, strength: () -> Float): Modifier {
    // The motion is read while drawing, not while composing: a turn of the phone redraws the
    // sheens and nothing else. Not [moving], it holds where it was while it fades.
    val last = remember { floatArrayOf(foil.still, -foil.still) }
    val pos: () -> Pair<Float, Float> = when {
        !moving -> { { last[0] to last[1] } }
        motion == "Tilt" -> { rememberTilt(); { Tilt.at(foil.lagMs).let { (x, y) -> foil.along(x, y) } } }
        motion == "Shimmer" -> {
            // Two swings of different lengths: it never quite repeats, and no two playlists swing together.
            val t = rememberInfiniteTransition(label = "holo")
            val a = t.animateFloat(0f, 1f, infiniteRepeatable(tween(foil.turnA * 2, easing = LinearEasing), RepeatMode.Restart), label = "a")
            val b = t.animateFloat(0f, 1f, infiniteRepeatable(tween(foil.turnB * 2, easing = LinearEasing), RepeatMode.Restart), label = "b")
            val shimmer: () -> Pair<Float, Float> = { kotlin.math.sin((a.value + foil.begin) * 6.2832f) to kotlin.math.sin((b.value + foil.begin * 0.37f) * 6.2832f) * 0.8f }
            shimmer
        }
        else -> { { foil.still to -foil.still } }
    }
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val k0 = strength()
        if (k0 <= 0f) return@drawWithContent
        val (px, py) = pos()
        last[0] = px; last[1] = py
        val w = size.width; val h = size.height
        val rect = androidx.compose.ui.geometry.Rect(0f, 0f, w, h)
        // The foil: band A, with band B mixed into it, applied onto the picture as one layer.
        drawIntoCanvas { c ->
            c.saveLayer(rect, Paint().apply { blendMode = foil.apply; alpha = k0 })
            drawRect(band(foil.a, foil.angleA, foil.bandsA, px * foil.speedA, w, h))
            drawRect(band(foil.b, foil.angleB, foil.bandsB, (py + px * 0.15f) * foil.speedB, w, h), blendMode = foil.mixB)
            c.restore()
        }
        // The streak: white light that brightens what's lit and leaves black black.
        val streak = listOf(Color.Transparent, Color.White.copy(alpha = foil.streakAlpha * k0), Color.Transparent)
        val dx = kotlin.math.cos(foil.streakAngle); val dy = kotlin.math.sin(foil.streakAngle)
        val span = (w + h) * foil.streakWidth
        val pos = ((px + py * 0.5f) * foil.streakSpeed) * (w + h) / 2
        val cx = w / 2 + dx * pos; val cy = h / 2 + dy * pos
        drawRect(Brush.linearGradient(streak, Offset(cx - dx * span / 2, cy - dy * span / 2), Offset(cx + dx * span / 2, cy + dy * span / 2)), blendMode = BlendMode.Overlay)
        // Glints: single pixels' worth of light that flare as the phone turns.
        foil.glints.forEach { g ->
            val k = kotlin.math.cos(px * g[2] * 3.14f + g[3]).coerceAtLeast(0f).let { it * it * it * it }
            if (k > 0.05f) drawRect(Color.White.copy(alpha = k * k0), Offset(g[0] * w, g[1] * h), androidx.compose.ui.geometry.Size(w * g[4], w * g[4]), blendMode = BlendMode.Overlay)
        }
    }
}

/** Tilt of the phone, side to side and forward and back, each -1…1, from gravity. One sensor listener, shared by every sheen on screen. */
@Composable
private fun rememberTilt() {
    val ctx = LocalContext.current
    DisposableEffect(Unit) { Tilt.start(ctx); onDispose { Tilt.stop() } }
}

private object Tilt : SensorEventListener {
    /** Changes whenever what any sheen shows may have: the phone moved, or a move is still on its way to the later ones. */
    private var tick by mutableIntStateOf(0)
    /** The tilt [lagMs] ago. */
    fun at(lagMs: Int): Pair<Float, Float> {
        tick
        val t = (pastAt.lastOrNull() ?: return 0f to 0f) - lagMs * 1_000_000L
        val i = pastAt.indexOfLast { it <= t }.coerceAtLeast(0)
        return past[i].let { it[0] to it[1] }
    }
    @Volatile private var users = 0
    private var on = false
    /** Starting and stopping the sensor are calls into the system: they're made off the main thread, in order. */
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "tilt").apply { isDaemon = true } }
    private var sm: SensorManager? = null
    // Smoothed tilt, kept here; the drawn values only move when the change would show.
    private var sx = 0f; private var sy = 0f

    fun start(ctx: Context) {
        if (users++ > 0) return
        past.clear(); pastAt.clear()
        val app = ctx.applicationContext
        worker.execute {
            if (on) return@execute
            sm = app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { on = sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) == true }
        }
    }
    fun stop() {
        if (--users > 0) return
        users = 0
        worker.execute { if (users == 0 && on) { sm?.unregisterListener(this); on = false } }
    }

    /** Readings are kept as long as the latest sheen trails. */
    private const val KEEP_NS = 2_600_000_000L
    // Recent readings (time, x, y), oldest first.
    private val past = ArrayDeque<FloatArray>(); private val pastAt = ArrayDeque<Long>()
    private var stirred = 0L
    // Where the phone was when it last counted as moved.
    private var wx = 0f; private var wy = 0f

    override fun onSensorChanged(e: SensorEvent) {
        // Smooth it a little so the sheen glides instead of jittering.
        val nx = (-e.values[0] / 6f).coerceIn(-1f, 1f)
        val ny = ((e.values[1] - 6f) / 4f).coerceIn(-1f, 1f)   // held at a reading angle is the middle
        sx += (nx - sx) * 0.25f; sy += (ny - sy) * 0.25f
        // A real turn of the phone (not resting-hand drift) wakes the sheens like a touch, at once.
        if (kotlin.math.abs(sx - wx) > 0.02f || kotlin.math.abs(sy - wy) > 0.02f) { wx = sx; wy = sy; Idle.touched() }
        val l = past.lastOrNull()
        // A phone lying still still reads a little noise: only a change that shows counts.
        if (l == null || kotlin.math.abs(l[0] - sx) > 0.004f || kotlin.math.abs(l[1] - sy) > 0.004f) stirred = e.timestamp
        past.addLast(floatArrayOf(sx, sy)); pastAt.addLast(e.timestamp)
        while (pastAt.size > 2 && e.timestamp - pastAt.first() > KEEP_NS) { past.removeFirst(); pastAt.removeFirst() }
        if (e.timestamp - stirred <= KEEP_NS) tick++
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}
