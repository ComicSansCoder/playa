package app.playa.data

import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * Playa's data as a JSON file, so it survives reinstalling Playa or a new phone: playlists, stars,
 * synced playlists (as links), listening history, renamed streams, and the settings. Each track
 * keeps its address and its tags, so files that moved can be found again by name. With a
 * password the file is sealed (AES-256-GCM, the key made from the password with PBKDF2); without
 * one it's plain JSON. Keys for Spotify and Apple Music are never in it.
 */
object Backup {
    class NeedsPassword : Exception("This backup is locked with a password")
    class WrongPassword : Exception("That password doesn't open this backup")

    private fun trackJson(t: Track) = JSONObject().put("key", t.key).put("uri", t.uri).put("title", t.title).put("artist", t.artist).put("album", t.album ?: "")
        .put("durationMs", t.durationMs).put("artUri", t.artUri ?: "").put("folder", t.folder ?: "").put("albumId", t.albumId)
        .put("year", t.year).put("trackNo", t.trackNo).put("discNo", t.discNo)

    private fun trackOf(t: JSONObject): Track? {
        val key = t.getString("key"); val uri = t.getString("uri")
        if (!sane(key, uri)) return null
        val art = t.optString("artUri").takeIf { a -> a.startsWith("https://") || a.startsWith("http://") || a == uri }
        return Track(key, uri, t.optString("title").take(500), t.optString("artist").take(500), t.optString("album").ifEmpty { null }?.take(500),
            t.optLong("durationMs"), art, t.optString("folder").ifEmpty { null }, t.optLong("albumId"),
            t.optInt("year"), 0, t.optInt("trackNo"), t.optInt("discNo"))
    }

    /** Everything, as a file's text; sealed with [password] when it isn't blank. */
    suspend fun exportAll(dao: MusicDao, settings: Settings, password: String?, /** The user's own picture for a list ("pl:12"), if it has one. */ picture: (String) -> ByteArray? = { null }): String {
        val o = JSONObject(export(dao))
        val plays = JSONArray(); dao.allPlays().forEach { plays.put(JSONArray().put(it.trackKey).put(it.at).put(it.ms)) }
        val played = JSONArray(); dao.playedTracks().forEach { played.put(trackJson(it)) }
        val renames = JSONArray(); dao.allRenames().forEach { renames.put(JSONObject().put("key", it.key).put("title", it.title).put("artist", it.artist)) }
        o.put("version", 2).put("plays", plays).put("playedTracks", played).put("renames", renames).put("settings", settings.exportJson())
        val pictures = JSONObject(); (dao.allPlaylists().map { "pl:${it.id}" } + listOf("auto:most", "auto:starred")).forEach { k -> picture(k)?.let { pictures.put(k, java.util.Base64.getEncoder().encodeToString(it)) } }
        if (pictures.length() > 0) o.put("pictures", pictures)
        val text = o.toString()
        return if (password.isNullOrEmpty()) o.toString(2) else seal(text, password)
    }

    /** What a restore brought back. */
    data class Restored(val playlists: Int, val skipped: Int, val plays: Int, val settings: Int)

    /** Restores from a file's [text] ([password] if it's sealed). */
    suspend fun importAll(dao: MusicDao, settings: Settings, text: String, password: String?, withSettings: Boolean, putPicture: (String, ByteArray) -> Unit = { _, _ -> }, relink: (Track) -> Track): Restored {
        val outer = JSONObject(text)
        val json = if (outer.optBoolean("sealed")) open(outer, password ?: throw NeedsPassword()) else text
        val o = JSONObject(json)
        val ids = HashMap<String, String>()
        val (added, skipped) = import(dao, o, relink, ids)
        var plays = 0
        o.optJSONArray("playedTracks")?.let { a -> dao.upsertTracks((0 until a.length()).mapNotNull { trackOf(a.getJSONObject(it)) }.map(relink)) }
        o.optJSONArray("plays")?.let { a ->
            val have = dao.allPlays().mapTo(HashSet()) { it.trackKey to it.at }
            val known = dao.playedTracks().mapTo(HashSet()) { it.key }
            val fresh = (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { e -> Play(trackKey = e.getString(0), at = e.getLong(1), ms = e.getLong(2)) } }
                .filter { (it.trackKey to it.at) !in have && it.trackKey in known }
            fresh.chunked(500).forEach { dao.insertPlays(it) }
            plays = fresh.size
        }
        o.optJSONArray("renames")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("key").startsWith("web:") }
            .forEach { dao.putRename(Rename(it.getString("key"), it.optString("title").take(500), it.optString("artist").take(500))) } }
        o.optJSONObject("pictures")?.let { p -> p.keys().forEach { k -> val here = if (k.startsWith("auto:")) k else ids[k]
            // One that isn't a picture is left out, not a reason to stop.
            if (here != null) runCatching { putPicture(here, java.util.Base64.getDecoder().decode(p.getString(k))) } } }
        val n = if (withSettings) o.optJSONObject("settings")?.let { settings.importJson(it, ids.takeIf { o.optBoolean("ids") }) } ?: 0 else 0
        return Restored(added, skipped, plays, n)
    }

    private const val ROUNDS = 210_000
    private fun keyFrom(password: String, salt: ByteArray): javax.crypto.SecretKey {
        val f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val k = f.generateSecret(javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, ROUNDS, 256)).encoded
        return javax.crypto.spec.SecretKeySpec(k, "AES")
    }
    private val b64 = java.util.Base64.getEncoder(); private val unb64 = java.util.Base64.getDecoder()

    fun seal(text: String, password: String): String {
        val rnd = java.security.SecureRandom()
        val salt = ByteArray(16).also(rnd::nextBytes); val iv = ByteArray(12).also(rnd::nextBytes)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, keyFrom(password, salt), javax.crypto.spec.GCMParameterSpec(128, iv))
        val data = c.doFinal(text.toByteArray(Charsets.UTF_8))
        return JSONObject().put("app", "Playa").put("sealed", true).put("rounds", ROUNDS)
            .put("salt", b64.encodeToString(salt)).put("iv", b64.encodeToString(iv)).put("data", b64.encodeToString(data)).toString()
    }

    fun open(o: JSONObject, password: String): String {
        require(o.optString("app") == "Playa") { "That isn't a Playa backup" }
        val salt = unb64.decode(o.getString("salt")); val iv = unb64.decode(o.getString("iv")); val data = unb64.decode(o.getString("data"))
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE, keyFrom(password, salt), javax.crypto.spec.GCMParameterSpec(128, iv))
        return try { String(c.doFinal(data), Charsets.UTF_8) } catch (e: javax.crypto.AEADBadTagException) { throw WrongPassword() }
    }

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
            lists.put(JSONObject().put("id", p.id).put("name", p.name).put("createdAt", p.createdAt).put("online", p.online).put("starred", "pl:${p.id}" in stars).put("tracks", tracks))
        }
        // Shared playlists are kept as their links: they're read again from the site.
        val shared = JSONArray()
        dao.sharedListsOnce().forEach { l -> shared.put(JSONObject().put("id", l.id).put("name", l.name).put("url", l.url).put("service", l.service).put("starred", "sh:${l.id}" in stars)) }
        return JSONObject().put("app", "Playa").put("version", 1).put("exportedAt", System.currentTimeMillis())
            .put("ids", true).put("playlists", lists).put("shared", shared).put("stars", JSONArray(stars.filterNot { it.startsWith("pl:") || it.startsWith("sh:") }))
            // Starred streams that no playlist holds would otherwise come back as a star on nothing.
            .put("starredTracks", JSONArray().also { a -> dao.starredStreams().first().forEach { a.put(trackJson(it)) } }).toString(2)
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

    suspend fun import(dao: MusicDao, json: String, relink: (Track) -> Track): Pair<Int, Int> = import(dao, JSONObject(json), relink, HashMap())

    /** [ids] is filled with what each list is called here ("pl:40") for what it was in the backup ("pl:12"). */
    private suspend fun import(dao: MusicDao, o: JSONObject, relink: (Track) -> Track, ids: MutableMap<String, String>): Pair<Int, Int> {
        require(o.optString("app") == "Playa") { "That isn't a Playa backup" }
        val existing = dao.allPlaylists().associate { p -> p.name to (p.id to dao.playlistTracksOnce(p.id).map { it.key }) }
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
            val was = p.optLong("id", -1)
            val same = existing[name]?.takeIf { it.second == tracks.map { t -> t.key } }
            if (same != null) { ids["pl:$was"] = "pl:${same.first}"; skipped++; continue }
            val id = dao.createWith(name, tracks, online = p.optBoolean("online", tracks.any { it.isOnline }), createdAt = p.optLong("createdAt", System.currentTimeMillis()))
            ids["pl:$was"] = "pl:$id"
            if (p.optBoolean("starred")) dao.star(listOf(Star("pl:$id")))
            added++
        }
        o.optJSONArray("starredTracks")?.let { a -> dao.keepTracks((0 until a.length()).mapNotNull { trackOf(a.getJSONObject(it)) }) }
        o.optJSONArray("stars")?.let { s -> dao.star((0 until s.length()).map { Star(s.getString(it)) }) }
        // Shared playlists: their links, tidied the same way as when they're added; checked when opened.
        val have = dao.sharedListsOnce().associateTo(HashMap()) { it.url to it.id }
        o.optJSONArray("shared")?.let { s ->
            for (i in 0 until s.length()) {
                val e = s.optJSONObject(i) ?: continue
                val (service, url) = app.playa.importer.SharedSync.tidy(e.optString("url")) ?: continue
                val was = "sh:${e.optLong("id", -1)}"
                val here = have[url]
                if (here != null) { ids[was] = "sh:$here"; skipped++; continue }
                val id = dao.insertShared(SharedList(url = url, service = service, name = e.optString("name").take(200).ifBlank { app.playa.importer.SharedSync.serviceName(service) + " playlist" }))
                have[url] = id; ids[was] = "sh:$id"
                if (e.optBoolean("starred")) dao.star(listOf(Star("sh:$id")))
                added++
            }
        }
        return added to skipped
    }
}
