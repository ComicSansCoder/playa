package app.playa.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import coil3.ImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options

/** True for an audio file in a folder the user chose (a document URI), whose cover is inside the file. */
fun isAudioItem(scheme: String?, authority: String?, path: String?) =
    scheme == "content" && authority != null && authority != "media" && path?.contains("/document/") == true

/** The cover embedded in an audio file, scaled down to about [px]. */
fun loadAudioArt(ctx: Context, uri: android.net.Uri, px: Int = 640): Bitmap {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(ctx, uri)
        // Android doesn't find covers in WAV, AIFF and the like; jaudiotagger does.
        val bytes = r.embeddedPicture ?: runCatching { app.playa.tagger.TagWriter(ctx).peek(uri)?.second }.getOrNull() ?: error("No cover in this file")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("Unreadable cover")
    } finally { r.release() }
}

/** Lets Coil show the embedded cover of a local audio file. */
class AudioArtFetcher(private val ctx: Context, private val uri: Uri) : Fetcher {
    override suspend fun fetch(): FetchResult =
        ImageFetchResult(loadAudioArt(ctx, android.net.Uri.parse(uri.toString())).asImage(), true, DataSource.DISK)

    class Factory(private val ctx: Context) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (isAudioItem(data.scheme, data.authority, data.path)) AudioArtFetcher(ctx, data) else null
    }
}
