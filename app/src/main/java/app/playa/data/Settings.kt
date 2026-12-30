package app.playa.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

// A file that can't be read (cut short by a crash or a full disk) starts over; without this every launch would crash.
internal val STARTS_OVER = ReplaceFileCorruptionHandler { android.util.Log.e("Playa", "settings unreadable, starting over", it); emptyPreferences() }
private val Context.store by preferencesDataStore("settings", corruptionHandler = STARTS_OVER)

class Settings(private val store: DataStore<Preferences>, private val scope: CoroutineScope) {
    constructor(ctx: Context, scope: CoroutineScope) : this(ctx.store, scope)

    /** What's on disk, less anything of the wrong type (an old restore could leave that behind). */
    private val initial = runBlocking {
        try { store.data.first() } catch (e: java.io.IOException) { android.util.Log.e("Playa", "settings can't be read", e); emptyPreferences() }
    }.toMutablePreferences().also(::mend).toPreferences()
    private fun mend(p: MutablePreferences) = p.asMap().forEach { (k, v) -> if (SettingsSchema.clean(k.name, v) == null) p.remove(k) }
    /**
     * The settings as the app sees them. A change shows here at once and is written to disk after,
     * so a tap answers in the same frame instead of waiting for the file to be saved. Playa is the
     * only writer, so what's on disk never differs from this except while a write is on its way.
     */
    private val prefs = MutableStateFlow(initial)
    /** Changes waiting to be written, in the order they were made. */
    private val writes = kotlinx.coroutines.channels.Channel<(MutablePreferences) -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)

    init {
        writes.trySend(::mend)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            for (first in writes) {
                // Changes made while the last write was saving go to disk together.
                val batch = mutableListOf(first)
                while (true) batch += writes.tryReceive().getOrNull() ?: break
                runCatching { store.edit { p -> batch.forEach { it(p) } } }
                    .onFailure { android.util.Log.w("Playa", "Couldn't save settings", it) }
            }
        }
    }

    private fun change(f: (MutablePreferences) -> Unit) {
        prefs.update { old -> old.toMutablePreferences().also(f).toPreferences() }
        writes.trySend(f)
    }

    private fun <T> pref(key: Preferences.Key<T>, default: T): StateFlow<T> =
        prefs.map { it[key] ?: default }.stateIn(scope, SharingStarted.Eagerly, initial[key] ?: default)
    @Suppress("UNCHECKED_CAST")
    private fun <T> set(key: Preferences.Key<T>, v: T) { val w = (if (v is String) SettingsSchema.whole(v) else v) as T; change { it[key] = w } }
    /**
     * Changes a value from what it is at the moment of the change, not from what a screen last read:
     * two quick changes (removing two searches) each keep the other's.
     */
    private fun <T> update(key: Preferences.Key<T>, f: (T?) -> T) = change { p -> p[key] = f(p[key]).let { @Suppress("UNCHECKED_CAST") ((if (it is String) SettingsSchema.whole(it) else it) as T) } }

    private val kOffline = booleanPreferencesKey("offline_only")
    private val kScript = stringPreferencesKey("naming_script")
    private val kFolder = stringPreferencesKey("library_tree")
    private val kFolders = stringSetPreferencesKey("music_trees")
    private val kContact = stringPreferencesKey("mb_contact")
    private val kAccent = stringPreferencesKey("accent")
    private val kStreamWaves = booleanPreferencesKey("stream_waveforms")
    private val kSection = stringPreferencesKey("last_section")
    private val kTab = stringPreferencesKey("library_tab")
    private val kSort = stringPreferencesKey("library_sort")
    private val kStarred = booleanPreferencesKey("library_starred")
    private val kTrackSort = stringPreferencesKey("track_sort")
    private val kPlaylistSort = stringPreferencesKey("playlist_sort")
    private val kHistory = stringPreferencesKey("search_history")
    private val kAutoTag = booleanPreferencesKey("auto_tag")
    private val kTagLog = stringPreferencesKey("auto_tag_log")

    /** When true, nothing in the app may touch the network. See NetGate. */
    val offlineOnly = pref(kOffline, false)
    /** Picard file naming script, evaluated by PicardScript. */
    val namingScript = pref(kScript, DEFAULT_SCRIPT)
    /** Folders (tree URIs from Android's folder picker) that Playa may read. Nothing else on the phone. */
    val musicFolders = pref(kFolders, emptySet())
    /** The chosen folder tagged files are renamed and moved into (a tree URI), or "" for "leave them where they are". */
    val libraryFolder = pref(kFolder, "")
    fun setMusicFolders(v: Set<String>) = set(kFolders, v)
    /** The welcome tour has been seen (or skipped). Someone who already chose folders before it existed doesn't get it. */
    private val kIntro = booleanPreferencesKey("intro_seen")
    val introSeen: StateFlow<Boolean> = prefs.map { it[kIntro] ?: !it[kFolders].isNullOrEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, initial[kIntro] ?: !initial[kFolders].isNullOrEmpty())
    fun setIntroSeen(v: Boolean) = set(kIntro, v)
    private val kTips = stringSetPreferencesKey("tips")
    /** The one-line hints already shown. */
    val tips: StateFlow<Set<String>> = prefs.map { it[kTips] ?: emptySet() }.stateIn(scope, SharingStarted.Eagerly, initial[kTips] ?: emptySet())
    fun setTip(id: String) = change { p -> p[kTips] = (p[kTips] ?: emptySet()) + id }
    /** Optional contact for MusicBrainz's User-Agent. Empty = none sent. */
    val mbContact = pref(kContact, "")
    val accent = pref(kAccent, "red")
    /** Decode streamed tracks for their waveform (costs about one extra download per track). */
    val streamWaveforms = pref(kStreamWaves, true)

    /** Where the app was left, so it opens there again. */
    val lastSection = pref(kSection, "Library")
    val libraryTab = pref(kTab, "Tracks")
    /** "A–Z", "Year" or "Added". */
    val librarySort = pref(kSort, "A–Z")
    fun setLastSection(v: String) = set(kSection, v)
    fun setLibraryTab(v: String) = set(kTab, v)
    fun setLibrarySort(v: String) = set(kSort, v)

    /** Tracks: "A–Z", "Added" or "Released". Playlists: "Played", "Modified" or "A–Z". */
    val trackSort = pref(kTrackSort, "A–Z")
    val playlistSort = pref(kPlaylistSort, "Played")
    fun setTrackSort(v: String) = set(kTrackSort, v)
    fun setPlaylistSort(v: String) = set(kPlaylistSort, v)

    /** Library shows only starred albums, tracks and playlists. */
    val starredOnly = pref(kStarred, false)
    fun setStarredOnly(v: Boolean) = set(kStarred, v)

    /** The library also lists streams saved in playlists (not when offline only); they can then be starred and renamed. */
    private val kLibStreams = booleanPreferencesKey("library_streams")
    val libraryStreams = pref(kLibStreams, false)
    fun setLibraryStreams(v: Boolean) = set(kLibStreams, v)

    /** Recent searches, newest first. */
    private fun splitLines(s: String?) = s?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
    // Shown from memory, so a row goes the moment it's removed; saved behind.
    private val history = kotlinx.coroutines.flow.MutableStateFlow(splitLines(initial[kHistory]))
    val searchHistory: StateFlow<List<String>> = history
    fun rememberSearch(query: String) {
        val q = query.trim().replace('\n', ' '); if (q.isEmpty()) return
        fun add(l: List<String>) = (listOf(q) + l.filterNot { it.equals(q, true) }).take(30)
        history.value = add(history.value)
        update(kHistory) { add(splitLines(it)).joinToString("\n") }
    }
    fun forget(query: String) {
        history.value = history.value - query
        update(kHistory) { splitLines(it).filterNot { l -> l == query }.joinToString("\n") }
    }
    fun clearSearchHistory() { history.value = emptyList(); set(kHistory, "") }

    /** Tag new files with MusicBrainz when Playa starts, if the match is certain. */
    val autoTag = pref(kAutoTag, true)
    fun setAutoTag(v: Boolean) = set(kAutoTag, v)
    /** What auto-tagging last did, one line per file, newest first. */
    val autoTagLog = prefs.map { it[kTagLog] ?: "" }.stateIn(scope, SharingStarted.Eagerly, initial[kTagLog] ?: "")
    fun logAutoTag(lines: List<String>) { if (lines.isNotEmpty()) update(kTagLog) { old -> (lines + splitLines(old)).take(100).joinToString("\n") } }

    fun logAutoTagClear() = set(kTagLog, "")

    // ---- Home feed ----
    private val kShelfOpen = booleanPreferencesKey("playlists_open")
    private val kHomeSort = stringPreferencesKey("home_sort")
    /** The playlists row on the home feed is shown (tap PLAYLISTS to fold it). */
    val playlistsOpen = pref(kShelfOpen, true)
    fun setPlaylistsOpen(v: Boolean) = set(kShelfOpen, v)
    private val kHomeTab = stringPreferencesKey("home_tab")
    /** Which row the home feed's tabs show: "Playlists" or "Shared". */
    val homeTab = pref(kHomeTab, "Playlists")
    fun setHomeTab(v: String) = set(kHomeTab, v)
    private val kSharedSort = stringPreferencesKey("shared_sort")
    /** How the Sync tab (stored as "Shared") orders its lists: "Played", "Added" or "A–Z". */
    val sharedSort = pref(kSharedSort, "Played")
    fun setSharedSort(v: String) = set(kSharedSort, v)
    private val kTabsAt = stringPreferencesKey("home_tabs_at")
    /** Where the Home tabs (with sort and ★) sit: "Top", under the title, or "Bottom", above the player. */
    val homeTabsAt = pref(kTabsAt, "Top")
    fun setHomeTabsAt(v: String) = set(kTabsAt, v)
    /** Home feed order: "A–Z" (artists), "Released" (years) or "Played" (artists, the last heard first). */
    val homeSort = pref(kHomeSort, "A–Z")
    fun setHomeSort(v: String) = set(kHomeSort, v)

    // ---- Playlists ----
    private val kPinned = stringSetPreferencesKey("pinned_playlists")
    private val kPrefix = stringPreferencesKey("playlist_prefix")
    private val kFolderLists = stringSetPreferencesKey("folder_playlists")
    private val kArtSeeds = stringPreferencesKey("art_seeds")
    /** The pinned lists in the order they were pinned (newest last); kept beside the old unordered set. */
    private val kPinnedOrder = stringPreferencesKey("pinned_order")
    private fun pinOrder(p: Preferences): List<String> = p[kPinnedOrder]?.split('\n')?.filter { it.isNotBlank() }
        ?: p[kPinned]?.sorted() ?: emptyList()
    /**
     * Playlists ("pl:12") and automatic lists ("auto:most") shown first in the row, in the order
     * they were pinned (the newest at the right end of them), whatever the row's sort or filter.
     */
    val pinned: StateFlow<List<String>> = prefs.map(::pinOrder).stateIn(scope, SharingStarted.Eagerly, pinOrder(initial))
    fun setPinned(id: String, on: Boolean) = setPinned(listOf(id), on)
    fun setPinned(ids: Collection<String>, on: Boolean) = change { p ->
        val old = pinOrder(p)
        val new = if (on) old + ids.filter { it !in old } else old.filter { it !in ids }
        p[kPinnedOrder] = new.joinToString("\n"); p[kPinned] = new.toSet()
    }
    /** Pins [id] back at [index] in the pinned order (a deleted playlist coming back). */
    fun pinAt(id: String, index: Int) = change { p ->
        val old = pinOrder(p).filter { it != id }
        val new = old.toMutableList().apply { add(index.coerceIn(0, size), id) }
        p[kPinnedOrder] = new.joinToString("\n"); p[kPinned] = new.toSet()
    }
    /** Put in front of the name of every playlist you make or import ("" = none). */
    val playlistPrefix = pref(kPrefix, "")
    fun setPlaylistPrefix(v: String) = set(kPrefix, v)
    fun prefixed(name: String): String { val p = playlistPrefix.value; return if (p.isEmpty() || name.startsWith(p)) name else p + name }
    /** Folders shown as automatic playlists (their path, "Music/Some folder"). */
    val folderPlaylists = pref(kFolderLists, emptySet())
    fun setFolderPlaylist(path: String, on: Boolean) = update(kFolderLists) { old -> (old ?: emptySet()).let { if (on) it + path else it - path } }
    /** Extra seed per playlist key, bumped by "New art" so the picture changes but keeps its style. */
    val artSeeds = prefs.map { p -> seeds(p[kArtSeeds]) }.stateIn(scope, SharingStarted.Eagerly, seeds(initial[kArtSeeds]))
    private fun seeds(s: String?) = s?.split('\n')?.mapNotNull { l -> l.split('=').takeIf { it.size == 2 }?.let { it[0] to (it[1].toIntOrNull() ?: 0) } }?.toMap() ?: emptyMap()
    fun newArt(key: String) = newArt(listOf(key))
    fun newArt(keys: Collection<String>) = update(kArtSeeds) { old -> seeds(old).let { m -> m + keys.associateWith { (m[it] ?: 0) + 1 } }.entries.joinToString("\n") { "${it.key}=${it.value}" } }

    // ---- Playlist art: a style and an effect for each kind of playlist ----
    private fun kArt(kind: String) = stringPreferencesKey("art_$kind")
    private fun kFx(kind: String) = stringPreferencesKey("fx_$kind")
    private val kHolo = stringPreferencesKey("holo_motion")
    /** [kind] is "library", "online" or "auto". Styles: "Dithered" or "Gradient". */
    fun artStyle(kind: String) = arts.getOrPut("style $kind") { pref(kArt(kind), if (kind == "auto") "Gradient" else "Dithered") }
    /** One flow for each kind, however many pictures ask for it. */
    private val arts = java.util.concurrent.ConcurrentHashMap<String, StateFlow<String>>()
    fun setArtStyle(kind: String, v: String) = set(kArt(kind), v)
    /** Effects: "None" or "Holographic". */
    fun artEffect(kind: String) = arts.getOrPut("effect $kind") { pref(kFx(kind), if (kind == "online") "Holographic" else "None") }
    fun setArtEffect(kind: String, v: String) = set(kFx(kind), v)
    /** How the holographic sheen moves: "Tilt" (with the phone), "Static" or "Shimmer". */
    val holoMotion = pref(kHolo, "Tilt")
    fun setHoloMotion(v: String) = set(kHolo, v)

    // ---- Search and downloads ----
    private val kSearchSingle = booleanPreferencesKey("search_play_single")
    private val kDlFormat = stringPreferencesKey("download_format")
    private val kAddVia = stringPreferencesKey("add_via")
    /** Playing a search result plays only that track (the other results aren't queued). */
    val searchPlaysSingle = pref(kSearchSingle, true)
    fun setSearchPlaysSingle(v: Boolean) = set(kSearchSingle, v)
    /** In-app downloads: "M4A" (taggable AAC) or "Best" (highest bitrate, often Opus). */
    val downloadFormat = pref(kDlFormat, "M4A")
    fun setDownloadFormat(v: String) = set(kDlFormat, v)
    private val kWifiOnly = booleanPreferencesKey("wifi_only")
    /** Downloads and stream waveforms wait for Wi-Fi (an unmetered network). Off by default. */
    val wifiOnly = pref(kWifiOnly, false)
    fun setWifiOnly(v: Boolean) = set(kWifiOnly, v)
    private val kCache = intPreferencesKey("cache_mb")
    /** The most the cache of streams may take, in MB (0 = no cache). */
    val cacheMb = pref(kCache, 1024)
    fun setCacheMb(v: Int) = set(kCache, v.coerceIn(0, 1024 * 1024))
    /** Add to library: "Ask" (choose each time), "Playa" (download in the app) or "Seeker". */
    val addVia = prefs.map { (it[kAddVia] ?: "Ask").let { v -> if (v == "In-app") "Playa" else v } }
        .stateIn(scope, SharingStarted.Eagerly, (initial[kAddVia] ?: "Ask").let { v -> if (v == "In-app") "Playa" else v })
    fun setAddVia(v: String) = set(kAddVia, v)

    // ---- Selection bar, sheen colours, new releases ----
    private val kQuick = stringPreferencesKey("quick_actions")
    private val kHoloColours = stringPreferencesKey("holo_colours")
    private val kReleaseWeeks = intPreferencesKey("release_weeks")
    private val kReleaseNotify = booleanPreferencesKey("release_notify")
    private val kReleaseSeen = stringPreferencesKey("release_seen")
    /** Up to three actions shown as buttons when something is selected (the rest stay under ⋮). */
    val quickActions = prefs.map { quick(it[kQuick]) }.stateIn(scope, SharingStarted.Eagerly, quick(initial[kQuick]))
    private fun quick(s: String?) = // "Add to library" became the same thing as "Add to playlist" in 1.4.
        s?.split('\n')?.filter { it.isNotBlank() }?.map { if (it == "Add to library") "Add to playlist" else it }?.distinct() ?: listOf("Add to playlist", "Play next")
    fun setQuickActions(v: List<String>) = set(kQuick, v.take(3).joinToString("\n"))
    /** Holographic sheen colours: "Random" (made up per playlist) or "Cover" (taken from the picture: silver for black-and-white art). */
    val holoColours = pref(kHoloColours, "Random")
    fun setHoloColours(v: String) = set(kHoloColours, v)
    /** "New from your artists" lists releases from the last this-many weeks (1–4). */
    val releaseWeeks = pref(kReleaseWeeks, 2)
    fun setReleaseWeeks(v: Int) = set(kReleaseWeeks, v.coerceIn(1, 4))
    /** A phone notification when an artist you have puts out something new. Off unless turned on. */
    val releaseNotify = pref(kReleaseNotify, false)
    fun setReleaseNotify(v: Boolean) = set(kReleaseNotify, v)
    /** Release ids already seen in "New from your artists" (so the dot marks only fresh ones). */
    val releaseSeen = pref(kReleaseSeen, "")
    fun setReleaseSeen(v: String) = set(kReleaseSeen, v)

    // ---- Light, dark and night ----
    private val kTheme = stringPreferencesKey("theme")
    private val kNight = stringPreferencesKey("night_light")
    private val kNightFrom = intPreferencesKey("night_from")
    private val kNightTo = intPreferencesKey("night_to")
    private val kNightK = intPreferencesKey("night_kelvin")
    /** What the night light was before it was switched on by hand. */
    private val kNightBefore = stringPreferencesKey("night_before")
    private val kNightSnooze = longPreferencesKey("night_snooze")
    /** "Dark", "Light" or "System" (follows the phone). */
    val theme = pref(kTheme, "Dark")
    fun setTheme(v: String) = set(kTheme, v)
    /** Night light: "Off", "On" or "Routine" (between [nightFrom] and [nightTo], minutes after midnight). */
    val nightLight = pref(kNight, "Off")
    fun setNightLight(v: String) = change { p -> p[kNight] = v; p[kNightSnooze] = 0L; p.remove(kNightBefore) }
    /**
     * Night mode on or off now, whatever theme is chosen. A routine isn't lost by it: switched off, it
     * comes back the next evening; switched on early, it's a routine again once it's switched off.
     */
    fun toggleNight() {
        val on = nightOn(); val ends = nightEnds(); val inRoutine = inRoutine()
        change { p ->
            val mode = p[kNight] ?: "Off"
            when {
                on && mode == "Routine" -> p[kNightSnooze] = ends
                on -> {
                    val back = p[kNightBefore] ?: "Off"
                    p[kNight] = back; p.remove(kNightBefore)
                    p[kNightSnooze] = if (back == "Routine" && inRoutine) ends else 0L
                }
                mode == "Routine" && (p[kNightSnooze] ?: 0L) > System.currentTimeMillis() && inRoutine -> p[kNightSnooze] = 0L
                else -> { if (mode == "Routine") p[kNightBefore] = mode; p[kNight] = "On"; p[kNightSnooze] = 0L }
            }
        }
    }
    val nightFrom = pref(kNightFrom, 22 * 60)
    fun setNightFrom(v: Int) = set(kNightFrom, v.mod(24 * 60))
    val nightTo = pref(kNightTo, 7 * 60)
    fun setNightTo(v: Int) = set(kNightTo, v.mod(24 * 60))
    /** The night light's colour temperature, 1,000–3,400 K. */
    val nightKelvin = pref(kNightK, 1000)
    fun setNightKelvin(v: Int) = set(kNightK, v.coerceIn(1000, 3400))
    /** The routine turned off by hand until this time (epoch ms; 0 = not). */
    val nightSnooze = pref(kNightSnooze, 0L)
    fun setNightSnooze(v: Long) = set(kNightSnooze, v)

    /** Whether the night light is on at [now]. */
    fun nightOn(now: java.time.LocalDateTime = java.time.LocalDateTime.now()): Boolean = when (nightLight.value) {
        "On" -> true
        "Routine" -> inRoutine(now) && System.currentTimeMillis() >= nightSnooze.value
        else -> false
    }
    /** Whether [now] is between the routine's hours. */
    private fun inRoutine(now: java.time.LocalDateTime = java.time.LocalDateTime.now()): Boolean {
        val m = now.hour * 60 + now.minute
        val from = nightFrom.value; val to = nightTo.value
        return if (from <= to) m in from until to else m >= from || m < to
    }
    /** When the routine's window now running ends (epoch ms), for snoozing it. */
    fun nightEnds(): Long {
        val now = java.time.LocalDateTime.now()
        var end = now.toLocalDate().atStartOfDay().plusMinutes(nightTo.value.toLong())
        if (!end.isAfter(now)) end = end.plusDays(1)
        return end.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    private val kAutoDl = stringSetPreferencesKey("auto_download_lists")
    /** Playlists ("pl:12") and synced ones ("sh:3") whose streams are downloaded with Playa as they arrive. */
    val autoDownload = pref(kAutoDl, emptySet())
    fun setAutoDownload(key: String, on: Boolean) = update(kAutoDl) { old -> (old ?: emptySet()).let { if (on) it + key else it - key } }

    // ---- Behaviour made adjustable ----
    private val kSwipeShort = stringPreferencesKey("swipe_short")
    private val kSwipeLong = stringPreferencesKey("swipe_long")
    private val kSheenFade = intPreferencesKey("sheen_fade_s")
    private val kEdgeSpeed = stringPreferencesKey("edge_speed")
    private val kSearchSource = stringPreferencesKey("search_source")
    /** A short swipe left to right: "Play next" or "Add to queue". */
    val swipeShort = pref(kSwipeShort, "Play next")
    fun setSwipeShort(v: String) = set(kSwipeShort, v)
    /** A long swipe left to right: "Add to queue", "Play next" or "None". */
    val swipeLong = pref(kSwipeLong, "Add to queue")
    fun setSwipeLong(v: String) = set(kSwipeLong, v)
    /** Seconds of stillness before sheens fade away. */
    val sheenFade = pref(kSheenFade, 5)
    fun setSheenFade(v: Int) = set(kSheenFade, v.coerceIn(2, 120))
    /** How fast lists scroll when a finger is held at their edge: "Slow", "Normal" or "Fast". */
    val edgeSpeed = pref(kEdgeSpeed, "Normal")
    fun setEdgeSpeed(v: String) = set(kEdgeSpeed, v)
    /** Where online search starts: a Source label ("YouTube Music", …). */
    val searchSource = pref(kSearchSource, "YouTube Music")
    fun setSearchSource(v: String) = set(kSearchSource, v)

    // ---- All settings at once: backups and "Restore to defaults" ----
    /** Not settings but the library itself, or places: never reset, never carried to another phone. */
    private val local = setOf("library_tree", "music_trees", "search_history", "auto_tag_log", "release_seen", "night_snooze", "last_section", "intro_seen", "tips")

    /** Every setting as JSON (typed), for a backup. */
    fun exportJson(): org.json.JSONObject {
        val o = org.json.JSONObject()
        prefs.value.asMap().forEach { (k, v) ->
            if (k.name in local) return@forEach
            val e = org.json.JSONObject()
            when (v) {
                is Boolean -> e.put("b", v)
                is Int -> e.put("i", v)
                is Long -> e.put("l", v)
                is String -> e.put("s", v)
                is Set<*> -> e.put("set", org.json.JSONArray(v.map { it.toString() }))
                else -> return@forEach
            }
            o.put(k.name, e)
        }
        return o
    }

    /**
     * Puts back settings from [exportJson]: only keys Playa knows, of the type and within the limits
     * it uses; the rest are skipped. [ids] gives a restored playlist's id here for its id in the
     * backup ("pl:12"); null if the backup doesn't say, and then what goes by id is left as it is.
     * Returns how many were put back.
     */
    fun importJson(o: org.json.JSONObject, ids: Map<String, String>? = null): Int {
        val good = o.keys().asSequence().filter { it !in local }.mapNotNull { k ->
            val v = o.optJSONObject(k)?.let { SettingsSchema.read(k, it) } ?: return@mapNotNull null
            SettingsSchema.relinked(k, v, ids)?.let { k to it }
        }.toList()
        change { p -> good.forEach { (k, v) -> SettingsSchema.put(p, k, v) } }
        return good.size
    }

    /** Takes [resetToDefaults] back: [o] is what [exportJson] gave just before, so every list is still the one it was. */
    fun undoReset(o: org.json.JSONObject) = importJson(o, Regex("(pl|sh):\\d+").findAll(o.toString()).associate { it.value to it.value })

    /** Every setting back to how Playa comes (the music folders, history and logs stay). */
    fun resetToDefaults() = change { p -> p.asMap().keys.filter { it.name !in local }.forEach { p.remove(it) } }

    private val kRail = stringPreferencesKey("rail_side")
    /** Which edge the scroll rail (A–Z, years) sits on: "Right" or "Left". */
    val railSide = pref(kRail, "Right")
    fun setRailSide(v: String) = set(kRail, v)

    // ---- Playback (all off unless turned on) ----
    private val kReplayGain = stringPreferencesKey("replay_gain")
    private val kEq = stringPreferencesKey("equalizer")
    private val kSleep = booleanPreferencesKey("sleep_timer")
    /** "Off", "Track" or "Album": evens out loudness using the files' ReplayGain tags. */
    val replayGain = pref(kReplayGain, "Off")
    fun setReplayGain(v: String) = set(kReplayGain, v)
    /** Old: "Off" or one of libVLC's presets (carried over into the bands below once, then "Off"). */
    val equalizer = pref(kEq, "Off")
    fun setEqualizer(v: String) = set(kEq, v)
    private val kEqOn = booleanPreferencesKey("eq_on")
    private val kEqBands = stringPreferencesKey("eq_bands")
    private val kEqPresets = stringPreferencesKey("eq_presets")
    /** The equaliser is on. */
    val eqOn = pref(kEqOn, false)
    fun setEqOn(v: Boolean) = set(kEqOn, v)
    /** dB per band, comma-separated ("" = all flat). */
    val eqBands = pref(kEqBands, "")
    fun setEqBands(v: FloatArray) = set(kEqBands, v.joinToString(",") { "%.1f".format(java.util.Locale.ROOT, it) })
    /** Your presets: "name=dB,dB,…" one per line. */
    val eqPresets = pref(kEqPresets, "")
    fun setEqPresets(v: Map<String, FloatArray>) = set(kEqPresets, v.entries.joinToString("\n") { (n, b) -> n.replace("\n", " ").replace("=", "-") + "=" + b.joinToString(",") { "%.1f".format(java.util.Locale.ROOT, it) } })
    /** Reading the equaliser text back. */
    object EqText {
        fun bands(s: String, n: Int): FloatArray = s.split(',').mapNotNull { it.trim().toFloatOrNull() }.let { l -> FloatArray(n) { l.getOrElse(it) { 0f } } }
        fun presets(s: String, n: Int): LinkedHashMap<String, FloatArray> = LinkedHashMap<String, FloatArray>().apply {
            s.lines().forEach { l -> val i = l.indexOf('='); if (i > 0) put(l.substring(0, i), bands(l.substring(i + 1), n)) }
        }
    }
    private val kPauseOthers = booleanPreferencesKey("pause_for_others")
    /** Pause (and stay paused) when another app starts playing; other players pause when Playa starts. */
    val pauseForOthers = pref(kPauseOthers, true)
    fun setPauseForOthers(v: Boolean) = set(kPauseOthers, v)
    /** Shows Sleep timer in Now Playing's + menu. */
    val sleepTimer = pref(kSleep, false)
    fun setSleepTimer(v: Boolean) = set(kSleep, v)
    private val kAutoplay = booleanPreferencesKey("autoplay")
    private val kAutoLean = stringPreferencesKey("autoplay_lean")
    private val kAutoOrder = stringPreferencesKey("autoplay_order")
    /** When the queue runs out, more is added (the ∞ line under the queue turns it on and off). */
    val autoplay = pref(kAutoplay, false)
    fun setAutoplay(v: Boolean) = set(kAutoplay, v)
    /** "Familiar", "Balanced" or "Discover": the share of artists new to you. */
    val autoplayLean = pref(kAutoLean, "Discover")
    fun setAutoplayLean(v: String) = set(kAutoLean, v)
    /** "Playa" (chosen and sequenced) or "YouTube Music" (the radio's own order). */
    val autoplayOrder = pref(kAutoOrder, "Playa")
    fun setAutoplayOrder(v: String) = set(kAutoOrder, v)
    private val kResume = booleanPreferencesKey("resume_long")
    private val kResumeMin = intPreferencesKey("resume_minutes")
    /** Long tracks (mixes, shows) carry on where they were left. */
    val resumeLong = pref(kResume, true)
    fun setResumeLong(v: Boolean) = set(kResume, v)
    /** How long a track must be to count as long, in minutes. */
    val resumeMinutes = pref(kResumeMin, 20)
    fun setResumeMinutes(v: Int) = set(kResumeMin, v.coerceIn(5, 120))

    fun setOffline(v: Boolean) = set(kOffline, v)
    fun setScript(v: String) = set(kScript, v.ifBlank { DEFAULT_SCRIPT })
    fun setLibraryFolder(v: String) = set(kFolder, v)
    fun setMbContact(v: String) = set(kContact, v.trim())
    fun setAccent(v: String) = set(kAccent, v)
    fun setStreamWaveforms(v: Boolean) = set(kStreamWaves, v)

    companion object {
        val DEFAULT_SCRIPT = """
            ${'$'}if2(%albumartist%,%artist%)/
            ${'$'}left(%date%,4) - ${'$'}if(%albumartist%,%album%/,)
            ${'$'}if(${'$'}gt(%totaldiscs%,1),${'$'}if(${'$'}gt(%totaldiscs%,9),${'$'}num(%discnumber%,2),%discnumber%)-,)${'$'}if(${'$'}and(%albumartist%,%tracknumber%),${'$'}num(%tracknumber%,2) ,)${'$'}if(%_multiartist%,%artist% - ,)%title%
        """.trimIndent()
    }
}
