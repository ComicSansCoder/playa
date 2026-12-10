package app.playa.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay

/**
 * Whether anything moving should move. Sheens and other endless animations run only while Playa
 * is in front ([resumed]) and it has been touched, or the phone tilted, in the last [QUIET_MS];
 * left still, they fade away and stop (no sensor, no redrawing), and come back at the next touch.
 */
object Idle {
    /** Stillness before sheens fade (Settings). */
    var QUIET_MS = 5_000L
    /** Set by the activity: false while Playa isn't the app in front. */
    var resumed by mutableStateOf(true)
    /** False once the screen hasn't been touched for a while. */
    var awake by mutableStateOf(true); private set
    private var lastTouch = System.currentTimeMillis()

    val lively get() = resumed && awake

    fun touched() { lastTouch = System.currentTimeMillis(); if (!awake) awake = true }

    /** Watches for touches anywhere under it (without taking them) and falls asleep when there are none. */
    @Composable
    fun Watch(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
        // Coming back to Playa counts as a touch.
        LaunchedEffect(resumed) { if (resumed) touched() }
        LaunchedEffect(awake) {
            while (awake) {
                val left = lastTouch + QUIET_MS - System.currentTimeMillis()
                if (left <= 0) awake = false else delay(left)
            }
        }
        Box(modifier.pointerInput(Unit) {
            awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial); touched() } }
        }) { content() }
    }
}
