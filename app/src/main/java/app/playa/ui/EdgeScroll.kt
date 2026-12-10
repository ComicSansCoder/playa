package app.playa.ui

import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow

/**
 * Scrolling a list by holding a finger near its top or bottom edge (while dragging a queue row,
 * or selecting by press and drag). The speed builds up smoothly for a moment, then holds steady;
 * deeper into the edge goes a little faster.
 */
object EdgeScroll {
    /** How close to an edge (px) the finger must be. */
    const val ZONE_DP = 72f
    /** Steady speed, in dp a second, reached after [RAMP_MS]. */
    /** Steady speed (Settings: Slow 500, Normal 900, Fast 1500). */
    var SPEED_DP = 900f
    const val RAMP_MS = 450f

    /** Whether a finger at window height [y] is in an edge zone of a list spanning [top]–[bottom]. */
    fun inZone(y: Float, top: Float, bottom: Float, density: Float): Boolean {
        val zone = ZONE_DP * density
        return y < top + zone || y > bottom - zone
    }

    /**
     * Pixels to scroll this frame (negative: towards the top) for a finger at window height [y]
     * over a list spanning [top]–[bottom], held near the edge for [heldMs]. 0 outside the edges.
     */
    fun step(y: Float, top: Float, bottom: Float, heldMs: Long, frameMs: Float, density: Float): Float {
        val zone = ZONE_DP * density
        val depth = when {
            y < top + zone -> -((top + zone - y) / zone).coerceIn(0f, 1f)
            y > bottom - zone -> ((y - (bottom - zone)) / zone).coerceIn(0f, 1f)
            else -> return 0f
        }
        // Ease in (smoothstep) over the first moments, then steady.
        val t = (heldMs / RAMP_MS).coerceIn(0f, 1f)
        val ease = t * t * (3 - 2 * t)
        val speed = SPEED_DP * density * (0.55f + 0.45f * kotlin.math.abs(depth)) * ease
        return kotlin.math.sign(depth) * speed * frameMs / 1000f
    }

    /**
     * The list a row sits in: the first layout above [row] that is clearly taller than the row
     * (a lazy list's viewport). Its bounds in the window, or null.
     */
    fun viewport(row: LayoutCoordinates): androidx.compose.ui.geometry.Rect? {
        var c: LayoutCoordinates? = row.parentLayoutCoordinates
        val h = row.size.height
        while (c != null) {
            if (c.isAttached && c.size.height > h * 3) return c.boundsInWindow()
            c = c.parentLayoutCoordinates
        }
        return null
    }
}
