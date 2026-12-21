package app.playa.ui

import androidx.compose.runtime.mutableStateListOf
import app.playa.data.Track

sealed interface Route {
    data class AlbumPage(val id: Long) : Route
    data class PlaylistPage(val id: Long) : Route
    data class ArtistPage(val name: String) : Route
    data class AutoPlaylist(val kind: String) : Route
    /** A shared playlist (mirrored from Spotify, Apple Music or YouTube). */
    data class SharedPage(val id: Long) : Route
    data object BulkTag : Route
    /** "New from your artists". */
    data object Releases : Route
    data class Tagger(val tracks: List<Track>) : Route
    /** About one track and its album: tapped title or album in Now Playing. */
    data class TrackInfo(val track: Track) : Route
    /** Search sits on the stack like a page, so Back returns to wherever it was opened from. */
    data object Search : Route
}

/** A plain back stack on top of the tabs. Empty = the tabs themselves. */
class Nav {
    val stack = mutableStateListOf<Route>()
    val top get() = stack.lastOrNull()
    fun push(r: Route) { stack += r }
    fun pop() = stack.removeLastOrNull() != null
    val searching get() = Route.Search in stack
    /** Opens search on top of whatever is showing, or closes it (and anything opened from it). */
    fun toggleSearch() {
        val i = stack.indexOf(Route.Search)
        when {
            top == Route.Search -> pop()
            // Opened something from the results: back to them.
            i >= 0 -> while (stack.size > i + 1) stack.removeAt(stack.size - 1)
            else -> { SearchState.reset(); push(Route.Search) }
        }
    }
}
