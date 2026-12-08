package app.playa.playback

import android.os.Process
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Who may do what through Playa's media session.
 *
 * The session service has to be exported so the system (lock screen, notification, Bluetooth,
 * headphone buttons) can reach it, which means any app on the phone can connect to it too.
 * Media3's defaults would let such an app read the whole queue and put any address it likes
 * into the player, which libVLC would then open inside Playa. So:
 *  - nobody can add or replace media items through the session (Playa's own screens talk to
 *    the player directly, not through it);
 *  - Playa itself, its notification, and controllers Android vouches for (System UI, Bluetooth,
 *    enabled notification listeners) get the usual controls and the queue;
 *  - any other app gets transport controls and the current track only, not the queue.
 */
@UnstableApi
class SessionGuard : MediaSession.Callback {
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        val trusted = controller.isTrusted || session.isMediaNotificationController(controller) ||
            (controller.uid == Process.myUid())
        val player = (if (trusted) MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
            else MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS).buildUpon()
            .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
        // Other apps (watch and remote-control companions) get play, pause, skip and seek, but not the queue.
        if (!trusted) player.addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA)
            .removeAll(Player.COMMAND_GET_TIMELINE, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailablePlayerCommands(player.build())
            .setAvailableSessionCommands(if (trusted) MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                else MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_SESSION_COMMANDS)
            .build()
    }

    override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, items: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
        Futures.immediateFailedFuture(UnsupportedOperationException("Playa doesn't take media items from other apps"))

    override fun onSetMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, items: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        Futures.immediateFailedFuture(UnsupportedOperationException("Playa doesn't take media items from other apps"))
}
