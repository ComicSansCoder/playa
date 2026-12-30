package app.playa.ui

import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.input.pointer.pointerInput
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
internal object SettingsOpen {
    val open = mutableStateListOf<String>()
    fun only(heading: String) { open.clear(); open += heading }
}

/** A heading that folds its settings away (tap to open or close), like Snoopy's. */
@Composable
private fun Section(title: String, news: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val open = title in SettingsOpen.open
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().tap { if (open) SettingsOpen.open.remove(title) else SettingsOpen.open.add(title) }.padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), modifier = Modifier.weight(1f))
            if (news != null && !open) Text(news, style = Type.meta.copy(color = P.accent), modifier = Modifier.padding(end = 10.dp))
            Text(if (open) "▾" else "▸", style = Type.body.copy(color = if (open) P.accent else P.graphite))
        }
        if (open) Column(Modifier.padding(bottom = 14.dp), content = content)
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
    val folders by s.musicFolders.collectAsStateWithLifecycle()
    val addFolder = rememberAddFolder()
    var resetting by remember { mutableStateOf(false) }

    // A tap beside a box leaves it, which keeps what was typed. Only watched, never taken: the menus here need it too.
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    Column(Modifier.fillMaxSize().pointerInput(Unit) { awaitEachGesture { awaitFirstDown(); if (waitForUpOrCancellation() != null) focus.clearFocus() } }.verticalScroll(rememberScrollState()).imePadding().padding(horizontal = EDGE)) {
        Section("Playback") {
            Toggle("Autoplay", s.autoplay.collectAsStateWithLifecycle().value) { s.setAutoplay(it) }
            Choice("Autoplay mix", s.autoplayLean, listOf("Familiar", "Balanced", "Discover")) { s.setAutoplayLean(it) }
            Choice("Autoplay order", s.autoplayOrder, listOf("Playa", "YouTube Music")) { s.setAutoplayOrder(it) }
            val blocked by s.blocked.collectAsStateWithLifecycle()
            if (blocked.isNotEmpty()) {
                Text("Blocked from autoplay", style = Type.meta, modifier = Modifier.padding(top = 8.dp))
                blocked.sortedBy { it.lowercase() }.forEach { n ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(n, style = Type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).tap { a.nav.push(Route.ArtistPage(n)) }.padding(vertical = 8.dp))
                        LinkText("Unblock", color = P.graphite) { a.block(n, false) }
                    }
                }
            }
            Toggle("Scratch sound", s.scratch.collectAsStateWithLifecycle().value) { s.setScratch(it) }
            Choice("ReplayGain", s.replayGain, listOf("Off", "Track", "Album")) { s.setReplayGain(it) }
            var eqOpen by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Equaliser", style = Type.body, modifier = Modifier.weight(1f))
                MenuLikeButton(eqState()) { eqOpen = true }
            }
            if (eqOpen) EqualizerPopup { eqOpen = false }
            Toggle("Pause for other apps", s.pauseForOthers.collectAsStateWithLifecycle().value) { s.setPauseForOthers(it) }
            Toggle("Sleep timer", s.sleepTimer.collectAsStateWithLifecycle().value) { on -> s.setSleepTimer(on); if (!on) a.app.sleep.set(null) }
            Toggle("Resume long songs", s.resumeLong.collectAsStateWithLifecycle().value) { s.setResumeLong(it) }
            if (s.resumeLong.collectAsStateWithLifecycle().value)
                WheelSetting("Long means", s.resumeMinutes.collectAsStateWithLifecycle().value, (5..120 step 5).toList(), { "$it min" }) { s.setResumeMinutes(it) }
            Choice("Short swipe", s.swipeShort, listOf("Play next", "Add to queue")) { s.setSwipeShort(it) }
            Choice("Long swipe", s.swipeLong, listOf("Add to queue", "Play next", "None")) { s.setSwipeLong(it) }
            Toggle("Search plays one song", s.searchPlaysSingle.collectAsStateWithLifecycle().value) { s.setSearchPlaysSingle(it) }
        }

        Section("Library") {
            folders.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(a.app.tagWriter.rootName(f), style = Type.name)
                        if (f == folder) Text("Tagged files go here", style = Type.meta)
                    }
                    MoreButton(listOfNotNull(
                        if (f != folder) "Tagged" to { s.setLibraryFolder(f) } else null,
                        "Remove" to {
                            s.setMusicFolders(folders - f); a.app.library.release(android.net.Uri.parse(f))
                            if (f == folder) s.setLibraryFolder((folders - f).firstOrNull() ?: "")
                            a.app.library.refresh()
                        },
                    ), Modifier.offset(x = EDGE), tint = P.graphite)
                }
            }
            Buttons {
                LinkText("Add") { addFolder() }
                RescanLink()
            }
            Toggle("Show streams", s.libraryStreams.collectAsStateWithLifecycle().value) { s.setLibraryStreams(it) }
            Choice("Order", s.homeSort, HOME_SORTS) { s.setHomeSort(it) }
            Choice("Tabs", s.homeTabsAt, listOf("Top", "Bottom")) { s.setHomeTabsAt(it) }
            Toggle("Show playlists", s.playlistsOpen.collectAsStateWithLifecycle().value) { s.setPlaylistsOpen(it) }
            Choice("Scroll bar", s.railSide, listOf("Right", "Left")) { s.setRailSide(it) }
            Choice("Drag speed", s.edgeSpeed, listOf("Slow", "Normal", "Fast")) { s.setEdgeSpeed(it) }
            KeptField(s.playlistPrefix.collectAsStateWithLifecycle().value, "Playlist name prefix") { s.setPlaylistPrefix(it) }
            WheelSetting("New releases", s.releaseWeeks.collectAsStateWithLifecycle().value, (1..4).toList(), { if (it == 1) "1 week" else "$it weeks" }) { s.setReleaseWeeks(it) }
            Toggle("Release alerts", s.releaseNotify.collectAsStateWithLifecycle().value) { s.setReleaseNotify(it) }
            LinkText("Check", color = P.graphite) { val go = { a.app.releases.check(force = true); a.nav.push(Route.Releases) }; if (s.offlineOnly.value) a.offline(go) else go() }
        }

        Section("Look") {
            Choice("Theme", s.theme, listOf("Dark", "Light", "System")) { s.setTheme(it) }
            Choice("Night mode", s.nightLight, listOf("Off", "On", "Routine")) { s.setNightLight(it) }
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = Type.body, modifier = Modifier.weight(1f))
                    ChoiceButton(s.artStyle(k), listOf("Dithered", "Gradient"), 118.dp) { s.setArtStyle(k, it) }
                    ChoiceButton(s.artEffect(k), listOf("None", "Holographic"), 86.dp, shortLabel = { if (it == "Holographic") "Holo" else it }) { s.setArtEffect(k, it) }
                }
            }
            Choice("Sheen", s.holoColours, listOf("Random", "Cover")) { s.setHoloColours(it) }
            Choice("Sheen motion", s.holoMotion, listOf("Tilt", "Static", "Shimmer")) { s.setHoloMotion(it) }
            WheelSetting("Sheen fade", s.sheenFade.collectAsStateWithLifecycle().value, listOf(2, 3, 5, 8, 10, 15, 20, 30, 45, 60, 90, 120), { "$it s" }) { s.setSheenFade(it) }
        }

        Section("Streaming") {
            Toggle("Offline mode", s.offlineOnly.collectAsStateWithLifecycle().value) { s.setOffline(it) }
            Choice("Search on", s.searchSource, app.playa.online.Source.entries.map { it.label }) { s.setSearchSource(it) }
            Toggle("Waveforms", s.streamWaveforms.collectAsStateWithLifecycle().value) { s.setStreamWaveforms(it) }
            CacheRow()
            OpenLinksRow()
        }

        Section("Downloads") {
            Choice("Download with", s.addVia, listOf("Ask", "Playa", "Seeker")) { s.setAddVia(it) }
            Choice("Format", s.downloadFormat, listOf("M4A", "Best")) { s.setDownloadFormat(it) }
            Toggle("Wi-Fi only", s.wifiOnly.collectAsStateWithLifecycle().value) { s.setWifiOnly(it) }
        }

        Section("Accounts") {
            Text("Optional keys of your own. For whole playlists in Sync:", style = Type.meta)
            SharedKeys()
            Text("For better autoplay:", style = Type.meta, modifier = Modifier.padding(top = 14.dp))
            KeyField("ListenBrainz", app.playa.data.Secrets.LISTENBRAINZ, "User token", "ListenBrainz refused this token. Copy it again from listenbrainz.org/settings.", app.playa.discover.Autoplay::listenBrainzTokenWorks)
            KeyField("Last.fm", app.playa.data.Secrets.LASTFM, "API key", "Last.fm refused this key. Copy it again from last.fm/api/accounts.", app.playa.discover.Autoplay::lastfmKeyWorks)
        }

        Section("Tagging") {
            val autoTag by s.autoTag.collectAsStateWithLifecycle()
            val log by s.autoTagLog.collectAsStateWithLifecycle()
            LinkText("Tag") { a.nav.push(Route.BulkTag) }
            Toggle("Tag new files", autoTag) { s.setAutoTag(it) }
            if (log.isNotBlank()) {
                var all by remember { mutableStateOf(false) }
                val lines = log.lines()
                Text((if (all) lines else lines.take(8)).joinToString("\n"), style = Type.nameSmall, modifier = Modifier.padding(vertical = 6.dp))
                Buttons {
                    if (lines.size > 8) LinkText(if (all) "Less" else "More", color = P.graphite) { all = !all }
                    LinkText("Clear", color = P.graphite) { s.logAutoTagClear() }
                }
            }
        }

        Section("Backup") {
            BackupLinks()
            ImportLinks()
        }

        Section("History") { HistoryLinks() }

        val newer by a.app.extractor.newer.collectAsStateWithLifecycle()
        val update by a.app.updates.newer.collectAsStateWithLifecycle()
        // By itself at the end, where it's looked for when something's wrong.
        Section("Advanced", update?.let { "$it is out" }) {
            update?.let { LinkText("Update") { a.openUpdate() } }
            LinkText("Intro", color = P.graphite) { s.setIntroSeen(false) }
            Text("Naming script", style = Type.meta)
            KeptField(script, "Script", multiline = true, plain = true, onEdit = { scriptEdit = it }) { s.setScript(it) }
            val ex = remember(scriptEdit, folder) {
                runCatching { TagWriter.plan(scriptEdit, TagSet(title = "So What", artist = "Miles Davis", albumArtist = "Miles Davis", album = "Kind of Blue",
                    date = "1959-08-17", track = 1, trackTotal = 5, disc = 1, discTotal = 1), a.app.tagWriter.rootName(folder), "flac") }.getOrNull()
            }
            Text(ex?.let { it.first + it.second } ?: "This script has a mistake in it: files keep their names until it's mended.", style = Type.nameSmall.copy(color = if (ex == null) P.accent else P.graphite))
            if (scriptEdit != Settings.DEFAULT_SCRIPT) LinkText("Default", color = P.graphite) { scriptEdit = Settings.DEFAULT_SCRIPT; s.setScript(Settings.DEFAULT_SCRIPT) }
            KeptField(contact, "MusicBrainz contact", plain = true) { s.setMbContact(it) }
            LinkText("Reset", color = P.graphite, modifier = Modifier.padding(top = 10.dp)) { resetting = true }
            Text("Playa ${app.playa.BuildConfig.VERSION_NAME} · extractor ${app.playa.online.Online.EXTRACTOR}" + (newer?.let { " · $it is out" } ?: ""),
                style = Type.meta.copy(color = if (newer != null) P.accent else P.graphite), modifier = Modifier.padding(top = 10.dp))
            Text("libVLC (LGPL 2.1+) · NewPipeExtractor (GPL 3.0) · jaudiotagger (LGPL) · MusicBrainz, ListenBrainz, Cover Art Archive · " +
                "IBM Plex, Noto Music (OFL)", style = Type.meta)
        }
        LinkText("Report a problem", Modifier.padding(top = 14.dp)) { a.report() }
        Spacer(Modifier.height(40.dp))
    }
    if (resetting) Popup({ resetting = false }) {
        Text("RESET EVERY SETTING?", style = Type.kicker)
        Text("Music, playlists and history stay.", style = Type.body)
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { resetting = false }
            LinkText("Reset") {
                resetting = false
                val before = s.exportJson()
                s.resetToDefaults(); a.undoable("Settings reset") { s.undoReset(before) }
            }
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
    val nightNow = Night.kelvin > 0
    var eq by remember { mutableStateOf(false) }
    var sleep by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuickTile("Offline", if (offline) "On" else "Off", offline, Modifier.weight(1f)) { s.setOffline(!offline) }
            // Only the night light: the theme itself is chosen in Settings.
            QuickTile("Night", if (nightNow) "On" else "Off", nightNow, Modifier.weight(1f)) { s.toggleNight() }
            QuickTile("Streams", if (streams) "In library" else "Hidden", streams, Modifier.weight(1f)) { s.setLibraryStreams(!streams) }
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuickTile("Import", ImportState.progress?.let { "Running" } ?: "Links, files", false, Modifier.weight(1f)) { ImportState.asking = true }
            QuickTile("Equaliser", eqState(), s.eqOn.collectAsStateWithLifecycle().value, Modifier.weight(1f)) { eq = true }
            val at by a.app.sleep.at.collectAsStateWithLifecycle()
            QuickTile("Sleep", if (at != null) "On" else "Off", at != null, Modifier.weight(1f)) { sleep = true }
        }
    }
    if (eq) EqualizerPopup { eq = false }
    if (sleep) SleepPopup { sleep = false }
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
 * The panel behind the title bar's gear: six tiles that drop down over the top of the page, which
 * stays where it is and can still be used. The gear again folds it; held, the gear opens all of Settings.
 */
@UnstableApi
@Composable
fun QuickPanel(modifier: Modifier = Modifier) {
    val a = LocalActions.current
    // Said once, under the tiles rather than over them.
    val first = remember { "gear" !in a.app.settings.tips.value }
    LaunchedEffect(Unit) { a.app.settings.setTip("gear") }
    Column(modifier.fillMaxWidth().background(P.paper).padding(horizontal = EDGE)) {
        QuickRow()
        if (first) Text("Hold the gear for all settings.", style = Type.meta, modifier = Modifier.padding(bottom = 10.dp))
        Rule(thick = true)
    }
}

/** Import, wherever it was asked for. */
@UnstableApi
@Composable
fun ImportPopup() {
    if (ImportState.asking) Popup({ ImportState.asking = false }) {
        Text("IMPORT", style = Type.kicker)
        ImportLinks(inline = true)
    }
}

/** A key for a service: checked with it before it's kept; once saved, never shown again, only removed. */
@UnstableApi
@Composable
private fun KeyField(service: String, name: String, hint: String, refused: String, works: (String) -> Boolean) {
    val a = LocalActions.current
    val names by a.app.secrets.names.collectAsStateWithLifecycle()
    var testing by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf<String?>(null) }
    Text(service.uppercase(), style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = 6.dp))
    if (name in names) return KeyLine(service) { a.app.secrets.put(name, null) }
    KeptField("", hint, secret = true) { v0 ->
        val v = v0.trim()
        if (v.isEmpty() || testing) return@KeptField
        testing = true; wrong = null
        a.app.scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { works(v) } }
                .onSuccess { good -> if (good) { a.app.secrets.put(name, v); a.snack("$service accepted the key") } else wrong = refused }
                .onFailure { wrong = app.playa.online.Online.explain(it) }
            testing = false
        }
    }
    if (testing) Loading("Checking with $service") else wrong?.let { Text(it, style = Type.meta.copy(color = P.accent)) }
}

/** What can go on the selection bar as buttons. */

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
    LinkText(if (busy) "Reading…" else "Rescan", modifier, enabled = !busy) {
        busy = true
        a.app.scope.launch {
            try { val n = a.app.library.rescan(); a.snack(if (n == 0) "Library is up to date" else "Read $n new or changed ${if (n == 1) "file" else "files"}") }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { a.offer("Your folders couldn't be read: ${e.message ?: "Android gave no reason"}.", "Folders") { a.settings("Library") } }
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
    MenuButton(brief(shortLabel(v)) + " ▾", options.map { o -> brief(o) to { onSelect(o) } }, color = P.ink, active = brief(v), width = width)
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
    var wrong by remember { mutableStateOf(false) }

    // On the app's scope and all or nothing: leaving Settings, or a file that's broken half way, never leaves half a restore.
    var reopen by remember { mutableStateOf({}) }
    fun restore(text: String, pass: String?) { a.app.scope.launch {
        try {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val relink = app.playa.data.Relink(a.app.library.library.value.songs)
                a.app.db.withTransaction { app.playa.data.Backup.importAll(a.dao, s, text, pass, withSettings, { k, jpeg -> if (!a.app.pictures.has(k)) a.app.pictures.put(k, jpeg) }, relink::find) }
            }
            locked = null; unlock = ""
            a.snack("Restored ${r.playlists} ${if (r.playlists == 1) "playlist" else "playlists"}" + (if (r.skipped > 0) " (${r.skipped} already here)" else "") +
                (if (r.plays > 0) ", ${r.plays} listens" else "") + (if (r.settings > 0) ", settings" else ""))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: app.playa.data.Backup.NeedsPassword) { locked = text
        } catch (e: app.playa.data.Backup.WrongPassword) { wrong = true
        } catch (e: Exception) { locked = null; a.offer("This backup couldn't be restored, and nothing was changed: ${e.message ?: "it isn't a Playa backup"}.", "Another") { reopen() } }
    } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val pass = password.takeIf { it.isNotEmpty() }; password = ""; again = ""
        if (uri == null) return@rememberLauncherForActivityResult
        a.app.scope.launch {
            runCatching {
                val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { app.playa.data.Backup.exportAll(a.dao, s, pass, a.app.pictures::bytes) }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }
            }.onSuccess { a.snack(if (pass != null) "Backed up, locked with your password" else "Backed up") }.onFailure { a.offer("The backup couldn't be written there: ${it.message ?: "Android gave no reason"}. Another folder may work.", "Retry") { asking = true } }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        a.app.scope.launch {
            val text = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { app.playa.data.Limits.text(it, app.playa.data.Limits.TEXT_FILE, "That file") } } }
                .getOrElse { a.offer("That file couldn't be opened: ${it.message ?: "Android gave no reason"}.", "Another") { reopen() }; return@launch }
            restore(text, null)
        }
    }
    reopen = { open.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
    Buttons {
        LinkText("Backup") { asking = true }
        LinkText("Restore") { reopen() }
    }
    Toggle("Restore settings too", withSettings) { withSettings = it }
    if (asking) Popup({ asking = false; password = ""; again = "" }) {
        Text("BACKUP", style = Type.kicker)
        Text("Playlists, stars, Sync, history and settings.", style = Type.meta)
        Field(password, { password = it }, "Password (optional)", secret = true)
        if (password.isNotEmpty()) Field(again, { again = it }, "Password again", secret = true)
        val ok = password.isEmpty() || password == again
        if (password.isNotEmpty() && again.isNotEmpty() && !ok) Text("The passwords don't match.", style = Type.meta.copy(color = P.accent))
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { asking = false; password = ""; again = "" }
            LinkText("Save", enabled = ok) { asking = false; save.launch("playa-backup-${java.time.LocalDate.now()}.json") }
        }
    }
    locked?.let { text ->
        Popup({ locked = null; unlock = "" }) {
            Text("LOCKED BACKUP", style = Type.kicker)
            Field(unlock, { unlock = it; wrong = false }, "Password", secret = true, onSubmit = { restore(text, unlock) })
            if (wrong) Text("That isn't the password this backup was locked with.", style = Type.meta.copy(color = P.accent))
            PopupButtons {
                LinkText("Cancel", color = P.graphite) { locked = null; unlock = ""; wrong = false }
                LinkText("Restore", enabled = unlock.isNotEmpty()) { restore(text, unlock) }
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
    @Composable fun line(name: String, enabled: Boolean, what: String) = Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, style = Type.body, modifier = Modifier.weight(1f))
        LinkText("Clear", color = P.graphite, enabled = enabled) { ask = what }
    }
    line("Searches", searches.isNotEmpty(), "search")
    line("Listens and stats", true, "plays")
    ask?.let { what ->
        Popup({ ask = null }) {
            Text(if (what == "search") "CLEAR SEARCH HISTORY?" else "CLEAR LISTENING HISTORY?", style = Type.kicker)
            Text(if (what != "search") "Stats, Most played and autoplay start over. This can't be undone." else "This can't be undone.", style = Type.body)
            PopupButtons {
                LinkText("Cancel", color = P.graphite) { ask = null }
                LinkText("Clear") {
                    ask = null
                    if (what == "search") { a.app.settings.clearSearchHistory(); a.snack("Searches cleared") }
                    else a.app.scope.launch { a.dao.clearPlays(); a.snack("Listens cleared") }
                }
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
        Text("Open links", style = Type.body, modifier = Modifier.weight(1f))
        MenuLikeButton(if (on) "On" else "Off") {
            runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))) }
        }
    }
    if (!on) Text("Opens music links in Playa: tap Add link there and tick them all.", style = Type.meta)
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
    WheelSetting("Stream cache", mb, if (mb in CACHE_SIZES) CACHE_SIZES else (CACHE_SIZES + mb).sorted(), ::size) { s.setCacheMb(it) }
    if (mb > 0) {
        Text("Songs you stream stay on the phone, to play again without a connection.", style = Type.meta)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (now.names.size == 1) "1 song" else "${now.names.size} songs") + " · " + (if (now.bytes < 1L shl 30) "${now.bytes shr 20} MB" else "%.1f GB".format(now.bytes / (1L shl 30).toDouble())),
                style = Type.meta.copy(color = P.ink), modifier = Modifier.weight(1f))
            if (now.names.isNotEmpty()) LinkText("Empty", color = P.graphite) { a.app.scope.launch(kotlinx.coroutines.Dispatchers.IO) { a.app.cache.clear() } }
        }
    }
}
