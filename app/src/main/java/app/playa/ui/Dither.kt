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
