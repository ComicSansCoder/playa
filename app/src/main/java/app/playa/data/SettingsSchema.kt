package app.playa.data

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import org.json.JSONObject

/**
 * What each setting in [Settings] is. DataStore tells keys apart by name alone, so a value of
 * another type under a known name is only noticed when it's read, as a crash. Anything that comes
 * from outside (a backup), and what's on disk at launch, is checked against this first.
 */
object SettingsSchema {
    private enum class T { BOOL, INT, LONG, TEXT, SET }

    private val types: Map<String, T> = buildMap {
        for (k in listOf("offline_only", "stream_waveforms", "library_starred", "auto_tag", "intro_seen", "library_streams", "playlists_open", "search_play_single",
            "wifi_only", "release_notify", "sleep_timer", "eq_on", "pause_for_others", "autoplay", "resume_long")) put(k, T.BOOL)
        for (k in listOf("cache_mb", "release_weeks", "night_from", "night_to", "night_kelvin", "sheen_fade_s", "resume_minutes")) put(k, T.INT)
        put("night_snooze", T.LONG)
        for (k in listOf("music_trees", "pinned_playlists", "folder_playlists", "auto_download_lists", "tips")) put(k, T.SET)
        for (k in listOf("naming_script", "library_tree", "mb_contact", "accent", "last_section", "library_tab", "library_sort", "track_sort", "playlist_sort", "search_history",
            "auto_tag_log", "home_sort", "home_tab", "shared_sort", "home_tabs_at", "playlist_prefix", "art_seeds", "pinned_order", "holo_motion", "download_format", "add_via",
            "quick_actions", "holo_colours", "release_seen", "theme", "night_light", "night_before", "swipe_short", "swipe_long", "edge_speed", "search_source", "rail_side", "replay_gain",
            "equalizer", "eq_bands", "eq_presets", "autoplay_lean", "autoplay_order")) put(k, T.TEXT)
        for (kind in listOf("library", "online", "auto")) { put("art_$kind", T.TEXT); put("fx_$kind", T.TEXT) }
    }

    /** The same limits the setters keep to. */
    private val limits = mapOf("cache_mb" to 0..1024 * 1024, "release_weeks" to 1..4, "night_from" to 0..1439, "night_to" to 0..1439,
        "night_kelvin" to 1000..3400, "sheen_fade_s" to 2..120, "resume_minutes" to 5..120)

    val names: Set<String> get() = types.keys

    /** [v] as setting [name] may hold it, or null if it's of the wrong type. A name not listed here passes: nothing reads it. */
    fun clean(name: String, v: Any): Any? = when (types[name]) {
        null -> v
        T.BOOL -> v as? Boolean
        T.INT -> (v as? Int)?.let { n -> limits[name]?.let { n.coerceIn(it) } ?: n }
        T.LONG -> v as? Long
        T.TEXT -> v as? String
        T.SET -> (v as? Set<*>)?.takeIf { s -> s.all { it is String } }
    }

    /** A backup's entry for [name], or null if Playa has no such setting or the value isn't one. */
    fun read(name: String, e: JSONObject): Any? {
        val v: Any? = when (types[name] ?: return null) {
            T.BOOL -> e.opt("b") as? Boolean
            T.INT -> (e.opt("i") as? Number)?.toInt()
            T.LONG -> (e.opt("l") as? Number)?.toLong()
            T.TEXT -> (e.opt("s") as? String)?.let { whole(it.take(20_000)) }
            T.SET -> e.optJSONArray("set")?.let { a -> (0 until a.length()).mapNotNullTo(LinkedHashSet()) { i -> (a.opt(i) as? String)?.let(::whole) } }
        }
        return v?.let { clean(name, it) }
    }

    /**
     * Settings that name playlists by id ("pl:12", "sh:3"): a restored playlist has a new id, and the
     * old one may be another playlist's here. Null: leave the setting alone.
     */
    fun relinked(name: String, v: Any, ids: Map<String, String>?): Any? {
        fun one(k: String): String? = if (k.startsWith("pl:") || k.startsWith("sh:")) ids?.get(k) else k
        return when (name) {
            "pinned_playlists", "auto_download_lists" -> if (ids == null) null else (v as Set<*>).mapNotNullTo(LinkedHashSet()) { one(it as String) }
            "pinned_order" -> if (ids == null) null else (v as String).split('\n').mapNotNull(::one).joinToString("\n")
            "art_seeds" -> if (ids == null) null else (v as String).split('\n').mapNotNull { l -> one(l.substringBefore('='))?.let { it + "=" + l.substringAfter('=', "0") } }.joinToString("\n")
            else -> v
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun put(p: MutablePreferences, name: String, v: Any) = when (v) {
        is Boolean -> p[booleanPreferencesKey(name)] = v
        is Int -> p[intPreferencesKey(name)] = v
        is Long -> p[longPreferencesKey(name)] = v
        is String -> p[stringPreferencesKey(name)] = v
        else -> p[stringSetPreferencesKey(name)] = v as Set<String>
    }

    /** [s] without half characters (an emoji cut in two): the settings file can't hold them, and saving would fail. */
    fun whole(s: String): String {
        if (s.none { it.isSurrogate() }) return s
        val b = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) { b.append(c).append(s[i + 1]); i += 2; continue }
            if (!c.isSurrogate()) b.append(c)
            i++
        }
        return b.toString()
    }
}
