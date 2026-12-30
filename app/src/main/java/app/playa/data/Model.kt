package app.playa.data

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

/**
 * One playable thing. [key] is "local:<MediaStore id>" or "web:<page url>".
 * For local tracks [uri] is a content:// uri; for online tracks it is the page url,
 * resolved to a real audio stream only when it is played or downloaded.
 */
@Entity(tableName = "tracks")
data class Track(
    @PrimaryKey val key: String,
    val uri: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long = 0,
    val artUri: String? = null,
    val folder: String? = null,
    val albumId: Long = 0,
    /** Release year (0 = unknown). */
    @ColumnInfo(defaultValue = "0") val year: Int = 0,
    /** When it joined the library, epoch ms (0 = unknown). */
    @ColumnInfo(defaultValue = "0") val addedAt: Long = 0,
    /** Track and disc number from the file (0 = unknown). */
    @ColumnInfo(defaultValue = "0") val trackNo: Int = 0,
    @ColumnInfo(defaultValue = "0") val discNo: Int = 0,
) {
    val isOnline get() = key.startsWith("web:")
    /** Downloaded with Seeker (Soulseek): it saves under a folder named Seeker or Soulseek. */
    val isDownload get() = !isOnline && folder?.lowercase()?.let { "seeker" in it || "soulseek" in it } == true

    companion object {
        fun web(url: String, title: String, artist: String, durationMs: Long, art: String?, album: String? = null) =
            Track("web:$url", url, title, artist, album, durationMs, art)
    }
}

@Entity(tableName = "playlists")
data class Playlist(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** An online playlist may hold streams and files; a library playlist holds only files on the phone. */
    @ColumnInfo(defaultValue = "0") val online: Boolean = false,
    /** Last change to its tracks or name, and last time it was played (epoch ms, 0 = never). */
    @ColumnInfo(defaultValue = "0") val modifiedAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val playedAt: Long = 0,
)

@Entity(
    tableName = "playlist_entries",
    primaryKeys = ["playlistId", "position"],
    foreignKeys = [ForeignKey(entity = Playlist::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("trackKey")],
)
data class PlaylistEntry(val playlistId: Long, val position: Int, val trackKey: String)

data class PlaylistSummary(val id: Long, val name: String, val count: Int, val createdAt: Long = 0, val durationMs: Long = 0, val online: Boolean = false,
    val modifiedAt: Long = 0, val playedAt: Long = 0,
    /** Entries that are streams (not files on the phone). */
    val streams: Int = 0)

/** Something starred: "t:<track key>", "al:<album id>" or "pl:<playlist id>". */
@Entity(tableName = "stars")
data class Star(@PrimaryKey val key: String, val at: Long = System.currentTimeMillis())

/** A stream's own name for it, chosen in Playa; kept over what the site calls it. */
@Entity(tableName = "renames")
data class Rename(@PrimaryKey val key: String, val title: String, val artist: String)

/**
 * A playlist that lives on Spotify, Apple Music or YouTube (Music), mirrored here and checked
 * again whenever it's opened. Not part of the library: its own tables, so nothing that reads
 * playlists (library, search, mixes, backups of playlists) sees it.
 */
@Entity(tableName = "shared_lists")
data class SharedList(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The playlist's address on its site (tidied: one per playlist). */
    val url: String,
    /** "spotify", "apple" or "youtube". */
    val service: String,
    val name: String,
    /** The site's cover picture. */
    val art: String? = null,
    /** Songs the site says the playlist has (0 = it didn't say), and songs it listed for Playa. */
    val total: Int = 0,
    val listed: Int = 0,
    /** Songs found nowhere, "Artist – Title" one per line. */
    val missing: String = "",
    val checkedAt: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val playedAt: Long = 0,
    /** Songs that arrived at checks since the playlist was last opened. */
    val fresh: Int = 0,
    /** Why the last check failed, if it did. */
    val error: String? = null,
    /** Read with the user's own key (the whole list) rather than the public page. */
    val keyed: Boolean = false,
)

@Entity(
    tableName = "shared_entries",
    primaryKeys = ["listId", "position"],
    foreignKeys = [ForeignKey(entity = SharedList::class, parentColumns = ["id"], childColumns = ["listId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("trackKey")],
)
data class SharedEntry(val listId: Long, val position: Int, val trackKey: String)

/** What a song on Spotify or Apple Music was found as ([trackKey] null: found nowhere, at [at]). */
@Entity(tableName = "shared_matches", primaryKeys = ["service", "songId"])
data class SharedMatch(val service: String, val songId: String, val trackKey: String?, val at: Long = System.currentTimeMillis())

/** Old: online tracks once saved to the library. Moved into an online playlist by the 3→4 migration; no longer used. */
@Entity(tableName = "saved")
data class Saved(@PrimaryKey val trackKey: String, val addedAt: Long = System.currentTimeMillis())

/** One listen: recorded when a track played for 30 seconds or half its length. */
@Entity(tableName = "plays", indices = [Index("trackKey"), Index("at")])
data class Play(@PrimaryKey(autoGenerate = true) val id: Long = 0, val trackKey: String, val at: Long, /** How long it was heard (before 1.9.5: about 30 seconds, whatever was heard). */ val ms: Long,
    /** 1: to its end. 2: left before. 0: not known. */
    @ColumnInfo(defaultValue = "0") val done: Int = 0)

/**
 * Something the user did that says whether a song was welcome, for autoplay: [what] is "skip", "left",
 * "done", "saved", "queued" or "removed"; [via], how autoplay came to it ("" if it didn't). Kept for weeks, not for good.
 */
@Entity(tableName = "reactions", indices = [Index("at")])
data class Reaction(@PrimaryKey(autoGenerate = true) val id: Long = 0, val trackKey: String, val artist: String, val title: String, val what: String, val via: String = "", val at: Long = System.currentTimeMillis())

data class PlayCount(@Embedded val track: Track, val plays: Int, val ms: Long)
data class ArtistCount(val artist: String, val plays: Int, val ms: Long)
data class AlbumCount(val album: String, val artist: String, val artUri: String?, val albumId: Long, val plays: Int, val ms: Long)
/** A track and a time: when it was last heard, or added. */
data class Heard(val key: String, val artist: String, val at: Long)
/** How often a track was heard. */
data class KeyCount(val key: String, val n: Int)
/** How many of some tracks a playlist holds. */
data class ListCount(val playlistId: Long, val n: Int)
data class HistoryRow(@Embedded val track: Track, val at: Long, val playId: Long = 0, val playMs: Long = 0)

@Dao
interface MusicDao {
    @Insert suspend fun insertPlay(p: Play): Long
    @Query("UPDATE plays SET ms = MAX(ms, :ms), done = MAX(done, :done) WHERE id = :id") suspend fun heardMore(id: Long, ms: Long, done: Int)
    @Insert suspend fun react(r: Reaction)
    @Query("SELECT * FROM reactions WHERE at >= :since ORDER BY at") suspend fun reactions(since: Long): List<Reaction>
    @Query("DELETE FROM reactions WHERE at < :all OR (at < :skips AND what IN ('skip', 'left', 'removed'))") suspend fun forgetReactions(all: Long, skips: Long)
    /** How often each track was heard. */
    @Query("SELECT trackKey AS `key`, COUNT(*) AS n FROM plays GROUP BY trackKey") suspend fun playCountsOnce(): List<KeyCount>

    /** Tracks still filed under Android's old media addresses (before folder access). */
    @Query("SELECT * FROM tracks WHERE `key` LIKE 'local:content://media/%' OR `key` GLOB 'local:[0-9]*'")
    suspend fun oldLocalTracks(): List<Track>
    @Query("UPDATE playlist_entries SET trackKey = :new WHERE trackKey = :old") suspend fun rekeyEntries(old: String, new: String)
    @Query("UPDATE plays SET trackKey = :new WHERE trackKey = :old") suspend fun rekeyPlays(old: String, new: String)
    @Query("UPDATE OR REPLACE stars SET `key` = 't:' || :new WHERE `key` = 't:' || :old") suspend fun rekeyStars(old: String, new: String)
    @Query("UPDATE playlists SET modifiedAt = :at WHERE id = :id") suspend fun touch(id: Long, at: Long = System.currentTimeMillis())
    @Query("UPDATE playlists SET playedAt = :at WHERE id = :id") suspend fun played(id: Long, at: Long = System.currentTimeMillis())
    /** The most played tracks of all time. */
    @Query("SELECT t.* FROM plays p JOIN tracks t ON t.`key` = p.trackKey GROUP BY p.trackKey ORDER BY COUNT(*) DESC, SUM(p.ms) DESC LIMIT :n")
    fun mostPlayed(n: Int): Flow<List<Track>>
    @Query("SELECT t.* FROM plays p JOIN tracks t ON t.`key` = p.trackKey GROUP BY p.trackKey ORDER BY COUNT(*) DESC, SUM(p.ms) DESC LIMIT :n")
    suspend fun mostPlayedOnce(n: Int): List<Track>
    @Query("DELETE FROM tracks WHERE `key` = :key") suspend fun deleteTrack(key: String)
    @Query("SELECT * FROM tracks WHERE `key` = :key") suspend fun track(key: String): Track?

    // ---- Shared playlists ----
    @Query("SELECT * FROM shared_lists ORDER BY name COLLATE NOCASE") fun sharedLists(): Flow<List<SharedList>>
    @Query("SELECT * FROM shared_lists") suspend fun sharedListsOnce(): List<SharedList>
    @Query("SELECT * FROM shared_lists WHERE id = :id") fun sharedListFlow(id: Long): Flow<SharedList?>
    @Query("SELECT * FROM shared_lists WHERE id = :id") suspend fun sharedList(id: Long): SharedList?
    @Insert suspend fun insertShared(l: SharedList): Long
    @Update suspend fun updateShared(l: SharedList)
    @Query("DELETE FROM shared_lists WHERE id = :id") suspend fun deleteShared(id: Long)
    @Query("UPDATE shared_lists SET fresh = 0 WHERE id = :id") suspend fun seenShared(id: Long)
    @Query("UPDATE shared_lists SET playedAt = :at WHERE id = :id") suspend fun playedShared(id: Long, at: Long = System.currentTimeMillis())
    @Query("SELECT t.* FROM shared_entries e JOIN tracks t ON t.`key` = e.trackKey WHERE e.listId = :id ORDER BY e.position")
    fun sharedTracks(id: Long): Flow<List<Track>>
    @Query("SELECT t.* FROM shared_entries e JOIN tracks t ON t.`key` = e.trackKey WHERE e.listId = :id ORDER BY e.position")
    suspend fun sharedTracksOnce(id: Long): List<Track>
    @Query("SELECT trackKey FROM shared_entries WHERE listId = :id ORDER BY position") suspend fun sharedKeys(id: Long): List<String>
    @Query("DELETE FROM shared_entries WHERE listId = :id") suspend fun clearShared(id: Long)
    @Insert suspend fun insertSharedEntries(e: List<SharedEntry>)
    /** A check's result: the list's details and exactly the songs the site lists, in its order. */
    @Transaction
    suspend fun mirror(l: SharedList, tracks: List<Track>) {
        upsertTracks(tracks.distinctBy { it.key })
        clearShared(l.id)
        tracks.chunked(500).forEachIndexed { c, part -> insertSharedEntries(part.mapIndexed { i, t -> SharedEntry(l.id, c * 500 + i, t.key) }) }
        updateShared(l)
    }
    @Query("SELECT * FROM shared_matches WHERE service = :service AND songId IN (:ids)") suspend fun sharedMatches(service: String, ids: List<String>): List<SharedMatch>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSharedMatches(m: List<SharedMatch>)

    /** Moves everything that pointed at [old] (playlists, history) over to [new]. */
    @Transaction
    suspend fun rekey(old: String, new: Track) {
        upsertTracks(listOf(new)); rekeyEntries(old, new.key); rekeyPlays(old, new.key); rekeyStars(old, new.key)
        if (old != new.key) deleteTrack(old)
    }
    /**
     * A stream that is now on the phone as a file: its playlist entries, stars and listens move to
     * the file. Playlists that already held the file keep it once. (The stream's own row stays, for
     * synced playlists that list it.)
     */
    @Transaction
    suspend fun replaceStream(old: String, file: Track) {
        if (old == file.key) return
        val lists = playlistsWith(old)
        upsertTracks(listOf(file)); rekeyEntries(old, file.key); rekeyPlays(old, file.key); rekeyStars(old, file.key)
        for (id in lists) { val keys = orderedKeys(id); val once = keys.distinct(); if (once.size != keys.size) replaceEntries(id, once) else touch(id) }
    }
    @Query("SELECT t.*, p.at, p.id AS playId, p.ms AS playMs FROM plays p JOIN tracks t ON t.`key` = p.trackKey ORDER BY p.at DESC LIMIT :n")
    fun history(n: Int): Flow<List<HistoryRow>>
    @Query("DELETE FROM plays WHERE id = :id") suspend fun deletePlay(id: Long)
    /** Tracks heard since [since] (for autoplay, which doesn't bring them back soon). */
    @Query("SELECT DISTINCT t.* FROM plays p JOIN tracks t ON t.`key` = p.trackKey WHERE p.at >= :since") suspend fun recentTracks(since: Long): List<Track>
    /** Every artist ever heard. */
    @Query("SELECT DISTINCT t.artist FROM plays p JOIN tracks t ON t.`key` = p.trackKey") suspend fun playedArtists(): List<String>
    // ---- For backups ----
    @Query("SELECT * FROM plays ORDER BY at") suspend fun allPlays(): List<Play>
    @Query("SELECT DISTINCT t.* FROM plays p JOIN tracks t ON t.`key` = p.trackKey") suspend fun playedTracks(): List<Track>
    @Insert suspend fun insertPlays(p: List<Play>)
    @Query("SELECT * FROM renames") suspend fun allRenames(): List<Rename>
    @Query("SELECT t.*, COUNT(*) AS plays, SUM(p.ms) AS ms FROM plays p JOIN tracks t ON t.`key` = p.trackKey WHERE p.at >= :since GROUP BY p.trackKey ORDER BY plays DESC, ms DESC LIMIT :n")
    fun topTracks(since: Long, n: Int): Flow<List<PlayCount>>
    @Query("SELECT t.artist AS artist, COUNT(*) AS plays, SUM(p.ms) AS ms FROM plays p JOIN tracks t ON t.`key` = p.trackKey WHERE p.at >= :since GROUP BY t.artist ORDER BY plays DESC LIMIT :n")
    fun topArtists(since: Long, n: Int): Flow<List<ArtistCount>>
    @Query("SELECT t.album AS album, MAX(t.artist) AS artist, MAX(t.artUri) AS artUri, MAX(t.albumId) AS albumId, COUNT(*) AS plays, SUM(p.ms) AS ms FROM plays p JOIN tracks t ON t.`key` = p.trackKey WHERE p.at >= :since AND t.album IS NOT NULL AND t.album != '' GROUP BY t.album ORDER BY plays DESC, ms DESC LIMIT :n")
    fun topAlbums(since: Long, n: Int): Flow<List<AlbumCount>>
    @Query("SELECT COALESCE(SUM(ms), 0) FROM plays WHERE at >= :since") fun listenedMs(since: Long): Flow<Long>
    @Query("SELECT COUNT(*) FROM plays WHERE at >= :since") fun playCount(since: Long): Flow<Int>

    @Query("SELECT p.id, p.name, p.createdAt, p.online, p.modifiedAt, p.playedAt, (SELECT COUNT(*) FROM playlist_entries e WHERE e.playlistId = p.id) AS count, (SELECT COUNT(*) FROM playlist_entries e WHERE e.playlistId = p.id AND e.trackKey LIKE 'web:%') AS streams, (SELECT COALESCE(SUM(t.durationMs), 0) FROM playlist_entries e JOIN tracks t ON t.`key` = e.trackKey WHERE e.playlistId = p.id) AS durationMs FROM playlists p ORDER BY p.name COLLATE NOCASE")
    fun playlists(): Flow<List<PlaylistSummary>>

    @Query("SELECT t.* FROM playlist_entries e JOIN tracks t ON t.`key` = e.trackKey WHERE e.playlistId = :id ORDER BY e.position")
    fun playlistTracks(id: Long): Flow<List<Track>>

    /** Every stream saved in any playlist, for search. */
    @Query("SELECT DISTINCT t.* FROM playlist_entries e JOIN tracks t ON t.`key` = e.trackKey WHERE t.`key` LIKE 'web:%'")
    fun playlistStreams(): Flow<List<Track>>
    /** The library's streams: those saved in any playlist, and starred ones (they stay after their playlist is deleted). */
    @Query("SELECT t.* FROM tracks t WHERE t.`key` LIKE 'web:%' AND (t.`key` IN (SELECT trackKey FROM playlist_entries) OR ('t:' || t.`key`) IN (SELECT `key` FROM stars))")
    fun libraryStreams(): Flow<List<Track>>

    @Query("SELECT t.* FROM playlist_entries e JOIN tracks t ON t.`key` = e.trackKey WHERE e.playlistId = :id ORDER BY e.position")
    suspend fun playlistTracksOnce(id: Long): List<Track>

    /** Every starred stream, in a playlist or not. */
    @Query("SELECT t.* FROM tracks t WHERE t.`key` LIKE 'web:%' AND ('t:' || t.`key`) IN (SELECT `key` FROM stars)")
    fun starredStreams(): Flow<List<Track>>
    @Query("SELECT `key` FROM stars") fun starKeys(): Flow<List<String>>
    @Query("SELECT `key` FROM stars") suspend fun starKeysOnce(): List<String>
    /** Stars tracks. A stream that isn't in the library has its details saved with its star, so it can be listed. */
    @Transaction
    suspend fun starTracks(tracks: List<Track>) {
        keepTracks(tracks.filter { it.isOnline })
        star(tracks.map { Star("t:${it.key}") })
    }
    /** Saves the details of tracks Playa doesn't know yet; ones it does stay as they are. */
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun keepTracks(tracks: List<Track>)
    /** When each track was last heard, with its artist, for the library's "Played" order. */
    @Query("SELECT t.`key` AS `key`, t.artist AS artist, MAX(p.at) AS at FROM plays p JOIN tracks t ON t.`key` = p.trackKey GROUP BY p.trackKey")
    fun lastHeard(): Flow<List<Heard>>

    // ---- For the cache of streams, the most wanted first ----
    @Query("SELECT t.* FROM plays p JOIN tracks t ON t.`key` = p.trackKey WHERE t.`key` LIKE 'web:%' GROUP BY p.trackKey ORDER BY COUNT(*) DESC, SUM(p.ms) DESC LIMIT :n")
    suspend fun mostPlayedStreams(n: Int): List<Track>
    @Query("SELECT t.* FROM plays p JOIN tracks t ON t.`key` = p.trackKey WHERE t.`key` LIKE 'web:%' GROUP BY p.trackKey ORDER BY MAX(p.at) DESC LIMIT :n")
    suspend fun latestPlayedStreams(n: Int): List<Track>
    @Query("SELECT t.* FROM stars s JOIN tracks t ON s.`key` = 't:' || t.`key` WHERE t.`key` LIKE 'web:%' ORDER BY s.at DESC LIMIT :n")
    suspend fun latestStarredStreams(n: Int): List<Track>
    /** Streams added to playlists before 1.6 have no date: the playlists changed last stand in for one. */
    @Query("SELECT t.* FROM playlist_entries e JOIN tracks t ON t.`key` = e.trackKey JOIN playlists p ON p.id = e.playlistId WHERE t.`key` LIKE 'web:%' GROUP BY t.`key` ORDER BY t.addedAt DESC, MAX(p.modifiedAt) DESC, MAX(e.position) DESC LIMIT :n")
    suspend fun latestAddedStreams(n: Int): List<Track>

    /** How often each track was heard. */
    @Query("SELECT trackKey AS `key`, COUNT(*) AS n FROM plays GROUP BY trackKey") fun playCounts(): Flow<List<KeyCount>>
    /** When [key] was heard, oldest first. */
    @Query("SELECT at FROM plays WHERE trackKey = :key ORDER BY at") suspend fun playTimes(key: String): List<Long>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun star(s: List<Star>)
    @Query("DELETE FROM stars WHERE `key` IN (:keys)") suspend fun unstar(keys: List<String>)
    @Query("DELETE FROM plays") suspend fun clearPlays()
    @Query("SELECT * FROM playlists ORDER BY name COLLATE NOCASE") suspend fun allPlaylists(): List<Playlist>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertTracks(tracks: List<Track>)

    /** Saves tracks' details; a stream renamed in Playa keeps its new name, whatever the site calls it. */
    @Transaction
    suspend fun upsertTracks(tracks: List<Track>) {
        val renamed = HashMap<String, Rename>(); val added = HashMap<String, Long>()
        tracks.filter { it.isOnline }.map { it.key }.distinct().chunked(500).forEach { k ->
            renamesFor(k).forEach { renamed[it.key] = it }
            addedTimes(k).forEach { added[it.key] = it.at }
        }
        insertTracks(tracks.map { t0 ->
            // Only adding to a playlist sets a stream's date; playing it or finding it again doesn't lose it.
            val t = if (t0.isOnline && t0.addedAt == 0L) added[t0.key]?.let { t0.copy(addedAt = it) } ?: t0 else t0
            renamed[t.key]?.let { t.copy(title = it.title, artist = it.artist) } ?: t
        })
    }

    @Query("SELECT `key`, artist, addedAt AS at FROM tracks WHERE `key` IN (:keys) AND addedAt > 0") suspend fun addedTimes(keys: List<String>): List<Heard>
    @Query("SELECT * FROM renames WHERE `key` IN (:keys)") suspend fun renamesFor(keys: List<String>): List<Rename>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putRename(r: Rename)
    @Query("UPDATE tracks SET title = :title, artist = :artist WHERE `key` = :key") suspend fun retitle(key: String, title: String, artist: String)

    /** Renames a stream everywhere Playa lists it (library, playlists, search, history). */
    @Transaction
    suspend fun renameStream(t: Track, title: String, artist: String) {
        upsertTracks(listOf(t))
        putRename(Rename(t.key, title, artist)); retitle(t.key, title, artist)
    }
    @Insert suspend fun insertPlaylist(p: Playlist): Long
    @Insert suspend fun insertEntries(e: List<PlaylistEntry>)
    @Query("UPDATE playlists SET name = :name, modifiedAt = :at WHERE id = :id") suspend fun rename(id: Long, name: String, at: Long = System.currentTimeMillis())
    /** Deletes playlists. Files stay, and so do starred streams; other streams that no playlist holds leave the library. */
    @Query("DELETE FROM playlists WHERE id IN (:ids)") suspend fun deletePlaylists(ids: List<Long>)
    @Query("SELECT * FROM playlists WHERE id IN (:ids)") suspend fun playlistsById(ids: List<Long>): List<Playlist>
    /** Puts a deleted playlist back as it was, under its old id (ids aren't reused, so it's free). */
    @Transaction
    suspend fun restorePlaylist(p: Playlist, keys: List<String>) {
        insertPlaylist(p)
        insertEntries(keys.mapIndexed { i, k -> PlaylistEntry(p.id, i, k) })
    }
    /** Library playlists hold only files; one that's given a stream becomes an online playlist. */
    @Query("UPDATE playlists SET online = 1 WHERE id IN (:ids)") suspend fun makeOnline(ids: List<Long>)
    @Query("SELECT id FROM playlists WHERE name = :name LIMIT 1") suspend fun playlistNamed(name: String): Long?
    @Query("DELETE FROM playlist_entries WHERE playlistId = :id") suspend fun clearEntries(id: Long)
    @Query("SELECT COALESCE(MAX(position) + 1, 0) FROM playlist_entries WHERE playlistId = :id") suspend fun nextPosition(id: Long): Int

    @Transaction
    suspend fun createWith(name: String, tracks: List<Track>, online: Boolean = tracks.any { it.isOnline }, createdAt: Long = System.currentTimeMillis()): Long {
        val tracks = tracks.distinctBy { it.key }
        upsertTracks(tracks.map(::addedNow))
        val id = insertPlaylist(Playlist(name = name, online = online, createdAt = createdAt, modifiedAt = System.currentTimeMillis()))
        insertEntries(tracks.mapIndexed { i, t -> PlaylistEntry(id, i, t.key) })
        return id
    }

    /** A stream's date added is when it last went into a playlist (a file's comes from the file). */
    fun addedNow(t: Track) = if (t.isOnline) t.copy(addedAt = System.currentTimeMillis()) else t

    @Query("SELECT trackKey FROM playlist_entries WHERE playlistId = :id") suspend fun entryKeys(id: Long): List<String>

    /** Adds [tracks] that aren't in the playlist yet (no duplicates). Returns how many were skipped. */
    @Transaction
    suspend fun append(id: Long, tracks: List<Track>): Int {
        val have = entryKeys(id).toHashSet()
        val fresh = tracks.distinctBy { it.key }.filter { it.key !in have }
        if (fresh.isNotEmpty()) {
            upsertTracks(fresh.map(::addedNow))
            val start = nextPosition(id)
            insertEntries(fresh.mapIndexed { i, t -> PlaylistEntry(id, start + i, t.key) })
            touch(id)
        }
        return tracks.size - fresh.size
    }

    /** Which playlists hold any of [keys], and how many of them each holds. */
    @Query("SELECT playlistId, COUNT(DISTINCT trackKey) AS n FROM playlist_entries WHERE trackKey IN (:keys) GROUP BY playlistId")
    fun holding(keys: List<String>): Flow<List<ListCount>>

    /** Takes every entry of [keys] out of a playlist. */
    @Transaction
    suspend fun removeKeys(id: Long, keys: List<String>) {
        val drop = keys.toSet()
        val now = orderedKeys(id)
        if (now.any { it in drop }) replaceEntries(id, now.filterNot { it in drop })
    }

    /** The playlists that hold [key]. */
    @Query("SELECT DISTINCT playlistId FROM playlist_entries WHERE trackKey = :key")
    suspend fun playlistsWith(key: String): List<Long>

    /** A playlist's track keys in order, including any whose track row is missing. */
    @Query("SELECT trackKey FROM playlist_entries WHERE playlistId = :id ORDER BY position")
    suspend fun orderedKeys(id: Long): List<String>

    /** Rewrites a playlist's order, used after removing or moving an entry. */
    @Transaction
    suspend fun replaceEntries(id: Long, keys: List<String>) {
        clearEntries(id)
        insertEntries(keys.mapIndexed { i, k -> PlaylistEntry(id, i, k) })
        touch(id)
    }
}

@Database(entities = [Track::class, Playlist::class, PlaylistEntry::class, Saved::class, Play::class, Star::class, Rename::class,
    SharedList::class, SharedEntry::class, SharedMatch::class, Reaction::class], version = 8, exportSchema = false)
abstract class MusicDb : RoomDatabase() {
    abstract fun dao(): MusicDao

    companion object {
        private val V1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `saved` (`trackKey` TEXT NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`trackKey`))")
            }
        }
        private val V2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN year INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN addedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN trackNo INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN discNo INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE TABLE IF NOT EXISTS `plays` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `trackKey` TEXT NOT NULL, `at` INTEGER NOT NULL, `ms` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_plays_trackKey` ON `plays` (`trackKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_plays_at` ON `plays` (`at`)")
            }
        }
        /**
         * Playlists learn whether they're online or library playlists, and stars arrive. The library is
         * now only files on the phone, so online tracks once saved to it move into an online playlist.
         */
        private val V3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN online INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE playlists SET online = 1 WHERE id IN (SELECT playlistId FROM playlist_entries WHERE trackKey LIKE 'web:%')")
                db.execSQL("CREATE TABLE IF NOT EXISTS `stars` (`key` TEXT NOT NULL, `at` INTEGER NOT NULL, PRIMARY KEY(`key`))")
                db.query("SELECT COUNT(*) FROM saved").use { c ->
                    if (c.moveToFirst() && c.getInt(0) > 0) {
                        db.execSQL("INSERT INTO playlists (name, createdAt, online) VALUES ('Saved online', ${System.currentTimeMillis()}, 1)")
                        db.execSQL("INSERT INTO playlist_entries (playlistId, position, trackKey) SELECT (SELECT MAX(id) FROM playlists), ROW_NUMBER() OVER (ORDER BY addedAt) - 1, trackKey FROM saved")
                    }
                }
            }
        }
        /** Playlists learn when they were last changed and last played, for sorting. */
        private val V4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN modifiedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE playlists ADD COLUMN playedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE playlists SET modifiedAt = createdAt")
            }
        }
        /** Streams can be renamed. */
        private val V5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `renames` (`key` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, PRIMARY KEY(`key`))")
            }
        }
        /** Shared playlists (from Spotify, Apple Music, YouTube), kept apart from the library's. */
        private val V6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `shared_lists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `url` TEXT NOT NULL, `service` TEXT NOT NULL, `name` TEXT NOT NULL, `art` TEXT, `total` INTEGER NOT NULL, `listed` INTEGER NOT NULL, `missing` TEXT NOT NULL, `checkedAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `playedAt` INTEGER NOT NULL, `fresh` INTEGER NOT NULL, `error` TEXT, `keyed` INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `shared_entries` (`listId` INTEGER NOT NULL, `position` INTEGER NOT NULL, `trackKey` TEXT NOT NULL, PRIMARY KEY(`listId`, `position`), FOREIGN KEY(`listId`) REFERENCES `shared_lists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_shared_entries_trackKey` ON `shared_entries` (`trackKey`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `shared_matches` (`service` TEXT NOT NULL, `songId` TEXT NOT NULL, `trackKey` TEXT, `at` INTEGER NOT NULL, PRIMARY KEY(`service`, `songId`))")
            }
        }
        /** Listens learn how they ended, and what's skipped or saved is noted for autoplay. */
        private val V7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE plays ADD COLUMN done INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE TABLE IF NOT EXISTS `reactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `trackKey` TEXT NOT NULL, `artist` TEXT NOT NULL, `title` TEXT NOT NULL, `what` TEXT NOT NULL, `via` TEXT NOT NULL, `at` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_reactions_at` ON `reactions` (`at`)")
            }
        }
        fun open(ctx: Context) = Room.databaseBuilder(ctx, MusicDb::class.java, "music.db").addMigrations(V1_2, V2_3, V3_4, V4_5, V5_6, V6_7, V7_8).build()
    }
}
