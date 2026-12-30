package app.playa

import app.playa.ui.Glyph
import app.playa.online.OtherCopy
import app.playa.data.Names
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.Manifest
import android.content.ComponentName
import android.os.Bundle
import androidx.lifecycle.withResumed
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.playa.playback.PlaybackService
import app.playa.ui.*
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@UnstableApi
class MainActivity : ComponentActivity() {
    private var controller: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val black = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = black, navigationBarStyle = black)
        val app = PlayaApp.get(this)
        Incoming.take(intent)
        setContent { Root(app) }
    }

    override fun onStart() {
        super.onStart()
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
    }

    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); Incoming.take(intent) }

    // Sheens and other endless animations stop while Playa isn't in front (see Idle).
    override fun onResume() { super.onResume(); Idle.resumed = true }
    override fun onPause() { Idle.resumed = false; super.onPause() }

    override fun onStop() {
        controller?.let(MediaController::releaseFuture); controller = null
        super.onStop()
    }

}

private val SECTIONS = listOf("Library", "Downloads", "Files", "History & Stats", "Settings")

@UnstableApi
@Composable
private fun Root(app: PlayaApp) {
    val ui = rememberPlayerUi(app.player)
    val nav = androidx.lifecycle.viewmodel.compose.viewModel<NavModel>().nav
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var message by remember { mutableStateOf<String?>(null) }
    // A button on the message: Undo for what can be put back, or the way on from something that didn't work.
    var undo by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val actions = remember { Actions(app, nav) { m, label, run -> message = m; undo = if (label != null && run != null) label to run else null } }
    val stars by remember { app.db.dao().starKeys() }.collectAsStateWithLifecycle(emptyList())
    LaunchedEffect(stars) { actions.stars = stars.toSet() }
    // Autoplay's suggestions aren't "in the queue" for the accent elsewhere until they play.
    val suggested by app.autoplay.added.collectAsStateWithLifecycle()
    LaunchedEffect(ui.queue, suggested) { actions.queueKeys = ui.queue.mapTo(HashSet()) { it.key } - suggested }
    val libStreams by app.settings.libraryStreams.collectAsStateWithLifecycle()
    val offlineNow by app.settings.offlineOnly.collectAsStateWithLifecycle()
    LaunchedEffect(libStreams, offlineNow) { actions.streamsInLibrary = libStreams && !offlineNow }
    val songs by app.songs.collectAsStateWithLifecycle()
    val libraryNow by app.library.library.collectAsStateWithLifecycle()
    LaunchedEffect(libraryNow) { actions.libraryTick++ }
    LaunchedEffect(ui.track?.key, songs) { actions.playingKey = ui.track?.key; actions.playingOwn = ui.track?.let { actions.localOf(it).key } }
    LaunchedEffect(songs) { actions.savedStreams = songs.filter { it.isOnline }.mapTo(HashSet()) { it.key } }
    val offline by app.settings.offlineOnly.collectAsStateWithLifecycle()
    val tagged by app.autoTagged.collectAsStateWithLifecycle()
    val notice by app.notice.collectAsStateWithLifecycle()
    LaunchedEffect(notice) { notice?.let { actions.snack(it); app.notice.value = null } }
    LaunchedEffect(tagged) { if (tagged > 0) { actions.offer("Tagged $tagged new ${if (tagged == 1) "file" else "files"}", "Show") { actions.settings("Tagging") }; app.autoTagged.value = 0 } }
    // Opens where it was left.
    val section by app.settings.lastSection.collectAsStateWithLifecycle()
    val searching = nav.top == Route.Search
    val sheetScope = rememberCoroutineScope()
    val sheet = remember { Sheet(sheetScope) }
    // What other apps, the widgets and the notifications asked for. A link stays until it's answered (see the pop-up).
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Incoming.ask) {
        val ask = Incoming.ask ?: return@LaunchedEffect
        if (ask is Ask.Link) return@LaunchedEffect
        // Only the screen in front answers: one that's closing would take the request with it.
        lifecycle.withResumed {}
        if (Incoming.ask !== ask) return@LaunchedEffect
        Incoming.ask = null
        // On the app's scope: clearing the request above ends this effect.
        app.scope.launch {
            suspend fun showPlaying() { if (app.player.currentTrack != null) sheet.pos.snapTo(0f) }
            when (ask) {
                is Ask.Search -> if (ask.play) {
                    if (ask.query.text.isNotBlank()) actions.snack("Finding ${ask.query.text}…")
                    val why = app.requests.play(ask.query)
                    if (why != null) actions.offer(why, "Search") { actions.search(ask.query.text) } else showPlaying()
                } else {
                    SearchState.reset(); SearchState.query = ask.query.text; SearchState.asked = true
                    sheet.pos.snapTo(1f); if (nav.top != Route.Search) nav.push(Route.Search)
                }
                is Ask.AudioFile -> { val why = app.requests.open(ask.uri); if (why != null) actions.offer(why, "Library") { actions.section("Library") } else showPlaying() }
                is Ask.OpenList -> {
                    actions.selection.clear()
                    val (kind, id) = ask.key.split(':', limit = 2)
                    // A widget can be a moment behind.
                    val gone = when (kind) {
                        "pl" -> app.db.dao().playlists().first().none { it.id == id.toLong() }
                        "sh" -> app.db.dao().sharedListsOnce().none { it.id == id.toLong() }
                        else -> false
                    }
                    if (gone) { actions.offer("That playlist was deleted. History keeps it.", "History") { actions.section("History & Stats") }; return@launch }
                    val route = when (kind) { "pl" -> Route.PlaylistPage(id.toLong()); "sh" -> Route.SharedPage(id.toLong()); else -> Route.AutoPlaylist(id) }
                    sheet.pos.snapTo(1f); app.settings.setLastSection("Library"); nav.stack.clear(); nav.push(route)
                    if (ask.play) actions.playList(ask.key)
                }
                Ask.NowPlaying -> showPlaying()
                Ask.NewReleases -> { sheet.pos.snapTo(1f); if (nav.top != Route.Releases) nav.push(Route.Releases) }
                is Ask.Link -> {}
            }
        }
    }
    val menu = remember { SectionMenu(SECTIONS) { s -> app.settings.setLastSection(s); nav.stack.clear() } }
    var quick by remember { mutableStateOf(false) }
    // The songs selected; with more than one, the playlists to put them in take the player's place.
    val picks = actions.selection.picks.values.toList()
    val chosen by produceState(emptyList<app.playa.data.Track>(), picks.map { it.id }) { value = picks.flatMap { it.tracks() }.distinctBy { it.key } }
    val many = actions.selection.active && chosen.size > 1 && picks.none { it.listKey != null || it.playlistId != null }
    LaunchedEffect(many) { actions.selectingMany = many }
    // The queue was emptied: Now Playing has nothing to show, and left open (but invisible) it would
    // lie over the whole app and swallow every touch.
    LaunchedEffect(ui.track == null) { if (ui.track == null && sheet.isOpen) sheet.pos.snapTo(1f) }
    // Moving to another page or section folds Quick settings away.
    LaunchedEffect(section, nav.top) { quick = false }
    val accent by app.settings.accent.collectAsStateWithLifecycle()
    val fadeS by app.settings.sheenFade.collectAsStateWithLifecycle()
    val edgeSpeed by app.settings.edgeSpeed.collectAsStateWithLifecycle()
    LaunchedEffect(fadeS, edgeSpeed) { Idle.QUIET_MS = fadeS * 1000L; EdgeScroll.SPEED_DP = when (edgeSpeed) { "Slow" -> 500f; "Fast" -> 1500f; else -> 900f } }
    // Light, dark, and the night light (which is always dark), checked again every minute for the routine.
    val themeSetting by app.settings.theme.collectAsStateWithLifecycle()
    val nightMode by app.settings.nightLight.collectAsStateWithLifecycle()
    val nightK by app.settings.nightKelvin.collectAsStateWithLifecycle()
    val nightFrom by app.settings.nightFrom.collectAsStateWithLifecycle()
    val nightTo by app.settings.nightTo.collectAsStateWithLifecycle()
    val nightSnooze by app.settings.nightSnooze.collectAsStateWithLifecycle()
    var nightNow by remember { mutableStateOf(app.settings.nightOn()) }
    LaunchedEffect(nightMode, nightFrom, nightTo, nightSnooze) { while (true) { nightNow = app.settings.nightOn(); delay(30_000) } }
    LaunchedEffect(nightNow, nightK) { Night.kelvin = if (nightNow) nightK else 0 }
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val light = !nightNow && (themeSetting == "Light" || (themeSetting == "System" && !systemDark))
    val activity = ctx as? androidx.activity.ComponentActivity
    LaunchedEffect(light) {
        val style = if (light) SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) else SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        activity?.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    // A picture for a playlist: Android's own picker, which shows Playa only what's picked.
    var pictureFor by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val pickPicture = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val key = pictureFor; pictureFor = null
        if (uri != null && key != null) app.scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { app.pictures.put(key, uri) } }
                .onFailure { actions.offer("That picture couldn't be read. Another one may work.", "Another") { actions.picturing = key } }
        }
    }
    LaunchedEffect(actions.picturing) { actions.picturing?.let { pictureFor = it; actions.picturing = null; pickPicture.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } }
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Report.fresh(app) }) actions.offer("Playa closed by accident last time. A report helps mend it.", "Report") { actions.report() } }
    LaunchedEffect(Unit) { notif.launch(Manifest.permission.POST_NOTIFICATIONS) }
    LaunchedEffect(ui.error) { ui.error?.let { e ->
        val failed = ui.track
        when {
            app.settings.offlineOnly.value && failed?.isOnline == true -> actions.offline { ui.p.prepare(); ui.p.play() }
            // Only looked for elsewhere if there's something to look for.
            failed != null && OtherCopy.NONE in e -> actions.offer(e, "Search") { val (by, title) = Names.shown(failed); actions.search("$by $title") }
            else -> actions.offer(e, "Retry") { ui.p.prepare(); ui.p.play() }
        }
        ui.error = null
    } }
    LaunchedEffect(message, undo) { message?.let { m -> delay((if (undo != null) 5000L else 2600L) + (m.length - 40).coerceAtLeast(0) * 45L); message = null; undo = null } }
    // Deleting asks here first; files in chosen folders have no trash, so it can't be undone.
    var deleting by remember { mutableStateOf<List<app.playa.data.Track>?>(null) }
    LaunchedEffect(actions.trashRequest) { actions.trashRequest?.let { deleting = it; actions.trashRequest = null } }

    // Adding to playlists opens the PLAYLISTS row: on Home it's the row itself, elsewhere it's docked above the player.
    LaunchedEffect(actions.addToPlaylist) { if (actions.addToPlaylist != null) sheet.hide() }
    BackHandler(actions.menu.open || quick || menu.open || sheet.isOpen || nav.stack.isNotEmpty() || actions.selection.active || section != "Library" || actions.addToPlaylist != null) {
        when {
            actions.menu.open -> actions.menu.close()
            quick -> quick = false
            menu.open -> menu.open = false
            actions.addToPlaylist != null -> actions.addToPlaylist = null
            actions.selection.active -> actions.selection.clear()
            sheet.isOpen -> sheet.hide()
            nav.stack.isNotEmpty() -> nav.pop()
            else -> app.settings.setLastSection("Library")
        }
    }

    PlayaTheme(accent, section == "Settings" && nav.stack.isEmpty() && !searching, light) {
        CompositionLocalProvider(LocalActions provides actions, LocalDither provides offline) {
            Idle.Watch(Modifier.fillMaxSize().nightLight()) {
            Box(Modifier.fillMaxSize().background(P.paper)) {
                // Under Now Playing this can't be seen or touched, so a screen reader passes it over too.
                Column(Modifier.fillMaxSize().systemBarsPadding().then(if (sheet.isOpen || actions.menu.open) Modifier.clearAndSetSemantics { } else Modifier)) {
                    Column(Modifier.padding(horizontal = 6.dp).padding(top = 2.dp)) {
                        Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (actions.selection.active) {
                                Box(Modifier.size(48.dp).tap { actions.selection.clear() }, contentAlignment = Alignment.Center) { Icon(Glyph.Close, "Unselect", tint = P.ink) }
                                Text("${actions.selection.picks.size}", style = Type.masthead.copy(fontSize = 24.sp), maxLines = 1, modifier = Modifier.weight(1f))
                                // The same four as in every menu; the rest under ⋮.
                                selectionMenu(actions, chosen).quick.forEach { q -> IconBtn(q.icon, q.label, tint = if (q.on) P.accent else P.ink, enabled = q.enabled) { q.run() } }
                                ContextDots({ selectionMenu(actions, chosen) })
                            } else {
                                // Back is Android's own swipe; this is the short way out of however many pages.
                                if (nav.top != null && !searching) Box(Modifier.size(48.dp).tap { actions.section("Library") }, contentAlignment = Alignment.Center) { Icon(Glyph.Home, "Home", tint = P.ink) }
                                // The title is the menu: tap it, or hold and slide to a section.
                                Box(Modifier.weight(1f).padding(start = if (nav.top != null && !searching) 0.dp else 12.dp)) {
                                    MenuTitle(menu) {
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                                            if (searching && (SearchState.busy || SearchState.albumLoading)) Searching(Type.masthead)
                                            else Text(when { searching -> "Search"; section == "Library" -> "Playa"; else -> section },
                                                style = if (nav.top != null && !searching) Type.masthead.copy(fontSize = 22.sp, color = P.graphite) else Type.masthead, maxLines = 1)
                                            Text(" ▾", style = Type.body.copy(color = if (menu.open) P.accent else P.graphite))
                                        }
                                    }
                                }
                                // Quick settings, left of search.
                                Box(Modifier.size(48.dp).tapOrHold(onTap = { quick = !quick }, onHold = { quick = false; actions.section("Settings") })
                                    .semantics { contentDescription = "Quick settings" }, contentAlignment = Alignment.Center) { Gear(tint = if (quick) P.accent else P.ink) }
                                Box(Modifier.size(48.dp).tap { nav.toggleSearch() }, contentAlignment = Alignment.Center) {
                                    Icon(if (searching) Glyph.Close else Glyph.Search, "Search", tint = if (searching) P.accent else P.ink)
                                }
                            }
                        }
                        Rule(thick = true, modifier = Modifier.padding(horizontal = 12.dp))
                    }
                    Box(Modifier.weight(1f)) {
                        val slide = with(LocalDensity.current) { 60.dp.roundToPx() }
                        val key: Any = nav.top ?: section
                        // Each page keeps its saved state (scroll position, open album, search) while
                        // another is on top of it, so Back returns to the same place.
                        val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                        AnimatedContent(key to nav.stack.size, transitionSpec = {
                            if (initialState.first is Route || targetState.first is Route) Motion.sharedX(targetState.second >= initialState.second, slide)
                            else Motion.fadeThrough()
                        }, contentKey = { it.first }, label = "page") { (k, _) ->
                          pages.SaveableStateProvider(pageKey(k)) {
                            when (k) {
                                is Route.AlbumPage -> AlbumPage(k.id, ui)
                                is Route.PlaylistPage -> PlaylistPage(k.id, ui)
                                is Route.ArtistPage -> ArtistPage(k.name, ui)
                                is Route.ReleasePage -> ReleasePage(k.release, ui)
                                is Route.TrackInfo -> TrackInfoPage(k.track, ui)
                                is Route.AutoPlaylist -> AutoPlaylistPage(k.kind, ui)
                                is Route.SharedPage -> SharedPage(k.id, ui)
                                Route.BulkTag -> BulkTagScreen()
                                Route.Releases -> ReleasesPage(ui)
                                is Route.Tagger -> TaggerScreen(k.tracks)
                                Route.Search -> SearchScreen(ui)
                                "History & Stats" -> StatsScreen(ui)
                                "Settings" -> SettingsScreen()
                                "Files" -> FilesScreen()
                                "Downloads" -> DownloadsScreen(ui)
                                else -> LibraryScreen(ui)
                            }
                          }
                        }
                        // Quick settings: over the top of the page, not hiding it.
                        androidx.compose.animation.AnimatedVisibility(quick, Modifier.align(Alignment.TopCenter),
                            enter = androidx.compose.animation.expandVertically(Motion.enter(200)), exit = androidx.compose.animation.shrinkVertically(Motion.exit(150))) {
                            QuickPanel()
                        }
                        // With the tabs at the bottom (or the playlists open there, adding to them), messages show at the top.
                        val tabsAt by app.settings.homeTabsAt.collectAsStateWithLifecycle()
                        if (!sheet.isOpen) MessageBar(message, undo, Modifier.align(if (tabsAt == "Bottom" || actions.addToPlaylist != null) Alignment.TopCenter else Alignment.BottomCenter)) { message = null; undo = null }
                        SectionMenuPanel(menu, if (searching) null else section, Modifier.padding(start = 12.dp))
                    }
                    if (many && actions.addToPlaylist == null) SelectionShelf(chosen)
                    else {
                        if (nav.top != null || section != "Library" || searching) PickShelf()
                        PlayingBar(ui, sheet)
                    }
                }
                // Now Playing sits below the screen and slides up with the finger.
                val vt = remember { androidx.compose.ui.input.pointer.util.VelocityTracker() }
                Box(Modifier.fillMaxSize().onSizeChanged { sheet.heightPx = it.height.toFloat().coerceAtLeast(1f) }
                    .then(if (sheet.isOpen) Modifier.pointerInput(Unit) {
                        // Measured on this fixed layer, so the sheet tracks the finger one-to-one.
                        detectVerticalDragGestures(
                            onDragStart = { vt.resetTracking(); sheet.begin() },
                            onDragEnd = { sheet.settle(vt.calculateVelocity().y) },
                            onDragCancel = { sheet.settle(0f) },
                        ) { c, dd -> vt.addPosition(c.uptimeMillis, c.position); sheet.drag(dd); c.consume() }
                    } else Modifier)) {
                    if (sheet.isOpen && ui.track != null) Box(Modifier.fillMaxSize().graphicsLayer { translationY = sheet.pos.value * size.height }) {
                        NowPlaying(ui, sheet)
                        // Messages (and their Undo) show over Now Playing too, e.g. after clearing the queue:
                        // at the top, clear of the play controls.
                        MessageBar(message, undo, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 48.dp)) { message = null; undo = null }
                    }
                }
                (Incoming.ask as? Ask.Link)?.let { l -> LinkPopup(l.text) { Incoming.ask = null } }
                // The welcome tour: on a first launch, or when asked for again in Settings.
                if (!app.settings.introSeen.collectAsStateWithLifecycle().value) Intro { app.settings.setIntroSeen(true) }
                ContextMenuHost(actions.menu)
                RenamePopup()
                StreamSwapPopup()
                ImportPopup()
                AskPopup()
                UpdatePopup()
                actions.confirming?.let { (text, yes, then) ->
                    Popup({ actions.confirming = null }) {
                        Text(text, style = Type.body)
                        PopupButtons {
                            LinkText("Cancel", color = P.graphite) { actions.confirming = null }
                            LinkText(yes) { actions.confirming = null; then() }
                        }
                    }
                }
                deleting?.let { list ->
                    Popup({ deleting = null }) {
                        Text(if (list.size == 1) "DELETE THIS FILE?" else "DELETE ${list.size} FILES?", style = Type.kicker)
                        Text("Can't be undone.", style = Type.body)
                        Text(list.take(6).joinToString("\n") { it.title } + if (list.size > 6) "\n…" else "", style = Type.nameSmall, modifier = Modifier.padding(vertical = 6.dp))
                        PopupButtons {
                            LinkText("Cancel", color = P.graphite) { deleting = null }
                            LinkText("Delete") {
                                deleting = null
                                app.scope.launch {
                                    val failed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        list.count { t -> runCatching { app.tagWriter.delete(android.net.Uri.parse(t.uri)) }.getOrDefault(false) != true }
                                    }
                                    if (failed == 0) actions.snack("Deleted")
                                    else actions.offer("${if (failed == 1) "1 file" else "$failed files"} couldn't be deleted: Playa may have lost access to the folder.", "Folders") { actions.settings("Library") }
                                    app.library.refresh()
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

/** "Searching…" with its dots filling in one by one; the hidden ones keep their space, so nothing shifts. */
@Composable
private fun Searching(style: androidx.compose.ui.text.TextStyle) {
    val n by produceState(0) { while (true) { delay(350); value = (value + 1) % 4 } }
    val dots = androidx.compose.ui.text.buildAnnotatedString {
        repeat(3) { i -> this.withStyle(androidx.compose.ui.text.SpanStyle(color = if (i < n) style.color else Color.Transparent)) { append('.') } }
    }
    Text("Searching", style = style, maxLines = 1)
    Text(dots, style = style, maxLines = 1)
}

/** A message at the edge it is put on; it leaves on its own, or with its ✕. */
@Composable
private fun MessageBar(message: String?, undo: Pair<String, () -> Unit>?, modifier: Modifier, dismiss: () -> Unit) {
    var last by remember { mutableStateOf("") }
    var lastUndo by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    if (message != null) { last = message; lastUndo = undo }
    AnimatedVisibility(message != null, modifier,
        enter = EnterTransition.None, exit = ExitTransition.None) {
        Row(Modifier.padding(horizontal = EDGE, vertical = 12.dp).fillMaxWidth().background(P.lifted).border(0.5.dp, P.accent).padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(last, style = Type.body, modifier = Modifier.weight(1f).padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
            lastUndo?.let { (label, run) -> LinkText(label, Modifier.padding(start = 10.dp)) { dismiss(); run() } }
            IconBtn(Glyph.Close, "Dismiss", size = 48.dp, iconSize = 20.dp, onClick = dismiss)
        }
    }
}

/** A question with a few answers, each a button. */
@UnstableApi
@Composable
private fun AskPopup() {
    val a = LocalActions.current
    val (question, answers) = a.asking ?: return
    Popup({ a.asking = null }) {
        Text(question, style = Type.kicker)
        PopupButtons { answers.forEach { (label, run) -> LinkText(label) { a.asking = null; run() } } }
    }
}
