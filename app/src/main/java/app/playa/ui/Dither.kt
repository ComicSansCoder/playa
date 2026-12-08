package app.playa.ui

import android.graphics.Bitmap
import coil3.size.Size
import coil3.transform.Transformation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** One-bit pictures, like an old Mac screen: Atkinson dithering, black and white only. */
object Dither {
    /**
     * Dithers [gray] (0 = black, 1 = white, row by row, [w] wide) in place to 0 or 1.
     * Atkinson spreads only 3/4 of each pixel's error, which keeps flat areas clean.
     */
    fun atkinson(gray: FloatArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val old = gray[i]
            val white = old >= 0.5f
            out[i] = white
            val err = (old - if (white) 1f else 0f) / 8f
            fun add(dx: Int, dy: Int) { val nx = x + dx; val ny = y + dy; if (nx in 0 until w && ny < h) gray[ny * w + nx] += err }
            add(1, 0); add(2, 0); add(-1, 1); add(0, 1); add(1, 1); add(0, 2)
        }
        return out
    }

    fun toBitmap(bits: BooleanArray, w: Int, h: Int, ink: Int = 0xFFEDEBE6.toInt()): Bitmap {
        val px = IntArray(w * h) { if (bits[it]) ink else 0xFF000000.toInt() }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** A picture of [src], centre-cropped to a square of [n] pixels and dithered. */
    fun picture(src: Bitmap, n: Int = 128): Bitmap {
        val side = minOf(src.width, src.height)
        val sq = Bitmap.createBitmap(src.copy(Bitmap.Config.ARGB_8888, false), (src.width - side) / 2, (src.height - side) / 2, side, side)
        val small = Bitmap.createScaledBitmap(sq, n, n, true)
        val px = IntArray(n * n).also { small.getPixels(it, 0, n, 0, 0, n, n) }
        val gray = FloatArray(n * n) { i ->
            val c = px[i]
            val l = (0.2126f * (c shr 16 and 255) + 0.7152f * (c shr 8 and 255) + 0.0722f * (c and 255)) / 255f
            ((l - 0.5f) * 1.25f + 0.5f).coerceIn(0f, 1f)   // a little more contrast reads better in one bit
        }
        return toBitmap(atkinson(gray, n, n), n, n)
    }

    /**
     * A made-up picture for a playlist, the same every time for the same [seed]: soft blobs and
     * waves of grey, dithered to black and white.
     */
    fun generated(seed: Long, n: Int = 64): Bitmap {
        val r = Random(seed)
        val blobs = List(3 + r.nextInt(3)) { floatArrayOf(r.nextFloat(), r.nextFloat(), 0.15f + r.nextFloat() * 0.45f, if (r.nextBoolean()) 1f else -0.7f) }
        val angle = r.nextFloat() * PI.toFloat()
        val freq = 2f + r.nextFloat() * 7f
        val waveAmt = r.nextFloat() * 0.35f
        val base = 0.15f + r.nextFloat() * 0.35f
        val gray = FloatArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val fx = x / n.toFloat(); val fy = y / n.toFloat()
            var v = base
            for (b in blobs) {
                val dx = fx - b[0]; val dy = fy - b[1]
                val d2 = (dx * dx + dy * dy) / (b[2] * b[2])
                v += b[3] * 0.55f * kotlin.math.exp(-d2 * 2f)
            }
            v += waveAmt * sin((fx * cos(angle) + fy * sin(angle)) * freq * 2 * PI.toFloat())
            gray[y * n + x] = v.coerceIn(0f, 1f)
        }
        return toBitmap(atkinson(gray, n, n), n, n)
    }
}

/** Coil transformation: album art as a one-bit dithered picture (used in offline-only mode). */
class DitherTransformation : Transformation() {
    override val cacheKey = "dither-1"
    override suspend fun transform(input: Bitmap, size: Size): Bitmap = Dither.picture(input)
}

/**
 * Shared playlists' covers: the site's picture redrawn with four of its own colours (its mean,
 * its median and its two commonest), Atkinson-dithered like the rest of Playa's art.
 */
object PaletteDither {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    private fun dist(a: Int, b: Int): Int {
        val r = (a shr 16 and 255) - (b shr 16 and 255); val g = (a shr 8 and 255) - (b shr 8 and 255); val bl = (a and 255) - (b and 255)
        return r * r + g * g + bl * bl
    }

    /**
     * The picture's palette, darkest first: the mean colour, the median colour (each channel's
     * median) and the two most common colours (pixels counted in bins of 16 levels a channel,
     * each bin standing for its pixels' average). A colour that would repeat one already taken
     * gives way to the next most common, so there are four different colours when the picture has them.
     */
    fun palette(px: IntArray): IntArray {
        if (px.isEmpty()) return intArrayOf(0xFF000000.toInt(), 0xFFEDEBE6.toInt())
        val n = px.size
        val mean = rgb((px.sumOf { (it shr 16 and 255).toLong() } / n).toInt(), (px.sumOf { (it shr 8 and 255).toLong() } / n).toInt(), (px.sumOf { (it and 255).toLong() } / n).toInt())
        fun median(shift: Int): Int { val v = IntArray(n) { px[it] shr shift and 255 }; v.sort(); return v[n / 2] }
        val median = rgb(median(16), median(8), median(0))
        // Bins of 16 levels a channel: count, and sums for each bin's average colour.
        val bins = HashMap<Int, LongArray>()
        for (c in px) {
            val k = (c shr 20 and 15) shl 8 or (c shr 12 and 15 shl 4) or (c shr 4 and 15)
            val b = bins.getOrPut(k) { LongArray(4) }
            b[0]++; b[1] += (c shr 16 and 255).toLong(); b[2] += (c shr 8 and 255).toLong(); b[3] += (c and 255).toLong()
        }
        val modes = bins.values.sortedByDescending { it[0] }.map { rgb((it[1] / it[0]).toInt(), (it[2] / it[0]).toInt(), (it[3] / it[0]).toInt()) }
        val out = mutableListOf<Int>()
        fun take(c: Int) = if (out.none { dist(it, c) < SAME }) { out += c; true } else false
        take(mean); take(median)
        var modesTaken = 0
        for (m in modes) { if (modesTaken == 2) break; if (take(m)) modesTaken++ }
        // A picture of fewer colours than that: keep the mean and median even if they repeat.
        if (out.size < 2) out += median
        return out.sortedBy { 2126 * (it shr 16 and 255) + 7152 * (it shr 8 and 255) + 722 * (it and 255) }.toIntArray()
    }

    /** Colours closer than this (squared distance, about 12 levels) count as the same. */
    private const val SAME = 12 * 12 * 3

    /** [px] ([w] wide) dithered to [pal]: every pixel becomes one of its colours. */
    fun dither(px: IntArray, w: Int, h: Int, pal: IntArray): IntArray {
        val r = FloatArray(px.size) { (px[it] shr 16 and 255).toFloat() }
        val g = FloatArray(px.size) { (px[it] shr 8 and 255).toFloat() }
        val b = FloatArray(px.size) { (px[it] and 255).toFloat() }
        val out = IntArray(px.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            var pick = pal[0]; var best = Float.MAX_VALUE
            for (c in pal) {
                val dr = r[i] - (c shr 16 and 255); val dg = g[i] - (c shr 8 and 255); val db = b[i] - (c and 255)
                val d = 0.3f * dr * dr + 0.59f * dg * dg + 0.11f * db * db
                if (d < best) { best = d; pick = c }
            }
            out[i] = pick
            val er = (r[i] - (pick shr 16 and 255)) / 8f; val eg = (g[i] - (pick shr 8 and 255)) / 8f; val eb = (b[i] - (pick and 255)) / 8f
            fun add(dx: Int, dy: Int) { val nx = x + dx; val ny = y + dy; if (nx in 0 until w && ny < h) { val j = ny * w + nx; r[j] += er; g[j] += eg; b[j] += eb } }
            add(1, 0); add(2, 0); add(-1, 1); add(0, 1); add(1, 1); add(0, 2)
        }
        return out
    }

    /**
     * The part of a [w]×[h] picture inside any plain border (a video's black bars, a cover on a
     * white card): left, top, right, bottom (exclusive). Each side is trimmed while its edge line
     * is nearly all one black or white, at most 40% of the picture from each side.
     */
    fun inner(px: IntArray, w: Int, h: Int): IntArray {
        // Only black or white lines count: a cover's own smooth background must stay.
        fun plain(cells: List<Int>): Boolean {
            val ref = cells[cells.size / 2]
            val lum = (2126 * (ref shr 16 and 255) + 7152 * (ref shr 8 and 255) + 722 * (ref and 255)) / 10000
            if (lum in 25..234) return false
            return cells.count { dist(it, ref) < 24 * 24 * 3 } >= cells.size * 97 / 100
        }
        var l = 0; var t = 0; var r = w; var b = h
        while (t < h * 2 / 5 && plain((l until r).map { px[t * w + it] })) t++
        while (b > h * 3 / 5 && plain((l until r).map { px[(b - 1) * w + it] })) b--
        while (l < w * 2 / 5 && plain((t until b).map { px[it * w + l] })) l++
        while (r > w * 3 / 5 && plain((t until b).map { px[it * w + r - 1] })) r--
        return intArrayOf(l, t, r, b)
    }

    /** [src] without plain borders, centre-cropped to a square of [n] pixels, dithered to its own colours. */
    fun picture(src0: Bitmap, n: Int = 96): Bitmap {
        // Find borders on a small copy, then cut them from the full picture.
        val probeW = minOf(160, src0.width); val probeH = (src0.height.toLong() * probeW / src0.width).toInt().coerceAtLeast(1)
        val probe = Bitmap.createScaledBitmap(src0, probeW, probeH, true).copy(Bitmap.Config.ARGB_8888, false)
        val pp = IntArray(probeW * probeH).also { probe.getPixels(it, 0, probeW, 0, 0, probeW, probeH) }
        val (l, t, r, b) = inner(pp, probeW, probeH).let { e -> listOf(e[0] * src0.width / probeW, e[1] * src0.height / probeH, e[2] * src0.width / probeW, e[3] * src0.height / probeH) }
        val src = Bitmap.createBitmap(src0, l, t, (r - l).coerceAtLeast(1), (b - t).coerceAtLeast(1))
        val side = minOf(src.width, src.height)
        val sq = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        val small = Bitmap.createScaledBitmap(sq, n, n, true).copy(Bitmap.Config.ARGB_8888, false)
        val px = IntArray(n * n).also { small.getPixels(it, 0, n, 0, 0, n, n) }
        return Bitmap.createBitmap(dither(px, n, n, palette(px)), n, n, Bitmap.Config.ARGB_8888)
    }
}
