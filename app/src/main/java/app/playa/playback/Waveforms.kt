package app.playa.playback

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
 * Peak envelopes for the waveform seek bar, [BINS] values in 0..1, cached on disk.
 * Local files are decoded on the phone. SoundCloud supplies its own waveform. Other streams are
 * decoded from the stream (one extra download) when the setting allows it.
 */
class Waveforms(private val ctx: Context, private val cached: (Track) -> android.os.ParcelFileDescriptor?, private val streams: () -> Boolean) {
    private val dir = File(ctx.cacheDir, "waves").apply { mkdirs() }
    private val memory = object : LinkedHashMap<String, FloatArray>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, FloatArray>) = size > 32
    }

    suspend fun get(t: Track): FloatArray? = withContext(Dispatchers.IO) {
        synchronized(memory) { memory[t.key] }?.let { return@withContext it }
        val f = File(dir, t.key.hashCode().toUInt().toString(16) + "-" + t.key.length + ".w2")
        val cached = runCatching { f.readBytes().let { b -> FloatArray(b.size) { (b[it].toInt() and 0xFF) / 255f } } }.getOrNull()
        val w = cached?.takeIf { it.size == BINS } ?: run {
            val made = runCatching { make(t) }.getOrNull() ?: return@withContext null
            f.writeBytes(ByteArray(made.size) { (made[it] * 255).toInt().toByte() })
            made
        }
        synchronized(memory) { memory[t.key] = w }
        w
    }

    private suspend fun make(t: Track): FloatArray? {
        if (!t.isOnline) return decode(online = false) { it.setDataSource(ctx, Uri.parse(t.uri), null) }
        // A cached stream is decoded like a file: nothing to download.
        cached(t)?.use { fd -> decode(online = false) { it.setDataSource(fd.fileDescriptor) } }?.let { return it }
        if (NetGate.offline) return null
        if (t.uri.contains("soundcloud.com")) soundcloud(t.uri)?.let { return it }
        if (!streams()) return null
        val pick = Online.resolveAudio(t.uri)
        if (!pick.progressive) return null
        return decode(online = true) { it.setDataSource(pick.url, mapOf("User-Agent" to NetGate.USER_AGENT)) }
    }

    /** SoundCloud's own waveform: the same data its player draws. */
    private fun soundcloud(pageUrl: String): FloatArray? {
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
        return resample(raw)
    }

    /** Decodes the whole track to PCM and keeps the loudest sample of each bin. */
    private suspend fun decode(online: Boolean, open: (MediaExtractor) -> Unit): FloatArray? {
        val ex = MediaExtractor()
        try {
            open(ex)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val durUs = fmt.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 } ?: return null
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            // Loudness (RMS) per bin, not peaks: loud modern masters peak near the top everywhere.
            val sums = DoubleArray(BINS); val counts = IntArray(BINS)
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
                        val bin = ((info.presentationTimeUs.toDouble() / durUs) * BINS).toInt().coerceIn(0, BINS - 1)
                        val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        // Every 8th sample is plenty for an envelope and keeps decoding quick.
                        var k = 0
                        while (k < buf.remaining()) { val v = buf.get(k) / 32768.0; sums[bin] += v * v; counts[bin]++; k += 8 }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
            } finally { runCatching { codec.stop() }; codec.release() }
            return normalise(FloatArray(BINS) { if (counts[it] == 0) 0f else sqrt(sums[it] / counts[it]).toFloat() })
        } finally { ex.release() }
    }

    companion object {
        const val BINS = 240

        fun resample(raw: FloatArray): FloatArray = normalise(FloatArray(BINS) { b ->
            val from = b * raw.size / BINS; val to = ((b + 1) * raw.size / BINS).coerceAtLeast(from + 1)
            (from until to.coerceAtMost(raw.size)).maxOfOrNull { raw[it] } ?: 0f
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
