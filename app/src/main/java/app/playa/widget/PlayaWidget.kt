package app.playa.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.KeyEvent
import android.widget.RemoteViews
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.playa.MainActivity
import app.playa.PlayaApp
import app.playa.R
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.playback.PlaybackService
import app.playa.playback.VlcPlayer
import app.playa.ui.isAudioItem
import app.playa.ui.loadAudioArt
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Home-screen widget: transparent, with the cover, title, artist and previous / play-pause / next. */
@UnstableApi
class PlayaWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val app = PlayaApp.get(ctx)
        render(ctx, app.player.currentTrack, app.player.playWhenReady, null)
        refresh(ctx, app.player)
    }

    companion object {
        private var lastKey: String? = null
        private var lastArt: Bitmap? = null

        /** Keeps the widget in step with the player. Called once, when the player is created. */
        fun follow(app: PlayaApp, p: VlcPlayer) {
            p.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                            Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) refresh(app, p)
                }
            })
        }

        fun refresh(ctx: Context, p: VlcPlayer) {
            val app = PlayaApp.get(ctx)
            val t = p.currentTrack
            val playing = p.playWhenReady
            if (t?.key == lastKey) return render(ctx, t, playing, lastArt)
            render(ctx, t, playing, null)
            app.scope.launch {
                val art = t?.let { runCatching { artFor(ctx, it) }.getOrNull() }
                lastKey = t?.key; lastArt = art
                render(ctx, p.currentTrack, p.playWhenReady, art)
            }
        }

        private suspend fun artFor(ctx: Context, t: Track): Bitmap? = withContext(Dispatchers.IO) {
            val u = t.artUri ?: return@withContext null
            val uri = Uri.parse(u)
            if (isAudioItem(uri.scheme, uri.authority, uri.path)) return@withContext loadAudioArt(ctx, uri, 256)
            if (NetGate.offline) return@withContext null
            val req = ImageRequest.Builder(ctx).data(u).size(256).allowHardware(false).build()
            (SingletonImageLoader.get(ctx).execute(req) as? SuccessResult)?.image?.toBitmap()
        }

        private fun render(ctx: Context, t: Track?, playing: Boolean, art: Bitmap?) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, PlayaWidget::class.java))
            if (ids.isEmpty()) return
            val v = RemoteViews(ctx.packageName, R.layout.widget)
            v.setTextViewText(R.id.w_title, t?.title ?: "Playa")
            v.setTextViewText(R.id.w_artist, t?.artist ?: "Nothing playing")
            if (art != null) v.setImageViewBitmap(R.id.w_art, art) else v.setImageViewResource(R.id.w_art, R.drawable.ic_clef)
            v.setImageViewResource(R.id.w_play, if (playing) R.drawable.w_pause else R.drawable.w_play)
            v.setOnClickPendingIntent(R.id.w_prev, key(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
            v.setOnClickPendingIntent(R.id.w_play, key(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            v.setOnClickPendingIntent(R.id.w_next, key(ctx, KeyEvent.KEYCODE_MEDIA_NEXT))
            val open = Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_NOW_PLAYING, true)
            v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            mgr.updateAppWidget(ids, v)
        }

        /** A media-button press delivered to the session service, which Media3 routes to the player. */
        private fun key(ctx: Context, code: Int): PendingIntent {
            val i = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(ctx, PlaybackService::class.java)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, code))
            return PendingIntent.getService(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}
