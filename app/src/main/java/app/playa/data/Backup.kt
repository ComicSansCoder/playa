package app.playa.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Playlists (and stars) as a JSON file, so they survive reinstalling Playa or a new phone.
 * Each track keeps its address and its tags, so files that moved can be found again by name.
 */
object Backup {
    suspend fun export(dao: MusicDao): String {
        val stars = dao.starKeysOnce().toSet()
        val lists = JSONArray()
        for (p in dao.allPlaylists()) {
            val tracks = JSONArray()
            dao.playlistTracksOnce(p.id).forEach { t ->
                tracks.put(JSONObject().put("key", t.key).put("uri", t.uri).put("title", t.title).put("artist", t.artist).put("album", t.album ?: "")
                    .put("durationMs", t.durationMs).put("artUri", t.artUri ?: "").put("folder", t.folder ?: "").put("albumId", t.albumId)
                    .put("year", t.year).put("trackNo", t.trackNo).put("discNo", t.discNo))
            }
            lists.put(JSONObject().put("name", p.name).put("createdAt", p.createdAt).put("online", p.online).put("starred", "pl:${p.id}" in stars).put("tracks", tracks))
        }
        // Shared playlists are kept as their links: they're read again from the site.
        val shared = JSONArray()
        dao.sharedListsOnce().forEach { l -> shared.put(JSONObject().put("name", l.name).put("url", l.url).put("service", l.service)) }
        return JSONObject().put("app", "Playa").put("version", 1).put("exportedAt", System.currentTimeMillis())
            .put("playlists", lists).put("shared", shared).put("stars", JSONArray(stars.filterNot { it.startsWith("pl:") })).toString(2)
    }

    /**
     * Adds the playlists in [json]. A playlist with the same name and the same tracks as one that's
     * already here is skipped. [relink] maps a track to the file it is now (files may have moved).
     * Returns (playlists added, playlists skipped).
     */
    /**
     * A backup is a file from anywhere, so each entry must look like something Playa made: a
     * stream ("web:" + an http(s) page) or a file ("local:" + a content:// document address).
     */
    fun sane(key: String, uri: String): Boolean = when {
        key == "web:$uri" -> uri.startsWith("https://") || uri.startsWith("http://")
        key == "local:$uri" -> uri.startsWith("content://") && "/tree/" in uri && "/document/" in uri
        else -> false
    }

    suspend fun import(dao: MusicDao, json: String, relink: (Track) -> Track): Pair<Int, Int> {
        val o = JSONObject(json)
        require(o.optString("app") == "Playa") { "That isn't a Playa backup" }
        val existing = dao.allPlaylists().associate { p -> p.name to dao.playlistTracksOnce(p.id).map { it.key } }
        var added = 0; var skipped = 0
        val lists = o.optJSONArray("playlists") ?: JSONArray()
        for (i in 0 until lists.length()) {
            val p = lists.getJSONObject(i)
            val ts = p.optJSONArray("tracks") ?: JSONArray()
            val tracks = (0 until ts.length()).mapNotNull { j ->
                val t = ts.getJSONObject(j)
                val key = t.getString("key"); val uri = t.getString("uri")
                if (!sane(key, uri)) return@mapNotNull null
                val art = t.optString("artUri").takeIf { a -> a.startsWith("https://") || a.startsWith("http://") || a == uri }
                relink(Track(key, uri, t.optString("title"), t.optString("artist"), t.optString("album").ifEmpty { null },
                    t.optLong("durationMs"), art, t.optString("folder").ifEmpty { null }, t.optLong("albumId"),
                    t.optInt("year"), 0, t.optInt("trackNo"), t.optInt("discNo")))
            }
            val name = p.getString("name")
            if (existing[name] == tracks.map { it.key }) { skipped++; continue }
            val id = dao.createWith(name, tracks, online = p.optBoolean("online", tracks.any { it.isOnline }), createdAt = p.optLong("createdAt", System.currentTimeMillis()))
            if (p.optBoolean("starred")) dao.star(listOf(Star("pl:$id")))
            added++
        }
        o.optJSONArray("stars")?.let { s -> dao.star((0 until s.length()).map { Star(s.getString(it)) }) }
        // Shared playlists: their links, tidied the same way as when they're added; checked when opened.
        val have = dao.sharedListsOnce().map { it.url }.toMutableSet()
        o.optJSONArray("shared")?.let { s ->
            for (i in 0 until s.length()) {
                val e = s.optJSONObject(i) ?: continue
                val (service, url) = app.playa.importer.SharedSync.tidy(e.optString("url")) ?: continue
                if (!have.add(url)) { skipped++; continue }
                dao.insertShared(SharedList(url = url, service = service, name = e.optString("name").take(200).ifBlank { app.playa.importer.SharedSync.serviceName(service) + " playlist" }))
                added++
            }
        }
        return added to skipped
    }
}
