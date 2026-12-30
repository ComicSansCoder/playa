package app.playa.playback

import kotlinx.coroutines.launch
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.schabi.newpipe.extractor.services.soundcloud.SoundcloudParsingHelper
import java.io.File
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt

/**
 * Peak envelopes for the waveforms, a value in 0..1 for every [POINT_MS] of the song, cached on disk.
 * Local files are decoded on the phone. SoundCloud supplies its own waveform. Other streams are
 * decoded from the stream (one extra download) when the setting allows it.
 */
class Waveforms(private val ctx: Context, private val cached: (Track) -> android.os.ParcelFileDescriptor?, private val streams: () -> Boolean) {
    private val dir = File(ctx.cacheDir, "waves").apply { mkdirs() }
    init { // Those made before 1.9.5 had 240 points whatever the length: too few to slide past. They're made again as songs play.
        kotlin.concurrent.thread(name = "old waves") { dir.listFiles()?.filter { !it.name.endsWith(KIND) }?.forEach { it.delete() } } }
    private val memory = object : LinkedHashMap<String, FloatArray>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, FloatArray>) = size > 32
    }

    /** A song being read: what's known of it so far, for whoever is showing it. */
    private class Making { val soFar = kotlinx.coroutines.flow.MutableStateFlow<FloatArray?>(null); var users = 0; var job: kotlinx.coroutines.Job? = null }
    private val makings = HashMap<String, Making>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * Shows [t]'s waveform with [show], filling in as the song is read (an hour of it takes minutes),
     * until this is cancelled. Two places showing one song read it once; with none left the reading stops.
     */
    suspend fun follow(t: Track, show: (FloatArray?) -> Unit) {
        val m = synchronized(makings) { makings.getOrPut(t.key) { Making().also { m -> m.job = scope.launch { runCatching { get(t) { m.soFar.value = it } }.getOrNull()?.let { m.soFar.value = it } } } }.also { it.users++ } }
        try { m.soFar.collect { show(it) } } finally { synchronized(makings) { if (--m.users == 0) { m.job?.cancel(); makings.remove(t.key) } } }
    }

    private suspend fun get(t: Track, part: (FloatArray) -> Unit): FloatArray? = withContext(Dispatchers.IO) {
        synchronized(memory) { memory[t.key] }?.let { return@withContext it }
        val f = File(dir, t.key.hashCode().toUInt().toString(16) + "-" + t.key.length + KIND)
        val cached = runCatching { f.readBytes().let { b -> FloatArray(b.size) { (b[it].toInt() and 0xFF) / 255f } } }.getOrNull()
        val w = cached?.takeIf { it.size > 1 } ?: run {
            val made = try { make(t, part) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null } ?: return@withContext null
            f.writeBytes(ByteArray(made.size) { (made[it] * 255).toInt().toByte() })
            made
        }
        synchronized(memory) { memory[t.key] = w }
        w
    }

    private suspend fun make(t: Track, part: (FloatArray) -> Unit): FloatArray? {
        if (!t.isOnline) return decode(online = false, part) { it.setDataSource(ctx, Uri.parse(t.uri), null) }
        // A cached stream is decoded like a file: nothing to download.
        cached(t)?.use { fd -> decode(online = false, part) { it.setDataSource(fd.fileDescriptor) } }?.let { return it }
        if (NetGate.offline) return null
        if (t.uri.contains("soundcloud.com")) soundcloud(t.uri, t.durationMs)?.let { return it }
        if (!streams()) return null
        val pick = Online.resolveAudio(t)
        if (!pick.progressive) return null
        return decode(online = true, part) { it.setDataSource(pick.url, mapOf("User-Agent" to NetGate.USER_AGENT)) }
    }

    /** SoundCloud's own waveform: the same data its player draws. */
    private fun soundcloud(pageUrl: String, ms: Long): FloatArray? {
        Online.init()
        val id = SoundcloudParsingHelper.clientId()
        fun get(u: String) = NetGate.client.newCall(okhttp3.Request.Builder().url(u).header("User-Agent", NetGate.USER_AGENT).build())
            .execute().use { if (it.isSuccessful) it.body.string() else null }
        val track = get("https://api-v2.soundcloud.com/resolve?url=${java.net.URLEncoder.encode(pageUrl, "UTF-8")}&client_id=$id") ?: return null
        val waveUrl = JSONObject(track).optString("waveform_url").ifBlank { return null }
        val w = JSONObject(get(waveUrl) ?: return null)
        val samples = w.optJSONArray("samples") ?: return null
        val h = w.optDouble("height", 140.0).toFloat()
        val raw = FloatArray(samples.length()) { samples.optDouble(it).toFloat() / h }
        if (raw.size < 2) return null
        return resample(raw, points(ms))
    }

    /** Decodes the whole track to PCM and keeps the loudest sample of each bin. */
    private suspend fun decode(online: Boolean, part: (FloatArray) -> Unit, open: (MediaExtractor) -> Unit): FloatArray? {
        val ex = MediaExtractor()
        try {
            open(ex)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val durUs = fmt.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 } ?: return null
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            // Loudness (RMS) per bin, not peaks: loud modern masters peak near the top everywhere.
            val n0 = points(durUs / 1000)
            val sums = DoubleArray(n0); val counts = IntArray(n0)
            var told = System.nanoTime()
            fun level() = FloatArray(n0) { if (counts[it] == 0) 0f else sqrt(sums[it] / counts[it]).toFloat() }
            try {
                codec.configure(fmt, null, null, 0); codec.start()
                val info = MediaCodec.BufferInfo()
                var inDone = false; var outDone = false
                while (!outDone) {
                    coroutineContext.ensureActive()
                    // Android's extractor reads the stream itself, outside NetGate.
                    if (online) NetGate.check()
                    if (!inDone) {
                        val i = codec.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5_000)
                    if (o >= 0) {
                        val bin = ((info.presentationTimeUs.toDouble() / durUs) * n0).toInt().coerceIn(0, n0 - 1)
                        val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        // Every 8th sample is plenty for an envelope and keeps decoding quick.
                        var k = 0
                        while (k < buf.remaining()) { val v = buf.get(k) / 32768.0; sums[bin] += v * v; counts[bin]++; k += 8 }
                        codec.releaseOutputBuffer(o, false)
                        // Now and then, what there is so far: against its own loudest, the rest still flat.
                        if (System.nanoTime() - told > 1_500_000_000L && bin > 20) { told = System.nanoTime(); val l = level(); val done = normalise(l.copyOf(bin)); part(FloatArray(n0) { i -> if (i < bin) done[i] else 0f }) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
            } finally { runCatching { codec.stop() }; codec.release() }
            return normalise(level())
        } finally { ex.release() }
    }

    companion object {
        const val POINT_MS = 750
        private const val KIND = ".w3"
        /** How many points a song of [ms] has: at least enough to look like something, at most four hours' worth. */
        fun points(ms: Long): Int = (ms / POINT_MS).toInt().coerceIn(8, 19_200)

        /** [raw] with [n] points: the loudest of what each covers, or between two where there's more to show than was given. */
        fun resample(raw: FloatArray, n: Int): FloatArray = normalise(FloatArray(n) { b ->
            if (n > raw.size) { val x = b * (raw.size - 1f) / (n - 1); val i = x.toInt().coerceAtMost(raw.size - 2); raw[i] + (raw[i + 1] - raw[i]) * (x - i) }
            else { val from = (b.toLong() * raw.size / n).toInt(); val to = ((b + 1L) * raw.size / n).toInt().coerceAtLeast(from + 1); (from until to.coerceAtMost(raw.size)).maxOfOrNull { raw[it] } ?: 0f }
        })

        /**
         * Spreads the envelope between its quiet floor and loud ceiling (5th and 98th percentiles),
         * so the shape shows the track's dynamics, as SoundCloud's does.
         */
        fun normalise(p: FloatArray): FloatArray {
            val sorted = p.sorted()
            val hi = sorted[(sorted.size * 0.98).toInt().coerceAtMost(sorted.size - 1)].takeIf { it > 0f } ?: return p
            val lo = sorted[(sorted.size * 0.05).toInt()] * 0.6f
            return FloatArray(p.size) { (((p[it] - lo) / (hi - lo)).coerceIn(0f, 1f) * 0.92f + 0.08f) }
        }
    }
}
