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
        Toggle("Offline only", offline) { s.setOffline(it) }
        Rule()

        Section("Look", "Accent, art, sheen, edge scroll") {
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
            Choice("Sheen colours", s.holoColours, listOf("Random", "Cover")) { s.setHoloColours(it) }
            Choice("Sheen moves", s.holoMotion, listOf("Tilt", "Static", "Shimmer")) { s.setHoloMotion(it) }
            Choice("Edge scroll", s.railSide, listOf("Right", "Left")) { s.setRailSide(it) }
            Toggle("Waveforms for streams", streamWaves) { s.setStreamWaveforms(it) }
        }

        Section("Home", "Order, playlists row, streams") {
            Choice("Order", s.homeSort, listOf("A–Z", "Released")) { s.setHomeSort(it) }
            Toggle("Playlists row", s.playlistsOpen.collectAsState().value) { s.setPlaylistsOpen(it) }
            Toggle("Saved streams in the library", s.libraryStreams.collectAsState().value,
                "Streams saved in playlists show with your files, in search too, and can be starred and renamed. Not while offline only.") { s.setLibraryStreams(it) }
        }

        Section("Selecting", "Up to three buttons") {
            val quick by s.quickActions.collectAsState()
            androidx.compose.foundation.layout.FlowRow {
                QUICK_CHOICES.forEach { c ->
                    val on = c in quick
                    Text((if (on) "✓ " else "") + c, style = Type.action.copy(color = if (on) androidx.compose.ui.graphics.Color.Black else if (quick.size >= 3) P.hairline else P.graphite),
                        modifier = Modifier.padding(3.dp).border(1.dp, if (on) P.accent else P.hairline).background(if (on) P.accent else androidx.compose.ui.graphics.Color.Transparent)
                            .tap { if (on) s.setQuickActions(quick - c) else if (quick.size < 3) s.setQuickActions(quick + c) else a.snack("Three at most") }
                            .padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
        }

        Section("Playlists", "Prefix, back up, restore, import") {
            val prefix by s.playlistPrefix.collectAsState()
            var prefixEdit by remember(prefix) { mutableStateOf(prefix) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(prefixEdit, { prefixEdit = it }, "Name prefix", Modifier.weight(1f), onSubmit = { s.setPlaylistPrefix(prefixEdit) })
                LinkText("Save", enabled = prefixEdit != prefix) { s.setPlaylistPrefix(prefixEdit) }
            }
            // Backup and Import side by side; an import in progress shows on its own line below.
            ImportLinks { BackupLinks() }
        }

        Section("Shared playlists", "Spotify and Apple Music keys") {
            SharedKeys()
        }

        Section("Search and downloads", "Results, download, Wi-Fi") {
            Toggle("Play only the tapped result", s.searchPlaysSingle.collectAsState().value) { s.setSearchPlaysSingle(it) }
            Choice("Download with", s.addVia, listOf("Ask", "Playa", "Seeker")) { s.setAddVia(it) }
            Choice("Format", s.downloadFormat, listOf("M4A", "Best"), "Best is often Opus, which can't be tagged.") { s.setDownloadFormat(it) }
            Toggle("Wi-Fi only", s.wifiOnly.collectAsState().value, "Downloads and stream waveforms") { s.setWifiOnly(it) }
        }

        Section("Playback", "ReplayGain, equaliser, sleep timer") {
            Choice("ReplayGain", s.replayGain, listOf("Off", "Track", "Album")) { s.setReplayGain(it) }
            Choice("Equaliser", s.equalizer, listOf("Off") + a.app.player.equalizerPresets) { s.setEqualizer(it) }
            Toggle("Sleep timer", s.sleepTimer.collectAsState().value, "In Now Playing's + menu") { on -> s.setSleepTimer(on); if (!on) a.app.sleep.set(null) }
        }

        Section("Mixes", "Sorting, wild cards") {
            Toggle("Sort by sound and lyrics", s.smartMix.collectAsState().value,
                "Closest first, sorted while the mix plays. Listens to 30 s of each stream; with Wi-Fi only, lyrics alone without Wi-Fi") { s.setSmartMix(it) }
            Choice("Discovery mix wild cards", s.wildCards, listOf("Fewer", "Some", "More"), "Tracks from loosely related artists and from genres you don't play") { s.setWildCards(it) }
        }

        Section("New releases", "From your artists") {
            Choice("Show releases from the last", s.releaseWeeks.asLabel(), listOf("1 week", "2 weeks", "3 weeks", "4 weeks")) { s.setReleaseWeeks(it.take(1).toInt()) }
            val notify by s.releaseNotify.collectAsState()
            Toggle("Notifications", notify) { on -> s.setReleaseNotify(on) }
            LinkText("Check now", color = P.graphite) { a.app.releases.check(force = true); a.snack("Checking…") }
        }

        Section("Library folders", folders.joinToString { a.app.tagWriter.rootName(it) }.ifBlank { "None chosen" }) {
            folders.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(a.app.tagWriter.rootName(f), style = Type.name)
                        if (f == folder) Text("tagged files", style = Type.meta)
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

        Section("Tagging", "MusicBrainz, naming") {
            val autoTag by s.autoTag.collectAsState()
            val log by s.autoTagLog.collectAsState()
            LinkText("Tag untagged files") { a.nav.push(Route.BulkTag) }
            Toggle("Tag new files on start", autoTag, "Near-certain matches only") { s.setAutoTag(it) }
            if (log.isNotBlank()) {
                var all by remember { mutableStateOf(false) }
                val lines = log.lines()
                Text((if (all) lines else lines.take(8)).joinToString("\n"), style = Type.nameSmall, modifier = Modifier.padding(vertical = 6.dp))
                Row {
                    if (lines.size > 8) LinkText(if (all) "Show fewer" else "Show all ${lines.size}", color = P.graphite) { all = !all }
                    LinkText("Clear log", color = P.graphite) { s.logAutoTagClear() }
                }
            }
            Text("Naming script (Picard)", style = Type.meta, modifier = Modifier.padding(top = 10.dp))
            Field(scriptEdit, { scriptEdit = it }, "Script", multiline = true, plain = true)
            val ex = remember(scriptEdit, folder) {
                runCatching { TagWriter.plan(scriptEdit, TagSet(title = "So What", artist = "Miles Davis", albumArtist = "Miles Davis", album = "Kind of Blue",
                    date = "1959-08-17", track = 1, trackTotal = 5, disc = 1, discTotal = 1), a.app.tagWriter.rootName(folder), "flac") }.getOrNull()
            }
            Text(ex?.let { it.first + it.second } ?: "Script error", style = Type.nameSmall)
            Row {
                if (scriptEdit != script) LinkText("Save script") { s.setScript(scriptEdit) }
                if (scriptEdit != Settings.DEFAULT_SCRIPT) LinkText("Reset", color = P.graphite) { scriptEdit = Settings.DEFAULT_SCRIPT; s.setScript(Settings.DEFAULT_SCRIPT) }
            }
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Field(contactEdit, { contactEdit = it }, "MusicBrainz contact (optional)", Modifier.weight(1f), plain = true)
                LinkText("Save", enabled = contactEdit != contact) { s.setMbContact(contactEdit) }
            }
        }

        Section("History", "Search, listening") { HistoryLinks() }

        val newer by a.app.extractor.newer.collectAsState()
        Section("About", if (newer != null) "Extractor $newer is out" else "Playa 0.8") {
            Text("Extractor ${app.playa.online.Online.EXTRACTOR}" + (newer?.let { " · $it is out: rebuild Playa" } ?: ""),
                style = Type.meta.copy(color = if (newer != null) P.accent else P.graphite))
            Text("libVLC (LGPL 2.1+) · NewPipeExtractor (GPL 3.0) · jaudiotagger (LGPL) · MusicBrainz, ListenBrainz, Cover Art Archive · " +
                "Source Serif 4, Courier Prime, Noto Music (OFL)", style = Type.meta)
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
                val json = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { app.playa.data.Limits.text(it, app.playa.data.Limits.TEXT_FILE, "That file") } }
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
    Row {
        LinkText("Clear search history", enabled = searches.isNotEmpty()) { ask = "search" }
        LinkText("Clear listening history") { ask = "plays" }
    }
    ask?.let { what ->
        Popup({ ask = null }) {
            Text(if (what == "search") "CLEAR SEARCH HISTORY?" else "CLEAR LISTENING HISTORY?", style = Type.kicker)
            if (what != "search") Text("Stats go too. Can't be undone.", style = Type.body)
            LinkText("Clear") {
                ask = null
                if (what == "search") { a.app.settings.clearSearchHistory(); a.snack("Cleared") }
                else scope.launch { a.dao.clearPlays(); a.snack("Cleared") }
            }
        }
    }
}
