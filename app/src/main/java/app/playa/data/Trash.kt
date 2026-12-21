package app.playa.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A deleted playlist, kept whole so it can be put back: the row itself, its tracks in order, and where it was pinned. */
data class DeletedPlaylist(val at: Long, val playlist: Playlist, val keys: List<String>, val pinnedAt: Int)

/**
 * Deleted playlists, newest first, kept in a file of their own so History can offer them back.
 * The last [KEEP] stay; nothing else is ever thrown away by Undo.
 */
class PlaylistTrash(dir: File) {
    private val file = File(dir, "deleted-playlists.json")
    private val _items = MutableStateFlow(read())
    val items: StateFlow<List<DeletedPlaylist>> = _items

    @Synchronized fun add(d: List<DeletedPlaylist>) { _items.value = (d + _items.value).take(KEEP); write() }
    @Synchronized fun remove(at: Long, id: Long) { _items.value = _items.value.filterNot { it.at == at && it.playlist.id == id }; write() }

    private fun read(): List<DeletedPlaylist> = runCatching {
        val a = JSONArray(file.readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i); val p = o.getJSONObject("playlist"); val k = o.getJSONArray("keys")
            DeletedPlaylist(o.getLong("at"),
                Playlist(p.getLong("id"), p.getString("name"), p.optLong("createdAt"), p.optBoolean("online"), p.optLong("modifiedAt"), p.optLong("playedAt")),
                (0 until k.length()).map { k.getString(it) }, o.optInt("pinnedAt", -1))
        }
    }.getOrDefault(emptyList())

    private fun write() {
        val a = JSONArray()
        _items.value.forEach { d ->
            val p = d.playlist
            a.put(JSONObject().put("at", d.at).put("pinnedAt", d.pinnedAt).put("keys", JSONArray(d.keys))
                .put("playlist", JSONObject().put("id", p.id).put("name", p.name).put("createdAt", p.createdAt)
                    .put("online", p.online).put("modifiedAt", p.modifiedAt).put("playedAt", p.playedAt)))
        }
        val tmp = File(file.path + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(file)
    }

    companion object { const val KEEP = 50 }
}
