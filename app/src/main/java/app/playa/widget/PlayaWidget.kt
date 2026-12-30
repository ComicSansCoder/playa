package app.playa.widget

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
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
        shown = null   // a new one on the screen has nothing drawn yet
        refresh(ctx, app.player)
    }

    override fun onReceive(ctx: Context, i: Intent) {
        super.onReceive(ctx, i)
        if (i.action != PRESS) return
        val done = goAsync()
        PlayaApp.get(ctx).scope.launch { try { press(ctx.applicationContext, i.getIntExtra(PRESS, 0)) } finally { done?.finish() } }
    }

    companion object {
        /** What's on the widget now: an update that would change nothing isn't sent, since each one flickers. */
        private data class Shown(val key: String?, val title: String?, val artist: String?, val playing: Boolean, val art: Bitmap?)
        private var shown: Shown? = null
        /** The last cover, and the song it's of. */
        private var art: Pair<String, Bitmap?>? = null
        private var job: kotlinx.coroutines.Job? = null

        /** Keeps the widget in step with the player. Called once, when the player is created. */
        fun follow(app: PlayaApp, p: VlcPlayer) {
            p.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                            Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) refresh(app, p)
                }
            })
        }

        /**
         * Draws what's playing. Title and cover change together, once the cover is read: never a stand-in
         * for a moment, nor the last song's cover beside this one's name. A slow cover (a stream's, on a
         * bad connection) is waited for two seconds, then follows by itself.
         */
        fun refresh(ctx: Context, p: VlcPlayer) {
            val app = PlayaApp.get(ctx)
            val t = p.currentTrack
            job?.cancel()
            val have = art?.takeIf { it.first == t?.key }
            if (t == null || have != null) return render(ctx, t, p.playWhenReady, have?.second)
            job = app.scope.launch {
                val loading = app.scope.async { runCatching { artFor(ctx, t) }.getOrNull() }
                val quick = withTimeoutOrNull(2_000) { loading.await().let { Pair(t.key, it) } }
                if (quick == null) render(ctx, t, p.playWhenReady, null)
                val got = quick ?: Pair(t.key, loading.await())
                art = got
                render(ctx, t, p.playWhenReady, got.second)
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
            // Named as in the app: "Daft Punk", "Veridis Quo", not an upload's whole title.
            val (artist, title) = t?.let { app.playa.data.Names.shown(it) } ?: (null to null)
            val now = Shown(t?.key, title, artist, playing, art)
            if (now == shown) return
            shown = now
            val v = RemoteViews(ctx.packageName, R.layout.widget)
            v.setTextViewText(R.id.w_title, title ?: "Playa")
            v.setTextViewText(R.id.w_artist, artist ?: "Tap to choose something to play")
            if (art != null) v.setImageViewBitmap(R.id.w_art, art) else v.setImageViewResource(R.id.w_art, R.drawable.ic_clef)
            v.setImageViewResource(R.id.w_play, if (playing) R.drawable.w_pause else R.drawable.w_play)
            v.setOnClickPendingIntent(R.id.w_prev, key(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
            // Nothing queued: Play has nothing to play, so it opens Playa, like the rest of the widget.
            if (t != null) v.setOnClickPendingIntent(R.id.w_play, key(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            v.setOnClickPendingIntent(R.id.w_next, key(ctx, KeyEvent.KEYCODE_MEDIA_NEXT))
            val open = Intent(ctx, MainActivity::class.java).putExtra(app.playa.Incoming.NOW_PLAYING, true)
            val app = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.w_root, app)
            if (t == null) v.setOnClickPendingIntent(R.id.w_play, app)
            mgr.updateAppWidget(ids, v)
        }

        /**
         * A button's press, sent to this widget. Straight to the playback service, as it used to be, Android
         * drops it without a word whenever Playa is paused in the background.
         */
        private fun key(ctx: Context, code: Int): PendingIntent =
            PendingIntent.getBroadcast(ctx, code, Intent(ctx, PlayaWidget::class.java).setAction(PRESS).putExtra(PRESS, code), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        private const val PRESS = "app.playa.widget.PRESS"

        private suspend fun press(ctx: Context, code: Int) {
            val p = PlayaApp.get(ctx).player
            // Playa may only just have been started for this: the queue is read back first.
            withTimeoutOrNull(4_000) { while (p.mediaItemCount == 0) kotlinx.coroutines.delay(50) } ?: return
            when (code) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> p.seekToNextMediaItem()
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> p.seekToPrevious()
                else -> if (p.playWhenReady && p.playerError == null) p.pause() else {
                    p.prepare(); p.play()
                    // A tap on a widget may start music in the background; the service shows it's playing and keeps it going.
                    val i = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(ctx, PlaybackService::class.java).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                    runCatching { ctx.startForegroundService(i) }.onFailure { android.util.Log.w("Playa", "widget: no service", it) }
                }
            }
        }
    }
}
