package app.playa.playback

import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import app.playa.MainActivity
import app.playa.PlayaApp
import app.playa.online.NetGate
import app.playa.online.OfflineException
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@UnstableApi
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(androidx.media3.session.DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(app.playa.R.drawable.ic_clef) })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).putExtra(app.playa.Incoming.NOW_PLAYING, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val app = PlayaApp.get(this)
        session = MediaLibrarySession.Builder(this, app.player, SessionGuard(AutoLibrary(app)))
            .setSessionActivity(open)
            .setBitmapLoader(GatedBitmapLoader(this, DataSourceBitmapLoader.Builder(this).build()))
            .build()
    }

    override fun onGetSession(info: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.release()   // the player itself lives on in PlayaApp
        session = null
        super.onDestroy()
    }
}

/** Notification artwork must respect offline-only mode too. */
@UnstableApi
private class GatedBitmapLoader(private val ctx: android.content.Context, private val d: BitmapLoader) : BitmapLoader {
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    override fun supportsMimeType(mimeType: String) = d.supportsMimeType(mimeType)
    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = d.decodeBitmap(data)
    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
        when {
            NetGate.offline && uri.scheme?.startsWith("http") == true -> Futures.immediateFailedFuture(OfflineException())
            app.playa.ui.isAudioItem(uri.scheme, uri.authority, uri.path) ->
                com.google.common.util.concurrent.MoreExecutors.listeningDecorator(io).submit<Bitmap> { app.playa.ui.loadAudioArt(ctx, uri, 512) }
            else -> d.loadBitmap(uri)
        }
}
