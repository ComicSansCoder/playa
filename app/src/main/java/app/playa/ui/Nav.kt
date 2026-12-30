package app.playa.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import app.playa.data.Track
import org.json.JSONArray
import org.json.JSONObject

sealed interface Route {
    data class AlbumPage(val id: Long) : Route
    data class PlaylistPage(val id: Long) : Route
    data class ArtistPage(val name: String) : Route
    data class AutoPlaylist(val kind: String) : Route
    /** A shared playlist (mirrored from Spotify, Apple Music or YouTube). */
    data class SharedPage(val id: Long) : Route
    data object BulkTag : Route
    /** An album, EP or single that isn't in the library. */
    data class ReleasePage(val release: app.playa.discover.Release) : Route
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
    /** Another page on top; the one that's there already stays as it is. */
    fun push(r: Route) { if (top != r) stack += r; pushed = true }
    fun pop(): Boolean {
        val r = stack.removeLastOrNull() ?: return false
        if (r === fromPlaying) { fromPlaying = null; backToPlaying() }
        return true
    }
    private var pushed = false
    /** The page opened from Now Playing: Back from it leads there. */
    private var fromPlaying: Route? = null
    /** Shows Now Playing; set by the root. */
    var backToPlaying: () -> Unit = {}
    /** Runs [open] for a tap in Now Playing. True if it led to a page (it may only have had something to say). */
    fun leavePlaying(open: () -> Unit): Boolean {
        pushed = false; open()
        if (pushed) fromPlaying = top
        return pushed
    }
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

/**
 * Keeps the back stack while Android makes the screen again (dark mode, text size, language), and
 * a small copy of it for when Playa was closed to free memory.
 */
class NavModel(state: SavedStateHandle) : ViewModel() {
    val nav = Nav()
    init {
        nav.stack.addAll(RouteText.read(state.get<android.os.Bundle>(KEY)?.getString(KEY)))
        state.setSavedStateProvider(KEY) { android.os.Bundle().apply { putString(KEY, RouteText.write(nav.stack.toList())) } }
    }
    private companion object { const val KEY = "nav" }
}

/** A short name for a page's saved state. Never the page itself as text: tagging 2,000 songs would put them all in what Android saves, which has room for about 1 MB. */
fun pageKey(k: Any): String = when (k) {
    is Route.Tagger -> "tagger:${k.tracks.size}:${k.tracks.hashCode()}"
    is Route.TrackInfo -> "track:${k.track.key.take(300)}"
    is Route.AutoPlaylist -> "auto:${k.kind.take(300)}"
    is Route.ArtistPage -> "artist:${k.name.take(300)}"
    is Route.ReleasePage -> "release:${k.release.id.take(300)}"
    else -> k.toString()
}

/** The back stack as text and back. Tagging and search aren't kept: they need what was only in memory. */
object RouteText {
    fun write(stack: List<Route>): String = JSONArray().also { a ->
        for (r in stack.takeLast(20)) when (r) {
            is Route.AlbumPage -> a.put(JSONObject().put("t", "album").put("id", r.id))
            is Route.PlaylistPage -> a.put(JSONObject().put("t", "playlist").put("id", r.id))
            is Route.SharedPage -> a.put(JSONObject().put("t", "shared").put("id", r.id))
            is Route.ArtistPage -> a.put(JSONObject().put("t", "artist").put("s", r.name.take(1000)))
            is Route.AutoPlaylist -> a.put(JSONObject().put("t", "auto").put("s", r.kind.take(1000)))
            is Route.TrackInfo -> r.track.let { t -> a.put(JSONObject().put("t", "track").put("k", t.key).put("u", t.uri).put("n", t.title.take(1000)).put("a", t.artist.take(1000))
                .put("al", t.album?.take(1000)).put("d", t.durationMs).put("art", t.artUri).put("f", t.folder).put("aid", t.albumId).put("y", t.year).put("no", t.trackNo).put("dn", t.discNo)) }
            is Route.ReleasePage -> r.release.let { x -> a.put(JSONObject().put("t", "release").put("id", x.id).put("n", x.title.take(1000)).put("a", x.artist.take(1000)).put("ty", x.type).put("d", x.date).put("u", x.url).put("art", x.art)) }
            Route.Releases -> a.put(JSONObject().put("t", "releases"))
            Route.BulkTag -> a.put(JSONObject().put("t", "bulk"))
            is Route.Tagger, Route.Search -> {}
        }
    }.toString()

    fun read(text: String?): List<Route> = runCatching {
        val a = JSONArray(text ?: return emptyList())
        (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            when (o.getString("t")) {
                "album" -> Route.AlbumPage(o.getLong("id"))
                "playlist" -> Route.PlaylistPage(o.getLong("id"))
                "shared" -> Route.SharedPage(o.getLong("id"))
                "artist" -> Route.ArtistPage(o.getString("s"))
                "auto" -> Route.AutoPlaylist(o.getString("s"))
                "track" -> { fun s(k: String) = o.optString(k).ifEmpty { null }
                    Route.TrackInfo(Track(o.getString("k"), o.getString("u"), o.getString("n"), o.getString("a"), s("al"), o.optLong("d"), s("art"), s("f"), o.optLong("aid"), o.optInt("y"), 0, o.optInt("no"), o.optInt("dn"))) }
                "release" -> { fun s(k: String) = o.optString(k).ifEmpty { null }
                    Route.ReleasePage(app.playa.discover.Release(o.getString("id"), o.getString("n"), o.getString("a"), o.optString("ty"), o.optString("d"), s("u"), s("art"))) }
                "releases" -> Route.Releases
                "bulk" -> Route.BulkTag
                else -> null
            }
        }
    }.getOrDefault(emptyList())
}
