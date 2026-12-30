package app.playa.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Playa's icons: one thin line with square ends, as thin as the rules on its pages. The ones that
 * can be on (a star, a pin) are filled in then.
 */
object Glyph {
    private fun icon(name: String, line: String = "", solid: String = ""): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            if (solid.isNotEmpty()) addPath(addPathNodes(solid), fill = SolidColor(Color.Black))
            if (line.isNotEmpty()) addPath(addPathNodes(line), stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f, strokeLineMiter = 6f)
        }.build()

    private const val STAR = "M12 2.6L14.41 9.28L21.51 9.51L15.9 13.87L17.88 20.69L12 16.7L6.12 20.69L8.1 13.87L2.49 9.51L9.59 9.28Z"
    private const val PIN = "M4 6H20L12 19Z"

    val Play = icon("Play", "M7 4.5L19.5 12L7 19.5Z")
    val Pause = icon("Pause", "M6 5H10V19H6ZM14 5H18V19H14Z")
    val Previous = icon("Previous", "M19 5V19L9 12ZM6 5V19")
    val Skip = icon("Skip", "M5 5V19L15 12ZM18 5V19")
    val Shuffle = icon("Shuffle", "M3 6.5H7.5L16 17.5H20M3 17.5H7.5L9.8 14.5M13.2 9.5L15.5 6.5H20M17 3.2L20.3 6.5L17 9.8M17 14.2L20.3 17.5L17 20.8")
    val Repeat = icon("Repeat", "M4 11V6.5H19M20 13V17.5H5M16 3.2L19.3 6.5L16 9.8M8 14.2L4.7 17.5L8 20.8")
    val RepeatOne = icon("Repeat one", "M4 11V6.5H19M20 13V17.5H5M16 3.2L19.3 6.5L16 9.8M8 14.2L4.7 17.5L8 20.8M10.6 10.4L12.4 9.4V15")
    val Queue = icon("Queue", "M3 6H21M3 11.5H14M3 17H11M15.5 12.5L22 17L15.5 21.5Z")
    val Search = icon("Search", "M16.5 10.5A6 6 0 1 1 4.5 10.5A6 6 0 1 1 16.5 10.5ZM14.8 14.8L20.5 20.5")
    val More = icon("More", solid = "M10.6 3.6H13.4V6.4H10.6ZM10.6 10.6H13.4V13.4H10.6ZM10.6 17.6H13.4V20.4H10.6Z")
    val Plus = icon("Plus", "M12 4V20M4 12H20")
    val Minus = icon("Minus", "M4 12H20")
    val Home = icon("Home", "M3.5 11.5L12 4L20.5 11.5M6 9.5V20H18V9.5M10 20V14H14V20")
    val Close = icon("Close", "M5.5 5.5L18.5 18.5M18.5 5.5L5.5 18.5")
    val Down = icon("Down", "M5 9L12 16L19 9")
    val Check = icon("Check", "M4 12.5L9.5 18L20 6.5")
    val Next = icon("Play next", "M3 3.5L10.5 8L3 12.5ZM13.5 8H21M3 16H21M3 20.5H21")
    val Enqueue = icon("Add to queue", "M3 5H21M3 10H21M3 15H11M17.5 12.5V21.5M13 17H22")
    val Star = icon("Star", STAR)
    val StarOn = icon("Starred", solid = STAR)
    val Pin = icon("Pin", PIN)
    val PinOn = icon("Pinned", solid = PIN)
    val Download = icon("Download", "M12 3V15M6.3 9.7L12 15.4L17.7 9.7M4 20.5H20")
    /** The same tray with a tick over it: it's on the phone. */
    val Downloaded = icon("Downloaded", "M5.5 10L10.3 14.8L19 5.3M4 20.5H20")
    val Link = icon("Link", "M9.7 14.3L14.3 9.7M11 7L13.5 4.5L19.5 10.5L17 13M13 17L10.5 19.5L4.5 13.5L7 11")
    val Again = icon("Again", "M19.5 12A7.5 7.5 0 1 1 16.8 6.2M17.3 2.5V6.7H13")
    val Info = icon("Info", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 11V17", "M11.1 7H12.9V8.8H11.1Z")
    val Picture = icon("Picture", "M3.5 4.5H20.5V19.5H3.5ZM3.5 16L9 10.5L14 15.5L16.5 13L20.5 17")
    val Note = icon("Note", "M9 17.5V4.5H18.5V15.5M9 8.5H18.5M9 17.5A2.7 2.7 0 1 1 3.6 17.5A2.7 2.7 0 1 1 9 17.5ZM18.5 15.5A2.7 2.7 0 1 1 13.1 15.5A2.7 2.7 0 1 1 18.5 15.5Z")
    val Folder = icon("Folder", "M3 5H9.5L12 8H21V19.5H3Z")
    val File = icon("File", "M5.5 3H14L18.5 7.5V21H5.5ZM14 3V7.5H18.5")
    val History = icon("History", "M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 6.5V12.5L16 15")
}
