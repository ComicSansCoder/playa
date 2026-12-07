package app.playa.ui

import android.Manifest
import android.content.pm.PackageManager
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import app.playa.data.Settings
import app.playa.tagger.TagSet
import app.playa.tagger.TagWriter
import kotlinx.coroutines.launch


/** Which Settings headings are open, kept while the app runs. */
private object SettingsOpen { val open = mutableStateListOf<String>() }

/** A heading that folds its settings away (tap to open or close), like Snoopy's. */
@Composable
private fun Section(title: String, summary: String, content: @Composable ColumnScope.() -> Unit) {
    val open = title in SettingsOpen.open
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().tap { if (open) SettingsOpen.open.remove(title) else SettingsOpen.open.add(title) }.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
                if (!open) Text(summary, style = Type.meta, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            Text(if (open) "▾" else "▸", style = Type.body.copy(color = if (open) P.accent else P.graphite))
        }
        if (open) Column(Modifier.padding(start = 6.dp, bottom = 12.dp), content = content)
        Rule()
    }
}

@UnstableApi
@Composable
fun SettingsScreen() {
    val a = LocalActions.current
    val s = a.app.settings
    val offline by s.offlineOnly.collectAsState()
    val accent by s.accent.collectAsState()
    val script by s.namingScript.collectAsState()
    val folder by s.libraryFolder.collectAsState()
    val contact by s.mbContact.collectAsState()
    val streamWaves by s.streamWaveforms.collectAsState()
    var scriptEdit by remember(script) { mutableStateOf(script) }
    var contactEdit by remember(contact) { mutableStateOf(contact) }
    val folders by s.musicFolders.collectAsState()
    val addFolder = rememberAddFolder()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
        Toggle("Offline only", offline, "Blocks every network request: search, streaming, artwork, waveforms, MusicBrainz and release checks.") { s.setOffline(it) }
        Rule()

        Section("Look", "Accent, playlist art, holographic sheen") {
            Text("Accent", style = Type.meta)
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ACCENTS.forEach { (k, c) ->
                    Box(Modifier.size(38.dp).border(2.dp, if (k == accent) P.ink else androidx.compose.ui.graphics.Color.Transparent).padding(4.dp)
                        .background(c).tap { s.setAccent(k) })
                }
            }
            Text("Playlist art", style = Type.meta, modifier = Modifier.padding(top = 6.dp))
            listOf("library" to "Library", "online" to "Online", "auto" to "Automatic").forEach { (k, label) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = Type.body, modifier = Modifier.weight(1f))
                    ChoiceButton(s.artStyle(k), listOf("Dithered", "Gradient"), 118.dp) { s.setArtStyle(k, it) }
                    ChoiceButton(s.artEffect(k), listOf("None", "Holographic"), 86.dp, shortLabel = { if (it == "Holographic") "Holo" else it }) { s.setArtEffect(k, it) }
                }
            }
            Choice("Sheen colours", s.holoColours, listOf("Random", "Cover"), "Random makes up colours for each playlist. Cover takes them from its picture: silver for dithered, the gradient's own colours for gradients.") { s.setHoloColours(it) }
            Choice("Sheen moves", s.holoMotion, listOf("Tilt", "Static", "Shimmer"), "Offline, online playlists lose the sheen. New art (hold a playlist) redraws picture and sheen.") { s.setHoloMotion(it) }
            Toggle("Waveforms for streams", streamWaves, "Costs about one extra download per YouTube or Bandcamp track.") { s.setStreamWaveforms(it) }
        }

        Section("Home", "Order, playlists row") {
            Choice("Order", s.homeSort, listOf("A–Z", "Released"), "The edge scroll follows the order.") { s.setHomeSort(it) }
            Toggle("Show the playlists row", s.playlistsOpen.collectAsState().value, "You can also tap PLAYLISTS on the home page.") { s.setPlaylistsOpen(it) }
        }

        Section("Selecting", "Buttons shown when something is selected") {
            val quick by s.quickActions.collectAsState()
            Text("Up to three actions as buttons beside ⋮ (the rest stay under ⋮). Tap to add or remove.", style = Type.meta)
            androidx.compose.foundation.layout.FlowRow {
                QUICK_CHOICES.forEach { c ->
                    val on = c in quick
                    Text((if (on) "✓ " else "") + c, style = Type.action.copy(color = if (on) androidx.compose.ui.graphics.Color.Black else if (quick.size >= 3) P.hairline else P.graphite),
                        modifier = Modifier.padding(3.dp).border(1.dp, if (on) P.accent else P.hairline).background(if (on) P.accent else androidx.compose.ui.graphics.Color.Transparent)
                            .tap { if (on) s.setQuickActions(quick - c) else if (quick.size < 3) s.setQuickActions(quick + c) else a.snack("Three at most: remove one first") }
                            .padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
        }

        Section("Playlists", "Name prefix, back up and restore") {
            val prefix by s.playlistPrefix.collectAsState()
            var prefixEdit by remember(prefix) { mutableStateOf(prefix) }
            Text("Name prefix, put in front of every playlist you make or import", style = Type.meta)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(prefixEdit, { prefixEdit = it }, "None (for example \"NIK-LIST \")", Modifier.weight(1f), onSubmit = { s.setPlaylistPrefix(prefixEdit) })
                LinkText("Save", enabled = prefixEdit != prefix) { s.setPlaylistPrefix(prefixEdit) }
            }
            Text("Every playlist and star, to a file or back from one.", style = Type.meta, modifier = Modifier.padding(top = 8.dp))
            BackupLinks()
        }

        Section("Search and downloads", "Search results, Playa or Seeker, format") {
            Toggle("Play only the tapped search result", s.searchPlaysSingle.collectAsState().value, "Off: tapping a result also queues the results after it.") { s.setSearchPlaysSingle(it) }
            Choice("Add to library", s.addVia, listOf("Ask", "Playa", "Seeker"), "Playa saves the stream (live sets, mixes). Seeker searches Soulseek, usually for better quality.") { s.setAddVia(it) }
            Choice("Playa download format", s.downloadFormat, listOf("M4A", "Best"), "M4A holds tags and a cover. Best is the highest bitrate, often Opus, which can't be tagged.") { s.setDownloadFormat(it) }
        }

        Section("New releases and discovery", "From the artists in your library") {
            val weeks by s.releaseWeeks.collectAsState()
            Choice("Show releases from the last", s.releaseWeeks.asLabel(), listOf("1 week", "2 weeks", "3 weeks", "4 weeks")) { s.setReleaseWeeks(it.take(1).toInt()) }
            val notify by s.releaseNotify.collectAsState()
            var asking by remember { mutableStateOf(false) }
            Toggle("Notify me about new releases", notify, "A phone notification when Playa's daily check finds something new from an artist you have.") { on -> if (on) asking = true else s.setReleaseNotify(false) }
            if (asking) Popup({ asking = false }) {
                Text("TURN ON RELEASE NOTIFICATIONS?", style = Type.kicker)
                Text("Once a day, when Playa opens, it asks MusicBrainz and YouTube Music about the artists in your library (their names only) and notifies you of releases from the last $weeks week${if (weeks == 1) "" else "s"}.", style = Type.body)
                Row(Modifier.padding(top = 6.dp)) {
                    LinkText("Turn on", Modifier.weight(1f)) { asking = false; s.setReleaseNotify(true) }
                    LinkText("Cancel", Modifier.weight(1f), color = P.graphite) { asking = false }
                }
            }
            LinkText("Check for new releases now", color = P.graphite) { a.app.releases.check(force = true); a.snack("Checking your artists for new releases…") }
        }

        Section("Library folders", folders.joinToString { a.app.tagWriter.rootName(it) }.ifBlank { "None chosen" }) {
            Text("Playa reads only these folders. Add Seeker's download folder so its files show up.", style = Type.meta)
            folders.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(a.app.tagWriter.rootName(f), style = Type.name)
                        if (f == folder) Text("tagged files go here", style = Type.meta)
                    }
                    MoreButton(listOfNotNull(
                        if (f != folder) "Use for tagged files" to { s.setLibraryFolder(f) } else null,
                        "Remove" to {
                            s.setMusicFolders(folders - f); a.app.library.release(android.net.Uri.parse(f))
                            if (f == folder) s.setLibraryFolder((folders - f).firstOrNull() ?: "")
                            a.app.library.refresh()
                        },
                    ), tint = P.graphite)
                }
            }
            Row {
                LinkText("Add folder") { addFolder() }
                RescanLink()
            }
        }

        Section("Tagging", "MusicBrainz, naming script, new files") {
            val autoTag by s.autoTag.collectAsState()
            val log by s.autoTagLog.collectAsState()
            LinkText("Tag untagged files…") { a.nav.push(Route.BulkTag) }
            Toggle("Tag new files when Playa starts", autoTag, "Only near-certain MusicBrainz matches are written, renamed and moved; others are listed below.") { s.setAutoTag(it) }
            if (log.isNotBlank()) {
                var all by remember { mutableStateOf(false) }
                val lines = log.lines()
                Text((if (all) lines else lines.take(8)).joinToString("\n"), style = Type.nameSmall, modifier = Modifier.padding(vertical = 6.dp))
                Row {
                    if (lines.size > 8) LinkText(if (all) "Show fewer" else "Show all ${lines.size}", color = P.graphite) { all = !all }
                    LinkText("Clear log", color = P.graphite) { s.logAutoTagClear() }
                }
            }
            Text("File naming script (Picard)", style = Type.meta, modifier = Modifier.padding(top = 10.dp))
            Field(scriptEdit, { scriptEdit = it }, "Script", multiline = true, plain = true)
            val ex = remember(scriptEdit, folder) {
                runCatching { TagWriter.plan(scriptEdit, TagSet(title = "So What", artist = "Miles Davis", albumArtist = "Miles Davis", album = "Kind of Blue",
                    date = "1959-08-17", track = 1, trackTotal = 5, disc = 1, discTotal = 1), a.app.tagWriter.rootName(folder), "flac") }.getOrNull()
            }
            Text("Example: ${ex?.let { it.first + it.second } ?: "the script has an error"}", style = Type.nameSmall)
            Row {
                if (scriptEdit != script) LinkText("Save script") { s.setScript(scriptEdit) }
                if (scriptEdit != Settings.DEFAULT_SCRIPT) LinkText("Reset", color = P.graphite) { scriptEdit = Settings.DEFAULT_SCRIPT; s.setScript(Settings.DEFAULT_SCRIPT) }
            }
            Text("MusicBrainz contact (optional, sent with each request)", style = Type.meta, modifier = Modifier.padding(top = 10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(contactEdit, { contactEdit = it }, "A web page or address", Modifier.weight(1f), plain = true)
                LinkText("Save", enabled = contactEdit != contact) { s.setMbContact(contactEdit) }
            }
        }

        Section("History", "Search and listening history") { HistoryLinks() }

        Section("About", "Playa 0.8") {
            Text("Playa 0.8. A personal, non-commercial build. Playback by libVLC (LGPL 2.1+); online sources through NewPipeExtractor (GPL 3.0); " +
                "tags by jaudiotagger (LGPL); metadata from MusicBrainz, ListenBrainz and the Cover Art Archive; downloads through Seeker (Soulseek). " +
                "Source Serif 4, Courier Prime and Noto Music (icon) under the SIL Open Font License.", style = Type.meta)
        }
        Spacer(Modifier.height(40.dp))
    }
}

/** What can go on the selection bar as buttons. */
val QUICK_CHOICES = listOf("Play", "Shuffle", "Play next", "Add to queue", "Add to playlist", "Star", "Add to library", "Start mix", "Tag with MusicBrainz", "Remove from playlist", "Delete files")

/** An Int setting shown as "2 weeks". */
@Composable
private fun kotlinx.coroutines.flow.StateFlow<Int>.asLabel(): kotlinx.coroutines.flow.StateFlow<String> {
    val v by collectAsState()
    return remember(v) { kotlinx.coroutines.flow.MutableStateFlow(if (v == 1) "1 week" else "$v weeks") }
}

/** Asks Android to look again for music files, then reloads the library. */
@UnstableApi
@Composable
fun RescanLink(modifier: Modifier = Modifier) {
    val a = LocalActions.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    LinkText(if (busy) "Rescanning…" else "Rescan library", modifier, enabled = !busy) {
        busy = true
        scope.launch { val n = a.app.library.rescan(); busy = false
            a.snack(if (n == 0) "Library is up to date" else "Read $n new or changed ${if (n == 1) "file" else "files"}") }
    }
}

/** A setting on one line: its name, and a button with the current choice that opens the others (tap, or hold and slide). */
@Composable
private fun Choice(label: String, flow: kotlinx.coroutines.flow.StateFlow<String>, options: List<String>, note: String? = null, onSelect: (String) -> Unit) {
    Column(Modifier.padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = Type.body, modifier = Modifier.weight(1f))
            ChoiceButton(flow, options, onSelect = onSelect)
        }
        note?.let { Text(it, style = Type.meta) }
    }
}

@Composable
private fun ChoiceButton(flow: kotlinx.coroutines.flow.StateFlow<String>, options: List<String>, width: androidx.compose.ui.unit.Dp? = null, shortLabel: (String) -> String = { it }, onSelect: (String) -> Unit) {
    val v by flow.collectAsState()
    MenuButton(shortLabel(v) + " ▾", options.map { o -> o to { onSelect(o) } }, color = P.ink, active = v, width = width)
}

@UnstableApi
@Composable
private fun BackupLinks() {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val json = app.playa.data.Backup.export(a.dao)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(json.toByteArray()) } }
            }.onSuccess { a.snack("Playlists backed up") }.onFailure { a.snack("Couldn't save: ${it.message}") }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val json = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() } }
                val songs = a.app.library.library.value.songs
                app.playa.data.Backup.import(a.dao, json) { t ->
                    // A file that moved since the backup is found again by title, artist and length.
                    if (t.isOnline || songs.any { it.key == t.key }) t
                    else songs.firstOrNull { it.title.equals(t.title, true) && it.artist.equals(t.artist, true) && (t.durationMs == 0L || kotlin.math.abs(it.durationMs - t.durationMs) < 2500) } ?: t
                }
            }.onSuccess { (n, skip) -> a.snack("Added $n ${if (n == 1) "playlist" else "playlists"}" + if (skip > 0) ", $skip already here" else "") }
                .onFailure { a.snack("Couldn't restore: ${it.message}") }
        }
    }
    Row {
        LinkText("Back up") { save.launch("playa-playlists-${java.time.LocalDate.now()}.json") }
        LinkText("Restore") { open.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
    }
}

/** Clearing search and listening history, each after a confirmation. */
@UnstableApi
@Composable
private fun HistoryLinks() {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf<String?>(null) }
    val searches by a.app.settings.searchHistory.collectAsState()
    Text(if (searches.size == 1) "1 recent search is kept." else "${searches.size} recent searches are kept.", style = Type.meta)
    Row {
        LinkText("Clear search history", enabled = searches.isNotEmpty()) { ask = "search" }
        LinkText("Clear listening history") { ask = "plays" }
    }
    ask?.let { what ->
        Popup({ ask = null }) {
            Text(if (what == "search") "CLEAR SEARCH HISTORY?" else "CLEAR LISTENING HISTORY?", style = Type.kicker)
            Text(if (what == "search") "Your recent searches will be forgotten." else "Every recorded listen goes, and with it History & Stats (top tracks, albums, artists, streaks). This can't be undone.", style = Type.body)
            Row {
                LinkText("Clear") {
                    ask = null
                    if (what == "search") { a.app.settings.clearSearchHistory(); a.snack("Search history cleared") }
                    else scope.launch { a.dao.clearPlays(); a.snack("Listening history cleared") }
                }
                LinkText("Cancel", color = P.graphite) { ask = null }
            }
        }
    }
}
