package app.playa.discover

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.playa.data.LocalLibrary
import app.playa.data.Settings
import app.playa.tagger.MusicBrainz
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.time.LocalDate

/**
 * "New from your artists": once a day, asks MusicBrainz which artists in the library (every
 * artist of a file, and of the streams saved in playlists) put out an album, EP or single in the
 * last four weeks (Settings narrows what's shown to 1–4 weeks). Many artists go in one question,
 * so a library of a hundred artists costs about five requests. Releases you already have are left out.
 */
class Releases(
    private val ctx: Context, private val scope: CoroutineScope, private val mb: MusicBrainz,
    private val artists: Artists, private val library: LocalLibrary, private val settings: Settings,
) {
    private val file = File(ctx.filesDir, "releases.json")
    private val _list = MutableStateFlow(load())
    /** Everything found in the last four weeks, newest first. */
    val list: StateFlow<List<Release>> = _list
    val checking = MutableStateFlow(false)
    private var job: Job? = null

    /** Looks again once a day for as long as Playa runs (a player can run for days without a new scan). */
    fun daily() = scope.launch {
        // Not before the library is read: a half-read library would leave artists out for a day.
        library.library.first { it.loaded && it.scanning == null && !it.noFolders }
        while (true) { check(force = false); kotlinx.coroutines.delay(3600_000L) }
    }

    /** The releases inside the window chosen in Settings. */
    fun recent(weeks: Int = settings.releaseWeeks.value): List<Release> {
        val from = LocalDate.now().minusWeeks(weeks.toLong()).toString()
        return _list.value.filter { it.date >= from }
    }

    fun unseen(weeks: Int = settings.releaseWeeks.value): Int {
        val seen = settings.releaseSeen.value.split(',').toSet()
        return recent(weeks).count { it.id !in seen }
    }

    fun markSeen() = settings.setReleaseSeen(_list.value.joinToString(",") { it.id })

    fun check(force: Boolean) {
        if (settings.offlineOnly.value || job?.isActive == true) return
        val last = runCatching { JSONObject(file.readText()).optLong("checked") }.getOrDefault(0L)
        if (!force && System.currentTimeMillis() - last < 20L * 3600_000) return
        job = scope.launch(Dispatchers.IO) {
            checking.value = true
            try { if (force) run() else kotlinx.coroutines.withContext(MusicBrainz.Background) { run() } } catch (e: Exception) { android.util.Log.w("Playa", "release check failed", e) }
            checking.value = false
        }
    }

    private suspend fun run() {
        val lib = library.library.value
        val streams = runCatching { app.playa.PlayaApp.get(ctx).db.dao().playlistStreams().first() }.getOrDefault(emptyList())
        val topic = Regex("(?i)\\s*-\\s*topic$")
        val albumArtists = lib.albums.map { it.artist }.toSet()
        // Every artist with a file on the phone or a stream in a playlist, album artists first.
        val names = (albumArtists + lib.songs.map { it.artist } + streams.map { it.artist.replace(topic, "").trim() })
            .map { it.trim() }
            .filterNot { it.length < 2 || it.equals("Unknown artist", true) || it.equals("Various Artists", true) }
            .distinctBy { it.lowercase() }
        if (names.isEmpty()) return
        // Ids come from the files' own tags (album artists: reading tags costs time); the rest are asked about by name.
        val ids = names.associateWith { if (it in albumArtists) artists.mbidFor(it, search = false) else null }
        val from = LocalDate.now().minusWeeks(4).toString()
        val found = mutableListOf<Release>()
        val missed = mutableSetOf<String>()
        val q = { s: String -> "\"" + s.replace("\\", "").replace("\"", "") + "\"" }

        /** Release groups for [batch] in the window; null if MusicBrainz couldn't be asked. */
        suspend fun ask(batch: List<String>, offset: Int = 0): JSONObject? {
            val terms = batch.joinToString(" OR ") { n -> ids[n]?.let { "arid:$it" } ?: "artist:${q(n)}" }
            val query = "($terms) AND firstreleasedate:[$from TO *]"
            val path = "release-group?query=${URLEncoder.encode(query, "UTF-8")}&limit=100&offset=$offset&fmt=json"
            return runCatching { mb.json(path, keep = false) }.recoverCatching { kotlinx.coroutines.delay(3000); mb.json(path, keep = false) }.getOrNull()
        }

        fun take(batch: List<String>, json: JSONObject) {
            val rgs = json.optJSONArray("release-groups") ?: return
            for (i in 0 until rgs.length()) {
                val rg = rgs.getJSONObject(i)
                if (rg.optString("primary-type") !in Artists.KEPT || (rg.optJSONArray("secondary-types")?.length() ?: 0) > 0) continue
                val date = rg.optString("first-release-date"); if (date.length < 7 || date < from) continue
                val credits = rg.optJSONArray("artist-credit") ?: JSONArray()
                val creditIds = (0 until credits.length()).mapNotNull { credits.optJSONObject(it)?.optJSONObject("artist")?.optString("id") }
                val creditNames = (0 until credits.length()).mapNotNull { credits.optJSONObject(it)?.let { c -> c.optJSONObject("artist")?.optString("name") ?: c.optString("name") } }
                val creditName = (0 until credits.length()).joinToString("") { credits.optJSONObject(it)?.let { c -> c.optString("name") + c.optString("joinphrase") } ?: "" }
                // Searching by name also finds other artists with similar names: keep exact ones only
                // (the whole credit, or one of the artists in it: "Burial & Four Tet" is Burial's too).
                val who = batch.firstOrNull { n -> ids[n]?.let { it in creditIds }
                    ?: (MusicBrainz.similarity(creditName, n) >= 0.95 || creditNames.any { MusicBrainz.similarity(it, n) >= 0.95 }) } ?: continue
                val title = rg.optString("title")
                if (lib.albums.any { it.artist.equals(who, true) && MusicBrainz.similarity(it.name, title) >= 0.85 }) continue
                found += Release(rg.getString("id"), title, who, rg.optString("primary-type"), date,
                    art = "https://coverartarchive.org/release-group/${rg.getString("id")}/front-250")
            }
        }

        /** Asks about [batch]; if the answer is cut off (a common name brings in many others), asks about each half. */
        suspend fun look(batch: List<String>) {
            val json = ask(batch) ?: return run { missed += batch }
            val count = json.optInt("count")
            if (count > 100 && batch.size > 1) { batch.chunked((batch.size + 1) / 2).forEach { look(it) }; return }
            take(batch, json)
            var offset = 100
            while (count > offset && offset < 400) { ask(batch, offset)?.let { take(batch, it) } ?: break; offset += 100 }
        }
        for (batch in names.chunked(20)) look(batch)

        val before = _list.value.map { it.id }.toSet()
        // Artists MusicBrainz didn't answer for this time keep what was found for them last time.
        val kept = _list.value.filter { r -> missed.any { it.equals(r.artist, true) } && r.date >= from }
        if (missed.isNotEmpty()) android.util.Log.w("Playa", "release check: no answer for ${missed.size} of ${names.size} artists")
        val list = (found + kept).distinctBy { it.id }.sortedByDescending { it.date }
        _list.value = list
        save(list)
        val fresh = list.filter { it.id !in before && it.date >= LocalDate.now().minusWeeks(settings.releaseWeeks.value.toLong()).toString() }
        if (fresh.isNotEmpty() && before.isNotEmpty() && settings.releaseNotify.value) notify(fresh)
    }

    private fun notify(fresh: List<Release>) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "New releases", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx, 7, Intent(ctx, app.playa.MainActivity::class.java).putExtra(EXTRA_RELEASES, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        val title = if (fresh.size == 1) "New from ${fresh[0].artist}" else "${fresh.size} new releases from your artists"
        val text = fresh.take(4).joinToString(" · ") { "${it.artist} – ${it.title}" }
        NotificationManagerCompat.from(ctx).notify(4242, NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(app.playa.R.drawable.ic_clef)
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).build())
    }

    private fun load(): List<Release> = runCatching {
        val a = JSONObject(file.readText()).getJSONArray("list")
        (0 until a.length()).map { a.getJSONObject(it).let { r -> Release(r.getString("id"), r.getString("t"), r.getString("a"), r.getString("ty"), r.getString("d"),
            art = "https://coverartarchive.org/release-group/${r.getString("id")}/front-250") } }
    }.getOrElse { emptyList() }

    private fun save(l: List<Release>) = runCatching {
        file.writeText(JSONObject().put("checked", System.currentTimeMillis())
            .put("list", JSONArray(l.map { JSONObject().put("id", it.id).put("t", it.title).put("a", it.artist).put("ty", it.type).put("d", it.date) })).toString())
    }

    companion object {
        const val CHANNEL = "releases"
        const val EXTRA_RELEASES = "open_releases"
    }
}
