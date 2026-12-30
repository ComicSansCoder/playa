package app.playa.ui

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.playback.VlcPlayer
import kotlinx.coroutines.delay

/** Compose-friendly mirror of the player's state. */
@UnstableApi
class PlayerUi(val p: VlcPlayer) : Player.Listener {
    var track by mutableStateOf<Track?>(null); private set
    var queue by mutableStateOf<List<Track>>(emptyList()); private set
    var index by mutableIntStateOf(0); private set
    var playing by mutableStateOf(false); private set
    var buffering by mutableStateOf(false); private set
    var shuffle by mutableStateOf(false); private set
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF); private set
    var positionMs by mutableLongStateOf(0); private set
    var durationMs by mutableLongStateOf(0); private set
    var error by mutableStateOf<String?>(null)
    val fraction get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    init { sync() }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.contains(Player.EVENT_PLAYER_ERROR)) error = player.playerError?.message
        sync()
    }

    fun sync() {
        track = p.currentTrack; queue = p.queueTracks; index = p.currentMediaItemIndex.coerceAtLeast(0)
        // A track that failed has stopped, though the player would still go on by itself.
        playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playerError == null
        buffering = p.playbackState == Player.STATE_BUFFERING
        shuffle = p.shuffleModeEnabled; repeat = p.repeatMode
        positionMs = p.currentPosition
        durationMs = p.duration.takeIf { it > 0 } ?: (track?.durationMs ?: 0)
    }

    /** Pauses, or plays; after a failure one tap tries again. */
    fun toggle() = if (p.playWhenReady && p.playerError == null) p.pause() else { if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
    fun cycleRepeat() { p.repeatMode = (p.repeatMode + 1) % 3 }
}

@UnstableApi
@Composable
fun rememberPlayerUi(p: VlcPlayer): PlayerUi {
    val ui = remember(p) { PlayerUi(p) }
    DisposableEffect(ui) { p.addListener(ui); ui.sync(); onDispose { p.removeListener(ui) } }
    // Only while Playa is on screen: music with the phone in a pocket doesn't wake the screen's code four times a second.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(ui, ui.playing, owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) { ui.sync(); while (ui.playing) { delay(250); ui.sync() } }
    }
    return ui
}
