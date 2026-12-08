package app.playa.discover

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What a slice of a track sounds like, measured on the phone: tempo, key, the balance of its 12
 * pitch classes (harmony), loudness and brightness. Rough measures, good enough to tell a slow
 * dark minor-key track from a fast bright major-key one; not a melody matcher.
 */
data class Sound(
    val bpm: Double,
    /** Key root, 0 = C … 11 = B. */
    val key: Int,
    val minor: Boolean,
    /** How clearly the music sits in that key, 0..1 (low for drones, noise, atonal music). */
    val keyClarity: Double,
    /** Average strength of each pitch class, C first, summing to 1. */
    val chroma: List<Double>,
    /** Loudness, dB below full scale (−60..0). */
    val loudness: Double,
    /** Spectral centroid, Hz: higher is brighter. */
    val brightness: Double,
)

object SoundMath {
    /** Analysis runs at this rate; music's tempo, key and colour are all well below its limit. */
    const val RATE = 11025

    /** Measures mono [pcm] at [RATE]. Null if there's too little or it's silent. */
    fun analyse(pcm: FloatArray): Sound? {
        if (pcm.size < RATE * 5) return null
        var sq = 0.0
        for (v in pcm) sq += v * v
        val rms = sqrt(sq / pcm.size)
        if (rms < 1e-4) return null
        val (onsets, centroid) = onsetsAndCentroid(pcm)
        val chroma = chroma(pcm)
        val (key, minor, clarity) = key(chroma)
        return Sound(
            bpm = tempo(onsets, RATE.toDouble() / ONSET_HOP),
            key = key, minor = minor, keyClarity = clarity,
            chroma = chroma.toList(),
            loudness = (20 * log10(rms)).coerceIn(-60.0, 0.0),
            brightness = centroid,
        )
    }

    // ---------- Building blocks ----------

    private const val ONSET_N = 1024
    private const val ONSET_HOP = 256
    private const val CHROMA_N = 4096
    private const val CHROMA_HOP = 2048

    /** Hann window of [n] points. */
    private fun hann(n: Int) = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }

    /** In-place radix-2 FFT; [re] and [im] have a power-of-two length. */
    fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = a + len / 2
                    val xr = re[b] * cr - im[b] * ci; val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Magnitude spectrum (first half) of the frame of [n] samples at [from]. */
    private fun spectrum(pcm: FloatArray, from: Int, n: Int, win: DoubleArray): DoubleArray {
        val re = DoubleArray(n) { if (from + it < pcm.size) pcm[from + it] * win[it] else 0.0 }
        val im = DoubleArray(n)
        fft(re, im)
        return DoubleArray(n / 2) { sqrt(re[it] * re[it] + im[it] * im[it]) }
    }

    /**
     * Onset strength per hop (how much new sound starts: rises in log-magnitude, summed over
     * frequencies) and the average spectral centroid in Hz.
     */
    private fun onsetsAndCentroid(pcm: FloatArray): Pair<DoubleArray, Double> {
        val win = hann(ONSET_N)
        val frames = (pcm.size - ONSET_N) / ONSET_HOP + 1
        val out = DoubleArray(frames)
        var prev: DoubleArray? = null
        var centroidSum = 0.0; var centroidW = 0.0
        for (f in 0 until frames) {
            val mag = spectrum(pcm, f * ONSET_HOP, ONSET_N, win)
            val log = DoubleArray(mag.size) { ln(1 + 100 * mag[it]) }
            var flux = 0.0
            prev?.let { p -> for (k in log.indices) { val d = log[k] - p[k]; if (d > 0) flux += d } }
            out[f] = flux
            prev = log
            var num = 0.0; var den = 0.0
            for (k in mag.indices) { num += k * mag[k]; den += mag[k] }
            if (den > 0) { centroidSum += (num / den) * RATE / ONSET_N * den; centroidW += den }
        }
        return out to (if (centroidW > 0) centroidSum / centroidW else 0.0)
    }

    /**
     * Beats per minute from the onset strengths ([fps] values a second): the lag at which the
     * onsets best repeat, between 60 and 200 BPM, gently favouring tempos near 120 (where a
     * half- or double-speed reading is otherwise as likely as the right one).
     */
    fun tempo(onsets: DoubleArray, fps: Double): Double {
        if (onsets.size < 16) return 0.0
        // Take away the local average so steady loudness doesn't count as rhythm.
        val w = (fps * 0.5).roundToInt().coerceAtLeast(1)
        val o = DoubleArray(onsets.size) { i ->
            var s = 0.0; var c = 0
            for (j in (i - w).coerceAtLeast(0)..(i + w).coerceAtMost(onsets.size - 1)) { s += onsets[j]; c++ }
            (onsets[i] - s / c).coerceAtLeast(0.0)
        }
        val minLag = (fps * 60 / 200).toInt().coerceAtLeast(1)
        val maxLag = (fps * 60 / 60).roundToInt().coerceAtMost(o.size / 2)
        if (maxLag <= minLag + 1) return 0.0
        val ac = DoubleArray(maxLag + 2)
        for (lag in minLag - 1..maxLag + 1) {
            if (lag < 1) continue
            var s = 0.0
            for (i in 0 until o.size - lag) s += o[i] * o[i + lag]
            ac[lag] = s / (o.size - lag)
        }
        var best = -1; var bestScore = 0.0
        for (lag in minLag..maxLag) {
            val bpm = 60 * fps / lag
            val prior = exp(-0.5 * (log2(bpm / 120.0) / 0.9).let { it * it })
            val score = ac[lag] * prior
            if (score > bestScore) { bestScore = score; best = lag }
        }
        if (best < 0) return 0.0
        // Between whole lags: fit a parabola through the peak and its neighbours.
        val a = ac[best - 1]; val b = ac[best]; val c = ac[best + 1]
        val den = a - 2 * b + c
        val shift = if (den < 0) (0.5 * (a - c) / den).coerceIn(-0.5, 0.5) else 0.0
        return 60 * fps / (best + shift)
    }

    /** Average strength of each pitch class (C = 0) from 55 Hz to 1.76 kHz, summing to 1. */
    fun chroma(pcm: FloatArray): DoubleArray {
        val win = hann(CHROMA_N)
        val c = DoubleArray(12)
        val binHz = RATE.toDouble() / CHROMA_N
        val lo = (55 / binHz).toInt().coerceAtLeast(1); val hi = (1760 / binHz).toInt()
        val pc = IntArray(hi + 1) { k -> if (k < lo) -1 else ((12 * log2(k * binHz / 440.0)).roundToInt() + 9).mod(12) }
        var from = 0
        while (from + CHROMA_N <= pcm.size) {
            val mag = spectrum(pcm, from, CHROMA_N, win)
            // Each frame counts the same, loud or quiet.
            var total = 0.0
            for (k in lo..hi) total += mag[k]
            if (total > 0) for (k in lo..hi) c[pc[k]] += mag[k] / total
            from += CHROMA_HOP
        }
        val sum = c.sum()
        return if (sum > 0) DoubleArray(12) { c[it] / sum } else DoubleArray(12) { 1.0 / 12 }
    }

    // Krumhansl–Kessler key profiles.
    private val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    private fun correlation(x: DoubleArray, y: DoubleArray, shift: Int): Double {
        val mx = x.average(); val my = y.average()
        var n = 0.0; var dx = 0.0; var dy = 0.0
        for (i in 0 until 12) {
            val a = x[(i + shift) % 12] - mx; val b = y[i] - my
            n += a * b; dx += a * a; dy += b * b
        }
        return if (dx > 0 && dy > 0) n / sqrt(dx * dy) else 0.0
    }

    /** Best-fitting key: (root, minor, clarity 0..1). */
    fun key(chroma: DoubleArray): Triple<Int, Boolean, Double> {
        var best = Triple(0, false, -2.0)
        for (root in 0 until 12) for (minor in listOf(false, true)) {
            val r = correlation(chroma, if (minor) MINOR else MAJOR, root)
            if (r > best.third) best = Triple(root, minor, r)
        }
        return Triple(best.first, best.second, best.third.coerceIn(0.0, 1.0))
    }

    // ---------- Comparing ----------

    /** Place of a key on the circle of fifths (0..11); a minor key shares its relative major's place. */
    fun fifths(key: Int, minor: Boolean): Int = ((if (minor) key + 3 else key) * 7).mod(12)

    /** How well two keys sit together: 1 for the same key, a little less for relative major/minor, falling with distance on the circle of fifths. */
    fun keyMatch(a: Sound, b: Sound): Double {
        val d = abs(fifths(a.key, a.minor) - fifths(b.key, b.minor)).let { minOf(it, 12 - it) }
        val raw = (1.0 - d / 3.0).coerceAtLeast(0.0) - if (a.minor != b.minor) 0.1 else 0.0
        // An unclear key says little either way.
        val trust = minOf(a.keyClarity, b.keyClarity).coerceIn(0.0, 1.0)
        return 0.5 + (raw.coerceAtLeast(0.0) - 0.5) * trust
    }

    /** Tempo closeness, counting half and double time as the same feel. */
    fun tempoMatch(a: Double, b: Double): Double {
        if (a <= 0 || b <= 0) return 0.5
        val d = listOf(b, b * 2, b / 2).minOf { abs(log2(a / it)) }
        return exp(-(d / 0.08).let { it * it })
    }

    fun cosine(x: List<Double>, y: List<Double>): Double {
        var n = 0.0; var dx = 0.0; var dy = 0.0
        for (i in x.indices) { n += x[i] * y[i]; dx += x[i] * x[i]; dy += y[i] * y[i] }
        return if (dx > 0 && dy > 0) n / sqrt(dx * dy) else 0.0
    }

    /** How alike two tracks sound, 0..1. */
    fun similarity(a: Sound, b: Sound): Double {
        val tempo = tempoMatch(a.bpm, b.bpm)
        // Pitch-class balances are all positive, so even unrelated music scores ~0.7: stretch that.
        val harmony = 0.5 * keyMatch(a, b) + 0.5 * ((cosine(a.chroma, b.chroma) - 0.7) / 0.3).coerceIn(0.0, 1.0)
        val loud = exp(-((a.loudness - b.loudness) / 6.0).let { it * it })
        val bright = if (a.brightness > 0 && b.brightness > 0) exp(-(log2(a.brightness / b.brightness) / 0.5).let { it * it }) else 0.5
        return 0.3 * tempo + 0.35 * harmony + 0.2 * loud + 0.15 * bright
    }
}
