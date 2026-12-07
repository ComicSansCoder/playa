package app.playa.ui

import androidx.compose.runtime.*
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

    init { p.addListener(this); sync() }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.contains(Player.EVENT_PLAYER_ERROR)) error = player.playerError?.message
        sync()
    }

    fun sync() {
        track = p.currentTrack; queue = p.queueTracks; index = p.currentMediaItemIndex.coerceAtLeast(0)
        playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        buffering = p.playbackState == Player.STATE_BUFFERING
        shuffle = p.shuffleModeEnabled; repeat = p.repeatMode
        positionMs = p.currentPosition
        durationMs = p.duration.takeIf { it > 0 } ?: (track?.durationMs ?: 0)
    }

    fun toggle() = if (p.playWhenReady) p.pause() else { if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
    fun cycleRepeat() { p.repeatMode = (p.repeatMode + 1) % 3 }
}

@UnstableApi
@Composable
fun rememberPlayerUi(p: VlcPlayer): PlayerUi {
    val ui = remember(p) { PlayerUi(p) }
    DisposableEffect(ui) { onDispose { p.removeListener(ui) } }
    LaunchedEffect(ui.playing) { while (ui.playing) { ui.sync(); delay(250) } }
    return ui
}
