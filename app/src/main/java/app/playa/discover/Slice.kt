package app.playa.discover

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import app.playa.online.NetGate
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext

/**
 * Decodes [seconds] of a track to mono samples at [SoundMath.RATE], from a third of the way in
 * (at most 45 s): intros are often unlike the rest. For a stream only that part is downloaded.
 */
object Slice {
    suspend fun decode(online: Boolean, seconds: Int = 30, open: (MediaExtractor) -> Unit): FloatArray? {
        val ex = MediaExtractor()
        try {
            open(ex)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            val startUs = if (durUs > (seconds + 20) * 1_000_000L) minOf(durUs / 3, 45_000_000L) else 0L
            if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val endUs = startUs + seconds * 1_000_000L
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floats = false
            val out = FloatArray(seconds * SoundMath.RATE + SoundMath.RATE)
            var n = 0
            // Down to the analysis rate by averaging blocks of input frames.
            var acc = 0.0; var accN = 0; var pos = 0.0
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(fmt, null, null, 0); codec.start()
                val info = MediaCodec.BufferInfo()
                var inDone = false; var outDone = false
                while (!outDone && n < out.size) {
                    coroutineContext.ensureActive()
                    // Android's extractor reads the stream itself, outside NetGate.
                    if (online) NetGate.check()
                    if (!inDone) {
                        val i = codec.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            val size = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (size < 0 || ex.sampleTime > endUs) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floats = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    } else if (o >= 0) {
                        val step = rate.toDouble() / SoundMath.RATE
                        val raw = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                        // Samples from before the slice (decoding starts at the key frame before it) are skipped.
                        if (info.size > 0 && info.presentationTimeUs >= startUs - 200_000) {
                            if (floats) {
                                val b = raw.asFloatBuffer(); val frames = b.remaining() / channels
                                for (f in 0 until frames) {
                                    var v = 0.0; for (c in 0 until channels) v += b.get(f * channels + c)
                                    acc += v / channels; accN++; pos += 1
                                    if (pos >= step) { if (n < out.size) out[n++] = (acc / accN).toFloat(); acc = 0.0; accN = 0; pos -= step }
                                }
                            } else {
                                val b = raw.asShortBuffer(); val frames = b.remaining() / channels
                                for (f in 0 until frames) {
                                    var v = 0.0; for (c in 0 until channels) v += b.get(f * channels + c) / 32768.0
                                    acc += v / channels; accN++; pos += 1
                                    if (pos >= step) { if (n < out.size) out[n++] = (acc / accN).toFloat(); acc = 0.0; accN = 0; pos -= step }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
            } finally { runCatching { codec.stop() }; codec.release() }
            return if (n < SoundMath.RATE * 5) null else out.copyOf(n)
        } finally { ex.release() }
    }
}
