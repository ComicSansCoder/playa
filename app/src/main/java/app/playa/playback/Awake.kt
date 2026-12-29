package app.playa.playback

import android.content.Context
import android.os.PowerManager
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * Keeps the processor on while music is meant to be playing. Android does that itself while sound
 * comes out, but not in the gap between two streams, when the next one is still being fetched: with
 * the screen off the phone could fall asleep there, and the music would stop.
 */
@UnstableApi
class Awake(ctx: Context, private val p: Player) : Player.Listener {
    private val lock = ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "playa:playing").apply { setReferenceCounted(false) }

    init { p.addListener(this) }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYER_ERROR)) return
        val on = p.playWhenReady && (p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_READY)
        // Renewed at each song, with an end of its own: a long mix keeps the phone awake by its sound alone.
        if (on) lock.acquire(HOUR) else if (lock.isHeld) lock.release()
    }

    private companion object { const val HOUR = 3_600_000L }
}
