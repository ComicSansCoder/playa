package app.playa.ui

import androidx.compose.runtime.mutableStateListOf
import app.playa.data.Track

sealed interface Route {
    data class AlbumPage(val id: Long) : Route
    data class PlaylistPage(val id: Long) : Route
    data class ArtistPage(val name: String) : Route
    data class AutoPlaylist(val kind: String) : Route
    data object BulkTag : Route
    /** "New from your artists". */
    data object Releases : Route
    data class Tagger(val tracks: List<Track>) : Route
}

/** A plain back stack on top of the tabs. Empty = the tabs themselves. */
class Nav {
    val stack = mutableStateListOf<Route>()
    val top get() = stack.lastOrNull()
    fun push(r: Route) { stack += r }
    fun pop() = stack.removeLastOrNull() != null
}
