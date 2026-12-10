package app.playa.playback

import android.os.Process
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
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
 *  - any other app gets transport controls and the current track only, not the queue;
 *  - Android Auto (and Playa itself) may also browse Playa's lists and play from them, by id only:
 *    what plays is looked up by [AutoLibrary], never taken from the caller.
 */
@UnstableApi
class SessionGuard(private val library: AutoLibrary) : MediaLibrarySession.Callback {
    companion object {
        /** Android Auto on the phone, and Google's car apps. */
        private val CARS = setOf("com.google.android.projection.gearhead", "com.google.android.carassistant", "com.android.car.media")
    }
    private fun car(c: MediaSession.ControllerInfo) = c.packageName in CARS || c.uid == Process.myUid()

    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        val car = car(controller)
        val trusted = car || controller.isTrusted || session.isMediaNotificationController(controller) ||
            (controller.uid == Process.myUid())
        val player = (if (trusted) MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
            else MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS).buildUpon()
            .apply { if (!car) removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS) }
        // Other apps (watch and remote-control companions) get play, pause, skip and seek, but not the queue.
        if (!trusted) player.addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA)
            .removeAll(Player.COMMAND_GET_TIMELINE, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailablePlayerCommands(player.build())
            .setAvailableSessionCommands(if (car) MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS else if (trusted) MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                else MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_SESSION_COMMANDS)
            .build()
    }

    override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, items: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
        if (car(controller)) Futures.transform<MediaSession.MediaItemsWithStartPosition, MutableList<MediaItem>>(library.resolve(items, 0), { it!!.mediaItems.toMutableList() }, com.google.common.util.concurrent.MoreExecutors.directExecutor())
        else Futures.immediateFailedFuture(UnsupportedOperationException("Playa doesn't take media items from other apps"))

    override fun onSetMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, items: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        if (car(controller) && items.isNotEmpty()) library.resolve(items, startIndex)
        else Futures.immediateFailedFuture(UnsupportedOperationException("Playa doesn't take media items from other apps"))

    // ---- Browsing, for Android Auto ----
    private fun <T : Any> denied(): ListenableFuture<LibraryResult<T>> = Futures.immediateFuture(LibraryResult.ofError<T>(LibraryResult.RESULT_ERROR_PERMISSION_DENIED))

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
        if (car(browser)) library.root() else denied()

    override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        if (car(browser)) library.children(parentId, page, pageSize) else denied()

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> =
        if (car(browser)) library.item(mediaId) else denied()
}
