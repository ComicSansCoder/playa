package app.playa.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.File

/** The user's own pictures for their playlists ("pl:12", "auto:most"): square copies of what they chose, kept by Playa. */
class Pictures(ctx: Context) {
    private val resolver = ctx.contentResolver
    private val dir = File(ctx.filesDir, "pictures").apply { mkdirs() }
    private fun name(key: String) = key.map { if (it.isLetterOrDigit() || it == '-') it.toString() else "%" + "%04x".format(it.code) }.joinToString("").take(200) + ".jpg"
    private fun file(key: String) = File(dir, name(key))
    private val _made = MutableStateFlow(dir.listFiles().orEmpty().associate { it.name to it.lastModified() })
    /** Which lists have one (by file name), and when it was put there: what's drawn follows it. */
    val made: StateFlow<Map<String, Long>> = _made
    private val kept = android.util.LruCache<String, ImageBitmap>(24)

    fun has(key: String) = name(key) in _made.value
    fun at(key: String): Long = _made.value[name(key)] ?: 0

    /** [key]'s picture, or [dithered] to one bit (offline); null if it has none. */
    fun of(key: String, dithered: Boolean): ImageBitmap? {
        val at = _made.value[name(key)] ?: return null
        return kept.get("$key/$at/$dithered") ?: bitmap(key, dithered)?.asImageBitmap()?.also { kept.put("$key/$at/$dithered", it) }
    }
    fun bitmap(key: String, dithered: Boolean): Bitmap? = BitmapFactory.decodeFile(file(key).path)?.let { if (dithered) Dither.picture(it) else it }

    /** Takes a picture from anywhere the user picked it. Blocking; throws if it isn't one. */
    fun put(key: String, from: Uri) {
        val whole = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, from)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // A phone's photo is fifty megapixels: read small enough, but not smaller than it's kept.
            val short = minOf(info.size.width, info.size.height)
            if (short > SIDE) d.setTargetSize((info.size.width.toLong() * SIDE / short).toInt().coerceAtLeast(1), (info.size.height.toLong() * SIDE / short).toInt().coerceAtLeast(1))
        }
        val side = minOf(whole.width, whole.height)
        val sq = Bitmap.createBitmap(whole, (whole.width - side) / 2, (whole.height - side) / 2, side, side)
        put(key, ByteArrayOutputStream().also { sq.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray())
    }

    /** A picture as it was kept before (from a backup). */
    fun put(key: String, jpeg: ByteArray) {
        require(BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, it) }.outWidth in 1..4096) { "That isn't a picture" }
        val tmp = File(dir.parentFile, "picture.tmp"); tmp.writeBytes(jpeg); check(tmp.renameTo(file(key)))
        _made.update { it + (name(key) to System.nanoTime()) }
    }
    fun bytes(key: String): ByteArray? = file(key).takeIf { it.exists() }?.readBytes()
    fun remove(key: String) { file(key).delete(); _made.update { it - name(key) } }

    private companion object { const val SIDE = 640 }
}
