package app.playa.playback

import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Pauses after a while (fading out over the last few seconds), or when the playing track ends. */
@UnstableApi
class SleepTimer(private val p: VlcPlayer, private val scope: CoroutineScope) {
    /** When it pauses (epoch ms), [END_OF_TRACK], or null when off. */
    private val _at = MutableStateFlow<Long?>(null)
    val at: StateFlow<Long?> = _at
    private var job: Job? = null

    init { p.onPausedAtEnd = { _at.value = null } }

    /** The minutes last chosen, where the wheel starts next time. */
    var lastMinutes = 30
        private set

    /** [minutes] from now; 0 for the end of the track; null to turn it off. */
    fun set(minutes: Int?) {
        if (minutes != null && minutes > 0) lastMinutes = minutes
        job?.cancel(); p.pauseAtEnd = false
        when (minutes) {
            null -> _at.value = null
            0 -> { p.pauseAtEnd = true; _at.value = END_OF_TRACK }
            else -> {
                val end = System.currentTimeMillis() + minutes * 60_000L
                _at.value = end
                job = scope.launch {
                    delay((end - System.currentTimeMillis() - FADE).coerceAtLeast(0))
                    val start = p.volume.takeIf { it > 0 } ?: 100
                    // Turned off (or set again) part-way through the fade: the volume comes back.
                    try {
                        for (i in 1..20) { p.volume = start * (20 - i) / 20; delay(FADE / 20) }
                        p.pause()
                    } finally { p.volume = start }
                    _at.value = null
                }
            }
        }
    }

    companion object {
        const val END_OF_TRACK = -1L
        private const val FADE = 8_000L
    }
}
