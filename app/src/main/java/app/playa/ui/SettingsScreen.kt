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
import androidx.compose.material3.Text
import androidx.compose.material.icons.sharp.Settings
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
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
    val accent by s.accent.collectAsStateWithLifecycle()
    val script by s.namingScript.collectAsStateWithLifecycle()
    val folder by s.libraryFolder.collectAsStateWithLifecycle()
    val contact by s.mbContact.collectAsStateWithLifecycle()
    var scriptEdit by remember(script) { mutableStateOf(script) }
    var contactEdit by remember(contact) { mutableStateOf(contact) }
    val folders by s.musicFolders.collectAsStateWithLifecycle()
    val addFolder = rememberAddFolder()
    var resetting by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
        QuickRow()
        Rule()

        Section("Playback", "Autoplay, ReplayGain, equaliser, sleep timer, long tracks, swipes") {
            Toggle("Autoplay", s.autoplay.collectAsStateWithLifecycle().value) { s.setAutoplay(it) }
            Choice("Autoplay leans", s.autoplayLean, listOf("Familiar", "Balanced", "Discover")) { s.setAutoplayLean(it) }
            Choice("Autoplay order", s.autoplayOrder, listOf("Playa", "YouTube Music")) { s.setAutoplayOrder(it) }
            Choice("ReplayGain", s.replayGain, listOf("Off", "Track", "Album")) { s.setReplayGain(it) }
            var eqOpen by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Equaliser", style = Type.body, modifier = Modifier.weight(1f))
                MenuLikeButton(eqState()) { eqOpen = true }
            }
            if (eqOpen) EqualizerPopup { eqOpen = false }
            Toggle("Pause when other apps play", s.pauseForOthers.collectAsStateWithLifecycle().value) { s.setPauseForOthers(it) }
            Toggle("Sleep timer in Now Playing", s.sleepTimer.collectAsStateWithLifecycle().value) { on -> s.setSleepTimer(on); if (!on) a.app.sleep.set(null) }
            Toggle("Resume long tracks", s.resumeLong.collectAsStateWithLifecycle().value) { s.setResumeLong(it) }
            if (s.resumeLong.collectAsStateWithLifecycle().value)
                WheelSetting("Long means at least", s.resumeMinutes.collectAsStateWithLifecycle().value, (5..120 step 5).toList(), { "$it min" }) { s.setResumeMinutes(it) }
            Choice("Short swipe right", s.swipeShort, listOf("Play next", "Add to queue")) { s.setSwipeShort(it) }
            Choice("Long swipe right", s.swipeLong, listOf("Add to queue", "Play next", "None")) { s.setSwipeLong(it) }
            Toggle("Search plays only the tapped result", s.searchPlaysSingle.collectAsStateWithLifecycle().value) { s.setSearchPlaysSingle(it) }
        }

        Section("Library & Home", "Folders, streams, order, tabs, selecting, new releases") {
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
            Toggle("Streams in library", s.libraryStreams.collectAsStateWithLifecycle().value) { s.setLibraryStreams(it) }
            Choice("Order", s.homeSort, HOME_SORTS) { s.setHomeSort(it) }
            Choice("Tabs", s.homeTabsAt, listOf("Top", "Bottom")) { s.setHomeTabsAt(it) }
            Toggle("Playlists row open", s.playlistsOpen.collectAsStateWithLifecycle().value) { s.setPlaylistsOpen(it) }
            Choice("Edge scroll", s.railSide, listOf("Right", "Left")) { s.setRailSide(it) }
            Choice("Hold-and-drag scrolling", s.edgeSpeed, listOf("Slow", "Normal", "Fast")) { s.setEdgeSpeed(it) }
            val prefix by s.playlistPrefix.collectAsStateWithLifecycle()
            var prefixEdit by remember(prefix) { mutableStateOf(prefix) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(prefixEdit, { prefixEdit = it }, "Playlist name prefix", Modifier.weight(1f), onSubmit = { s.setPlaylistPrefix(prefixEdit) })
                LinkText("Save", enabled = prefixEdit != prefix) { s.setPlaylistPrefix(prefixEdit) }
            }
            Text("Selection buttons (up to three)", style = Type.meta, modifier = Modifier.padding(top = 8.dp))
            val quick by s.quickActions.collectAsStateWithLifecycle()
            androidx.compose.foundation.layout.FlowRow {
                QUICK_CHOICES.forEach { c ->
                    val on = c in quick
                    Text((if (on) "✓ " else "") + c, style = Type.action.copy(color = if (on) P.onAccent else if (quick.size >= 3) P.hairline else P.graphite),
                        modifier = Modifier.padding(3.dp).border(1.dp, if (on) P.accent else P.hairline).background(if (on) P.accent else androidx.compose.ui.graphics.Color.Transparent)
                            .tap { if (on) s.setQuickActions(quick - c) else if (quick.size < 3) s.setQuickActions(quick + c) else a.snack("Three at most") }
                            .padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            WheelSetting("New releases from the last", s.releaseWeeks.collectAsStateWithLifecycle().value, (1..4).toList(), { if (it == 1) "1 week" else "$it weeks" }) { s.setReleaseWeeks(it) }
            Toggle("New release notifications", s.releaseNotify.collectAsStateWithLifecycle().value) { s.setReleaseNotify(it) }
            LinkText("Check for new releases", color = P.graphite) { a.app.releases.check(force = true); a.snack("Checking…") }
        }

        Section("Look", "Theme, night light, accent, art, sheen") {
            Choice("Theme", s.theme, listOf("Dark", "Light", "System")) { s.setTheme(it) }
            Choice("Night light", s.nightLight, listOf("Off", "On", "Routine")) { s.setNightLight(it) }
            val night by s.nightLight.collectAsStateWithLifecycle()
            if (night == "Routine") {
                WheelSetting("From", s.nightFrom.collectAsStateWithLifecycle().value, (0 until 24 * 60 step 15).toList(), ::clock) { s.setNightFrom(it) }
                WheelSetting("Until", s.nightTo.collectAsStateWithLifecycle().value, (0 until 24 * 60 step 15).toList(), ::clock) { s.setNightTo(it) }
            }
            if (night != "Off") WheelSetting("Warmth", s.nightKelvin.collectAsStateWithLifecycle().value, (1000..3400 step 100).toList(), { "%,d K".format(it) }) { s.setNightKelvin(it) }
            Text("Accent", style = Type.meta, modifier = Modifier.padding(top = 6.dp))
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                (if (P.light) ACCENTS_LIGHT else ACCENTS).forEach { (k, c) ->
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
            WheelSetting("Sheen fades after", s.sheenFade.collectAsStateWithLifecycle().value, listOf(2, 3, 5, 8, 10, 15, 20, 30, 45, 60, 90, 120), { "$it s" }) { s.setSheenFade(it) }
            Toggle("Waveforms for streams", s.streamWaveforms.collectAsStateWithLifecycle().value) { s.setStreamWaveforms(it) }
        }

        Section("Online", "Offline, search, downloads, Sync keys, import") {
            Toggle("Offline only", s.offlineOnly.collectAsStateWithLifecycle().value) { s.setOffline(it) }
            OpenLinksRow()
            Choice("Search starts on", s.searchSource, app.playa.online.Source.entries.map { it.label }) { s.setSearchSource(it) }
            Choice("Download with", s.addVia, listOf("Ask", "Playa", "Seeker")) { s.setAddVia(it) }
            Choice("Format", s.downloadFormat, listOf("M4A", "Best")) { s.setDownloadFormat(it) }
            Toggle("Wi-Fi only", s.wifiOnly.collectAsStateWithLifecycle().value) { s.setWifiOnly(it) }
            CacheRow()
            Text("Sync keys", style = Type.meta, modifier = Modifier.padding(top = 8.dp))
            SharedKeys()
            Text("Autoplay keys", style = Type.meta, modifier = Modifier.padding(top = 8.dp))
            KeyField("LISTENBRAINZ", app.playa.data.Secrets.LISTENBRAINZ, "User token", app.playa.discover.Autoplay::listenBrainzTokenWorks)
            KeyField("LAST.FM", app.playa.data.Secrets.LASTFM, "API key", app.playa.discover.Autoplay::lastfmKeyWorks)
            ImportLinks()
        }

        Section("Tagging", "MusicBrainz") {
            val autoTag by s.autoTag.collectAsStateWithLifecycle()
            val log by s.autoTagLog.collectAsStateWithLifecycle()
            LinkText("Tag untagged files") { a.nav.push(Route.BulkTag) }
            Toggle("Tag new files on start", autoTag) { s.setAutoTag(it) }
            if (log.isNotBlank()) {
                var all by remember { mutableStateOf(false) }
                val lines = log.lines()
                Text((if (all) lines else lines.take(8)).joinToString("\n"), style = Type.nameSmall, modifier = Modifier.padding(vertical = 6.dp))
                Row {
                    if (lines.size > 8) LinkText(if (all) "Show fewer" else "Show all ${lines.size}", color = P.graphite) { all = !all }
                    LinkText("Clear log", color = P.graphite) { s.logAutoTagClear() }
                }
            }
        }

        Section("Backup", "Back up, restore, history") {
            BackupLinks()
            HistoryLinks()
        }

        val newer by a.app.extractor.newer.collectAsStateWithLifecycle()
        Section("Advanced", if (newer != null) "Extractor $newer is out" else "Naming script, MusicBrainz, defaults") {
            LinkText("Show the intro", color = P.graphite) { s.setIntroSeen(false) }
            Text("Naming script (Picard)", style = Type.meta)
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
                Field(contactEdit, { contactEdit = it }, "MusicBrainz contact", Modifier.weight(1f), plain = true)
                LinkText("Save", enabled = contactEdit != contact) { s.setMbContact(contactEdit) }
            }
            LinkText("Restore to defaults", color = P.graphite, modifier = Modifier.padding(top = 10.dp)) { resetting = true }
            Text("Playa ${app.playa.BuildConfig.VERSION_NAME} · extractor ${app.playa.online.Online.EXTRACTOR}" + (newer?.let { " · $it is out" } ?: ""),
                style = Type.meta.copy(color = if (newer != null) P.accent else P.graphite), modifier = Modifier.padding(top = 10.dp))
            Text("libVLC (LGPL 2.1+) · NewPipeExtractor (GPL 3.0) · jaudiotagger (LGPL) · MusicBrainz, ListenBrainz, Cover Art Archive · " +
                "Source Serif 4, Courier Prime, Noto Music (OFL)", style = Type.meta)
        }
        Spacer(Modifier.height(40.dp))
    }
    if (resetting) Popup({ resetting = false }) {
        Text("RESTORE TO DEFAULTS?", style = Type.kicker)
        Text("Every setting goes back to how Playa comes. Music folders, playlists and history stay.", style = Type.body)
        Row {
            LinkText("Restore") { resetting = false; s.resetToDefaults(); a.snack("Settings restored to defaults") }
            LinkText("Cancel", color = P.graphite) { resetting = false }
        }
    }
}

/**
 * Quick settings: toggles that change at a tap (offline, light / dark / night, streams in the
 * library) and buttons that open their own pop-up (import, equaliser, sleep timer). At the top of
 * Settings, and in the pop-up behind the title bar's settings button.
 */
@UnstableApi
@Composable
fun QuickRow() {
    val a = LocalActions.current
    val s = a.app.settings
    val offline by s.offlineOnly.collectAsStateWithLifecycle()
    val streams by s.libraryStreams.collectAsStateWithLifecycle()
    val theme by s.theme.collectAsStateWithLifecycle()
    val night by s.nightLight.collectAsStateWithLifecycle()
    val snooze by s.nightSnooze.collectAsStateWithLifecycle()
    val nightNow = Night.kelvin > 0
    var eq by remember { mutableStateOf(false) }
    var sleep by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    val mode = when { nightNow -> "Night"; P.light -> "Light"; else -> "Dark" }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuickTile("Offline", if (offline) "On" else "Off", offline, Modifier.weight(1f)) { s.setOffline(!offline) }
            QuickTile("Mode", mode, nightNow, Modifier.weight(1f)) {
                // Light → Dark → Night → Light. A routine that's on now is snoozed until it ends.
                when (mode) {
                    "Light" -> { s.setTheme("Dark"); if (night == "On") s.setNightLight("Off") }
                    // A routine that was snoozed comes back if it's its time; otherwise the light just goes on.
                    "Dark" -> { if (night == "Routine") s.setNightSnooze(0L); if (!(night == "Routine" && s.nightOn())) s.setNightLight("On") }
                    else -> { if (night == "Routine") s.setNightSnooze(s.nightEnds()) else s.setNightLight("Off"); s.setTheme("Light") }
                }
            }
            QuickTile("Streams", if (streams) "In library" else "Hidden", streams, Modifier.weight(1f)) { s.setLibraryStreams(!streams) }
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuickTile("Import", "Links, files", false, Modifier.weight(1f)) { importing = true }
            QuickTile("Equaliser", eqState(), s.eqOn.collectAsStateWithLifecycle().value, Modifier.weight(1f)) { eq = true }
            val at by a.app.sleep.at.collectAsStateWithLifecycle()
            QuickTile("Sleep", if (at != null) "On" else "Off", at != null, Modifier.weight(1f)) { sleep = true }
        }
    }
    if (eq) EqualizerPopup { eq = false }
    if (sleep) SleepPopup { sleep = false }
    if (importing) Popup({ importing = false }) {
        Text("IMPORT", style = Type.kicker)
        ImportLinks(inline = true)
        LinkText("Done", color = P.graphite) { importing = false }
    }
}

/** The equaliser in a word: Off, Flat, a preset's name, or Custom. */
@UnstableApi
@Composable
fun eqState(): String {
    val s = LocalActions.current.app.settings
    val on by s.eqOn.collectAsStateWithLifecycle(); val b by s.eqBands.collectAsStateWithLifecycle(); val pr by s.eqPresets.collectAsStateWithLifecycle()
    if (!on) return "Off"
    val n = LocalActions.current.app.player.equalizerBands.size
    val bands = Settings.EqText.bands(b, n)
    return Settings.EqText.presets(pr, n).entries.firstOrNull { e -> e.value.indices.all { kotlin.math.abs(e.value[it] - bands[it]) < 0.05f } }?.key
        ?: if (bands.all { kotlin.math.abs(it) < 0.05f }) "Flat" else "Custom"
}

/** A quick setting: its name, its state under it; filled with the accent while on. */
@Composable
private fun QuickTile(name: String, state: String, on: Boolean, modifier: Modifier, onTap: () -> Unit) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Column(modifier.border(1.dp, if (on) P.accent else P.hairline).background(if (on) P.accent else androidx.compose.ui.graphics.Color.Transparent)
        .tap { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick); onTap() }.padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(name, style = Type.action.copy(color = if (on) P.onAccent else P.ink), maxLines = 1)
        Text(state, style = Type.meta.copy(color = if (on) P.onAccent else P.graphite), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/**
 * The panel behind the title bar's sliders button: it drops down over the top of the page, which
 * stays where it is and can still be used; the button again (or ✕) folds it. The gear opens all
 * of Settings.
 */
@UnstableApi
@Composable
fun QuickPanel(modifier: Modifier = Modifier, onClose: () -> Unit) {
    val a = LocalActions.current
    Column(modifier.fillMaxWidth().background(P.paper).padding(horizontal = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("QUICK SETTINGS", style = Type.kicker, modifier = Modifier.weight(1f))
            Box(Modifier.size(44.dp).tap { onClose(); a.nav.stack.clear(); a.app.settings.setLastSection("Settings") }, contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Sharp.Settings, "All settings", tint = P.ink)
            }
            Box(Modifier.size(44.dp).tap(onClose), contentAlignment = Alignment.Center) { Text("✕", style = Type.body.copy(color = P.graphite)) }
        }
        QuickRow()
        Rule(thick = true)
    }
}

/** A key for a service: checked with it before it's kept; once saved, never shown again, only removed. */
@UnstableApi
@Composable
private fun KeyField(service: String, name: String, hint: String, works: (String) -> Boolean) {
    val a = LocalActions.current
    val names by a.app.secrets.names.collectAsStateWithLifecycle()
    var value by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    Text(service, style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = 6.dp))
    if (name in names) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Saved", style = Type.body, modifier = Modifier.weight(1f))
        LinkText("Remove", color = P.graphite) { a.app.secrets.put(name, null); a.snack("Removed") }
    } else Row(verticalAlignment = Alignment.CenterVertically) {
        Field(value, { value = it }, hint, Modifier.weight(1f), secret = true)
        LinkText(if (testing) "Checking…" else "Save", enabled = value.isNotBlank() && !testing) {
            testing = true
            val v = value.trim()
            a.app.scope.launch {
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { works(v) } }
                testing = false
                ok.onSuccess { good -> if (good) { a.app.secrets.put(name, v); value = ""; a.snack("Saved") } else a.snack("That wasn't accepted") }
                    .onFailure { a.snack(app.playa.online.Online.explain(it)) }
            }
        }
    }
}

/** What can go on the selection bar as buttons. */
val QUICK_CHOICES = listOf("Play", "Shuffle", "Play next", "Add to queue", "Add to playlist", "Star", "Tag with MusicBrainz", "Remove from playlist", "Delete files")

/** An Int setting shown as "2 weeks". */
@Composable
private fun kotlinx.coroutines.flow.StateFlow<Int>.asLabel(): kotlinx.coroutines.flow.StateFlow<String> {
    val v by collectAsStateWithLifecycle()
    return remember(v) { kotlinx.coroutines.flow.MutableStateFlow(if (v == 1) "1 week" else "$v weeks") }
}

/** Asks Android to look again for music files, then reloads the library. */
@UnstableApi
@Composable
fun RescanLink(modifier: Modifier = Modifier) {
    val a = LocalActions.current
    var busy by remember { mutableStateOf(false) }
    LinkText(if (busy) "Rescanning…" else "Rescan library", modifier, enabled = !busy) {
        busy = true
        a.app.scope.launch {
            try { val n = a.app.library.rescan(); a.snack(if (n == 0) "Library is up to date" else "Read $n new or changed ${if (n == 1) "file" else "files"}") }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { a.snack("Couldn't rescan: ${e.message ?: e.javaClass.simpleName}") }
            finally { busy = false }
        }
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
    val v by flow.collectAsStateWithLifecycle()
    MenuButton(shortLabel(v) + " ▾", options.map { o -> o to { onSelect(o) } }, color = P.ink, active = v, width = width)
}

@UnstableApi
@Composable
private fun BackupLinks() {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val s = a.app.settings
    // Backing up: a password (or none), then where to save.
    var asking by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    // Restoring: the file's text, waiting for its password.
    var locked by remember { mutableStateOf<String?>(null) }
    var unlock by remember { mutableStateOf("") }
    var withSettings by remember { mutableStateOf(true) }

    // On the app's scope and all or nothing: leaving Settings, or a file that's broken half way, never leaves half a restore.
    fun restore(text: String, pass: String?) = a.app.scope.launch {
        try {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val relink = app.playa.data.Relink(a.app.library.library.value.songs)
                a.app.db.withTransaction { app.playa.data.Backup.importAll(a.dao, s, text, pass, withSettings, relink::find) }
            }
            locked = null; unlock = ""
            a.snack("Restored ${r.playlists} ${if (r.playlists == 1) "playlist" else "playlists"}" + (if (r.skipped > 0) " (${r.skipped} already here)" else "") +
                (if (r.plays > 0) ", ${r.plays} listens" else "") + (if (r.settings > 0) ", settings" else ""))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: app.playa.data.Backup.NeedsPassword) { locked = text
        } catch (e: app.playa.data.Backup.WrongPassword) { a.snack("Wrong password")
        } catch (e: Exception) { a.snack("Couldn't restore, nothing was changed: ${e.message}") }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val pass = password.takeIf { it.isNotEmpty() }; password = ""; again = ""
        if (uri == null) return@rememberLauncherForActivityResult
        a.app.scope.launch {
            runCatching {
                val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { app.playa.data.Backup.exportAll(a.dao, s, pass) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }
            }.onSuccess { a.snack(if (pass != null) "Backed up, locked with your password" else "Backed up") }.onFailure { a.snack("Couldn't save: ${it.message}") }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        a.app.scope.launch {
            val text = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { app.playa.data.Limits.text(it, app.playa.data.Limits.TEXT_FILE, "That file") } } }
                .getOrElse { a.snack("Couldn't read it: ${it.message}"); return@launch }
            restore(text, null)
        }
    }
    Row {
        LinkText("Back up") { asking = true }
        LinkText("Restore") { open.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
    }
    Toggle("Restore settings too", withSettings) { withSettings = it }
    if (asking) Popup({ asking = false; password = ""; again = "" }) {
        Text("BACK UP", style = Type.kicker)
        Text("Playlists, stars, Sync, history and settings.", style = Type.meta)
        Field(password, { password = it }, "Password (optional)", secret = true)
        if (password.isNotEmpty()) Field(again, { again = it }, "Password again", secret = true)
        val ok = password.isEmpty() || password == again
        if (password.isNotEmpty() && again.isNotEmpty() && !ok) Text("The passwords don't match.", style = Type.meta.copy(color = P.accent))
        Row {
            LinkText(if (password.isEmpty()) "Back up" else "Back up locked", enabled = ok) { asking = false; save.launch("playa-backup-${java.time.LocalDate.now()}.json") }
            LinkText("Cancel", color = P.graphite) { asking = false; password = ""; again = "" }
        }
    }
    locked?.let { text ->
        Popup({ locked = null; unlock = "" }) {
            Text("LOCKED BACKUP", style = Type.kicker)
            Field(unlock, { unlock = it }, "Password", secret = true, onSubmit = { restore(text, unlock) })
            Row {
                LinkText("Restore", enabled = unlock.isNotEmpty()) { restore(text, unlock) }
                LinkText("Cancel", color = P.graphite) { locked = null; unlock = "" }
            }
        }
    }
}

/** Clearing search and listening history, each after a confirmation. */
@UnstableApi
@Composable
private fun HistoryLinks() {
    val a = LocalActions.current
    var ask by remember { mutableStateOf<String?>(null) }
    val searches by a.app.settings.searchHistory.collectAsStateWithLifecycle()
    Row {
        LinkText("Clear searches", enabled = searches.isNotEmpty()) { ask = "search" }
        LinkText("Clear listens") { ask = "plays" }
    }
    ask?.let { what ->
        Popup({ ask = null }) {
            Text(if (what == "search") "CLEAR SEARCH HISTORY?" else "CLEAR LISTENING HISTORY?", style = Type.kicker)
            if (what != "search") Text("Stats go too. Can't be undone.", style = Type.body)
            LinkText("Clear") {
                ask = null
                if (what == "search") { a.app.settings.clearSearchHistory(); a.snack("Cleared") }
                else a.app.scope.launch { a.dao.clearPlays(); a.snack("Cleared") }
            }
        }
    }
}

/** Whether YouTube, SoundCloud and Bandcamp links open in Playa, and the way to Android's own switch for it. */
@Composable
private fun OpenLinksRow() {
    val ctx = LocalContext.current
    // Asked again each time Playa comes back to the front: the switch is in Android's settings.
    val on = remember(Idle.resumed) {
        runCatching {
            val s = ctx.getSystemService(android.content.pm.verify.domain.DomainVerificationManager::class.java).getDomainVerificationUserState(ctx.packageName)!!
            s.isLinkHandlingAllowed && s.hostToStateMap.values.any { it != android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_NONE }
        }.getOrDefault(false)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Open links from other apps", style = Type.body, modifier = Modifier.weight(1f))
        MenuLikeButton(if (on) "On" else "Set up") {
            runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))) }
        }
    }
    if (!on) Text("YouTube, SoundCloud and Bandcamp links: in Android's page, tap Add link and tick them all. If the site's own app still opens, turn off Open supported links for that app.", style = Type.meta)
}

private val CACHE_SIZES = listOf(0, 256, 512, 1024, 2048, 3072, 4096, 6144, 8192, 12288, 16384, 24576, 32768)

/** How much room streams kept on the phone may take, what they take now, and emptying it. */
@UnstableApi
@Composable
private fun CacheRow() {
    val a = LocalActions.current
    val s = a.app.settings
    val mb by s.cacheMb.collectAsStateWithLifecycle()
    val now by a.app.cache.state.collectAsStateWithLifecycle()
    fun size(m: Int) = when { m == 0 -> "Off"; m < 1024 -> "$m MB"; else -> "${m / 1024} GB" }
    WheelSetting("Cache for streams", mb, if (mb in CACHE_SIZES) CACHE_SIZES else (CACHE_SIZES + mb).sorted(), ::size) { s.setCacheMb(it) }
    if (mb > 0) {
        Text("Up to this size, keeps the streams you play. On Wi-Fi it also gets ready what's next in the queue and your latest played, latest starred, most played and latest added. Cached songs play without a connection.", style = Type.meta)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (now.names.size == 1) "1 song" else "${now.names.size} songs") + " · " + (if (now.bytes < 1L shl 30) "${now.bytes shr 20} MB" else "%.1f GB".format(now.bytes / (1L shl 30).toDouble())),
                style = Type.meta.copy(color = P.ink), modifier = Modifier.weight(1f))
            if (now.names.isNotEmpty()) LinkText("Empty", color = P.graphite) { a.app.scope.launch(kotlinx.coroutines.Dispatchers.IO) { a.app.cache.clear() } }
        }
    }
}
