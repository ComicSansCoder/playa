package app.playa.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.playa.data.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sign

/**
 * The needle on the record: what's heard while a song is moved by hand. It follows the hand's
 * direction, and its speed as far as an ear can: a finger crosses a minute of music in a second, which
 * played for real would be a squeak, so the faster it goes the less it's sped up, and the needle
 * hops along to keep up. Only the arithmetic; [Scratch] feeds it and plays it.
 */
class Needle(private val rate: Int, /** The song's sound at a place (in samples), or null where it isn't read yet. */ private val sound: (Long) -> Float?) {
    private var needle = 0.0
    private var hand = 0.0
    private var speed = 0.0
    private var loud = 0f
    /** Hopping: the old place fades out while the new one fades in. */
    private var from = 0.0
    private var hop = 0

    fun put(at: Double) { needle = at; hand = at; speed = 0.0; loud = 0f; hop = 0 }

    /** The next stretch of sound, with the hand at [to] (in samples) by its end. */
    fun turn(out: FloatArray, to: Double) {
        val v = (to - hand) / out.size
        hand = to
        // The hand's moves come in steps, sixty or so a second: evened out.
        speed += (v - speed) * 0.4
        val r = audible(speed)
        val still = abs(speed) < 0.03
        if (hop == 0 && abs(hand - needle) > rate * 0.3) { from = needle; needle = hand; hop = HOP }
        val aim = if (still) 0f else 0.9f
        for (i in out.indices) {
            loud += (aim - loud) * 0.004f
            var s = at(needle)
            if (hop > 0) { val k = hop / HOP.toFloat(); s = s * (1 - k) + at(from) * k; from += r; hop-- }
            out[i] = s * loud
            needle += r
        }
    }

    private fun at(x: Double): Float {
        if (x < 0) return 0f
        val i = x.toLong(); val k = (x - i).toFloat()
        val a = sound(i) ?: return 0f; val b = sound(i + 1) ?: a
        return a + (b - a) * k
    }

    companion object {
        private const val HOP = 256
        /** How fast it sounds when the hand moves the song at [v] times its own speed: 20 times is under 4, 100 times about 5. */
        fun audible(v: Double): Double { val a = abs(v); return sign(v) * if (a <= 1) a else 1 + 0.9 * ln(a) }
    }
}

/** Plays the song under the finger while it's dragged. For files and cached streams: anything else would have to be fetched first. */
class Scratch(private val ctx: Context, private val scope: CoroutineScope, private val cached: (Track) -> ParcelFileDescriptor?) {
    @Volatile private var hand = 0f      // where the finger has the song, in ms
    @Volatile private var ahead = 1
    private val pieces = ConcurrentHashMap<Int, ShortArray>()
    private var play: Job? = null
    private var read: Job? = null
    var on = false; private set

    private var of: String? = null
    private var touched = 0L

    /** A finger is on the song at [ms]: it's read from there, to be heard at once if it's moved. False if this song can't be read here and now. */
    fun ready(t: Track, ms: Float): Boolean {
        stop()
        val fd = if (t.isOnline) cached(t) ?: return false else null
        hand = ms; of = t.key; touched = System.nanoTime()
        read = scope.launch(Dispatchers.IO) { fd.use { runCatching { reading(t, it) }.onFailure { e -> if (e !is kotlinx.coroutines.CancellationException) android.util.Log.w("Playa", "scratch: $e") } } }
        return true
    }

    /** It's being moved: the needle is on. False if it isn't [ready]. */
    fun start(t: Track): Boolean {
        if (of != t.key || read == null) return false
        on = true
        play = scope.launch(Dispatchers.Default) { runCatching { playing() }.onFailure { e -> if (e !is kotlinx.coroutines.CancellationException) android.util.Log.w("Playa", "scratch: $e") } }
        return true
    }

    fun move(ms: Float) { if (!on) return; if (ms != hand) ahead = if (ms > hand) 1 else -1; hand = ms }

    fun stop() { on = false; play?.cancel(); read?.cancel(); play = null; read = null; of = null; pieces.clear() }

    private suspend fun playing() {
        val size = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT).coerceAtLeast(BLOCK * 4 * 2)
        val out = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setBufferSizeInBytes(size).setTransferMode(AudioTrack.MODE_STREAM).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
        try {
            val needle = Needle(RATE) { i -> pieces[(i / PIECE).toInt()]?.let { p -> val k = (i % PIECE).toInt(); if (k < p.size) p[k] / 32768f else 0f } }
            needle.put(hand / 1000.0 * RATE)
            val block = FloatArray(BLOCK)
            out.play()
            var loudest = 0f
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                needle.turn(block, hand / 1000.0 * RATE)
                if (app.playa.BuildConfig.DEBUG) block.forEach { loudest = maxOf(loudest, abs(it)) }
                // Waits for room: that's what keeps time here.
                out.write(block, 0, block.size, AudioTrack.WRITE_BLOCKING)
            }
            if (app.playa.BuildConfig.DEBUG) android.util.Log.i("PlayaScratch", "loudest $loudest")
        } finally { runCatching { out.pause(); out.flush() }; out.release(); if (app.playa.BuildConfig.DEBUG) android.util.Log.i("PlayaScratch", "over, ${pieces.size} pieces") }
    }

    /** Keeps the song read around the finger, a little further the way it's going. */
    private suspend fun reading(t: Track, fd: ParcelFileDescriptor?) {
        val ex = MediaExtractor()
        try {
            if (fd != null) ex.setDataSource(fd.fileDescriptor) else ex.setDataSource(ctx, Uri.parse(t.uri), null)
            val n = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return
            ex.selectTrack(n)
            val fmt = ex.getTrackFormat(n)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(fmt, null, null, 0); codec.start()
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val here = (hand / 1000.0 * RATE / PIECE).toInt()
                    val next = listOf(here, here + ahead, here - ahead, here + 2 * ahead).firstOrNull { it >= 0 && !pieces.containsKey(it) }
                    if (next == null) { delay(8); continue }
                    pieces[next] = piece(ex, codec, next)
                    if (app.playa.BuildConfig.DEBUG && pieces.size == 1) android.util.Log.i("PlayaScratch", "first piece ${(System.nanoTime() - touched) / 1_000_000} ms after the touch")
                    if (pieces.size > 14) pieces.keys.sortedByDescending { abs(it - here) }.take(pieces.size - 12).forEach { pieces.remove(it) }
                }
            } finally { runCatching { codec.stop() }; codec.release() }
        } finally { ex.release() }
    }

    /** Piece [k] of the song as plain sound, one channel at [RATE]. */
    private suspend fun piece(ex: MediaExtractor, codec: MediaCodec, k: Int): ShortArray {
        val out = ShortArray(PIECE)
        val startUs = k.toLong() * PIECE * 1_000_000 / RATE; val endUs = startUs + PIECE * 1_000_000L / RATE
        ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); codec.flush()
        val info = MediaCodec.BufferInfo()
        var inDone = false; var idle = 0
        while (idle < 40) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!inDone) { val i = codec.dequeueInputBuffer(0)
                if (i >= 0) { val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true } else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() } } }
            val o = codec.dequeueOutputBuffer(info, 2_000)
            if (o < 0) { idle++; continue }
            idle = 0
            val f = codec.outputFormat
            val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); val ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val b = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer(); val frames = b.remaining() / ch
            // Which of the piece's samples this buffer covers, each taken from the nearest moment in it.
            val first = (((info.presentationTimeUs - startUs) * RATE + 999_999) / 1_000_000).coerceAtLeast(0).toInt()
            var s = first
            while (s < PIECE) {
                val fr = (((startUs + s * 1_000_000L / RATE) - info.presentationTimeUs) * rate / 1_000_000).toInt()
                if (fr >= frames) break
                if (fr >= 0) { var sum = 0; for (c in 0 until ch) sum += b.get(fr * ch + c); out[s] = (sum / ch).toShort() }
                s++
            }
            val end = info.presentationTimeUs + frames * 1_000_000L / rate
            val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            codec.releaseOutputBuffer(o, false)
            if (last || end >= endUs) break
        }
        return out
    }

    private companion object {
        const val RATE = 32_000
        /** Two seconds. */
        const val PIECE = RATE * 2
        const val BLOCK = 512
    }
}
