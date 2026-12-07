package app.playa.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material.icons.sharp.History
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.online.Online
import app.playa.online.Source
import app.playa.online.UrlResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The source is kept while the app runs; the words are cleared each time search opens. */
object SearchState {
    var source by mutableStateOf(Source.YT_MUSIC)
}

/**
 * Search. As you type, matches from your library show. Press Enter (search) to look online
 * (YouTube Music, YouTube, SoundCloud, Bandcamp). Tracks only. Recent searches show while the box is empty.
 */
@UnstableApi
@Composable
fun SearchScreen(ui: PlayerUi) {
    val a = LocalActions.current
    val settings = a.app.settings
    val offlineOnly by settings.offlineOnly.collectAsState()
    val history by settings.searchHistory.collectAsState()
    val lib by a.app.library.library.collectAsState()
    val s = SearchState
    var query by remember { mutableStateOf("") }
    /** The words last searched online; while the box still says this, online results show. */
    var submitted by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<Track>>(emptyList()) }
    var albums by remember { mutableStateOf<List<app.playa.online.OnlineAlbum>>(emptyList()) }
    val single by settings.searchPlaysSingle.collectAsState()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val box = remember { FocusRequester() }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { runCatching { box.requestFocus() } }

    fun run(q0: String = query) {
        val q = q0.trim(); if (q.isEmpty()) return
        query = q
        settings.rememberSearch(q)
        focus.clearFocus()
        if (offlineOnly) { err = "Offline only is on, so this searched your library only."; return }
        if (app.playa.importer.AppleMusicImport.linkIn(q) != null) { err = "That's an Apple Music playlist. Import it from Library, Playlists, Import, Apple Music playlist link."; return }
        submitted = q; busy = true; err = null; results = emptyList(); albums = emptyList()
        scope.launch {
            try {
                results = if (q.startsWith("http://") || q.startsWith("https://")) {
                    when (val r = withContext(Dispatchers.IO) { Online.openUrl(q) }) {
                        is UrlResult.Single -> listOf(r.track)
                        is UrlResult.List -> { err = "That's a playlist. Import it from Library, Playlists, Import."; emptyList() }
                    }
                } else {
                    // Tracks first, then albums one after the other (the extractor sets itself up on the
                    // first request, and two at once could trip over that). If albums fail, tracks still show.
                    val src = s.source
                    withContext(Dispatchers.IO) { Online.search(q, src) }.also { found ->
                        launch {
                            albums = withContext(Dispatchers.IO) {
                                runCatching { Online.searchAlbums(q, src) }.recoverCatching { Online.searchAlbums(q, src) }
                                    .onFailure { android.util.Log.w("Playa", "album search failed", it) }.getOrDefault(emptyList())
                            }.let { all ->
                                // Only albums that share a word with the search (YouTube Music pads the list with loose matches).
                                val words = q.lowercase().split(Regex("\\W+")).filter { it.length > 2 }
                                all.filter { al -> words.any { w -> w in (al.name + " " + al.artist).lowercase() } }.ifEmpty { all }
                            }.take(8)
                        }
                    }
                }
                if (results.isEmpty() && err == null) err = "Nothing found online."
            } catch (e: Exception) { err = Online.explain(e) }
            busy = false
        }
    }
    val online = submitted != null && submitted == query.trim()

    // Library matches are instant: titles, artists and albums of the music on the phone.
    val localAlbums = remember(query, lib.albums) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) emptyList() else lib.albums.filter { q in it.name.lowercase() || q in it.artist.lowercase() }
            .sortedWith(compareBy({ !it.name.lowercase().startsWith(q) }, { it.artist.lowercase() }, { it.year }))
    }
    val local = remember(query, lib.songs) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) emptyList()
        else lib.songs.filter { t -> listOfNotNull(t.title, t.artist, t.album).any { q in it.lowercase() } }
            .sortedWith(compareBy<Track> { !it.title.lowercase().startsWith(q) }.thenBy { it.title.lowercase() })
    }

    Column(Modifier.fillMaxSize()) {
        SearchBox(query, { query = it; err = null; if (it.isEmpty()) { results = emptyList(); submitted = null } },
            if (offlineOnly) "Search your library" else "Your library as you type; Enter searches online", Modifier.padding(horizontal = 18.dp).focusRequester(box), onSubmit = { run() })
        if (online) Switcher(Source.entries.map { it.label }, s.source.label, Modifier.padding(horizontal = 14.dp)) { l ->
            s.source = Source.entries.first { it.label == l }; run()
        }
        Rule()
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = P.accent, trackColor = P.hairline)
        err?.let { Text(it, style = Type.deck, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) }
        when {
            query.isEmpty() -> History(history, onPick = { query = it; run(it) }, onForget = { settings.forget(it) })
            online -> Results(albums.map { AlbumHit.Online(it) }, results, ui, RowPlace.Search, single, null)
            else -> Results(localAlbums.map { AlbumHit.Local(it) }, local, ui, RowPlace.Library, single,
                if (local.isEmpty() && localAlbums.isEmpty()) "Nothing in your library." + (if (offlineOnly) "" else " Press search to look online.")
                else "IN YOUR LIBRARY · ${local.size} tracks" + if (localAlbums.isNotEmpty()) " · ${localAlbums.size} albums" else "")
        }
    }
}

/** An album in search results: one on the phone, or one found online (its tracks load when opened). */
sealed interface AlbumHit {
    val key: String; val name: String; val artist: String; val count: Int; val art: Any?
    data class Local(val album: app.playa.data.Album) : AlbumHit {
        override val key get() = "al:${album.id}"; override val name get() = album.name; override val artist get() = album.artist
        override val count get() = album.tracks.size; override val art: Any? get() = album.artUri
    }
    data class Online(val album: app.playa.online.OnlineAlbum) : AlbumHit {
        override val key get() = "ol:${album.url}"; override val name get() = album.name; override val artist get() = album.artist
        override val count get() = album.count; override val art: Any? get() = album.art
    }
}

/**
 * Albums first (track count where others show runtime; tap to open the track list beneath, tap
 * again to close), then tracks. With [single], playing a track plays only that track.
 */
@UnstableApi
@Composable
private fun Results(albums: List<AlbumHit>, tracks: List<Track>, ui: PlayerUi, place: RowPlace, single: Boolean, heading: String?) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    var open by remember(albums) { mutableStateOf<String?>(null) }
    val loaded = remember(albums) { mutableStateMapOf<String, List<Track>>() }
    var loading by remember { mutableStateOf<String?>(null) }
    // Albums arrive after the tracks, above them: a list keeps its first visible row in place, so
    // they'd load out of sight. Jump up to them (they come within a few seconds of the tracks).
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(albums.isEmpty()) { if (albums.isNotEmpty()) state.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = state) {
        heading?.let { h -> item { Text(h, style = if (h.startsWith("IN")) Type.kicker.copy(color = P.graphite) else Type.deck, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) } }
        if (albums.isNotEmpty()) item { ListHeading("Albums") }
        albums.forEach { al ->
            item(key = al.key) {
                Row(Modifier.fillMaxWidth().tap {
                    open = if (open == al.key) null else al.key
                    if (open == al.key && al is AlbumHit.Online && al.key !in loaded) {
                        loading = al.key
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { Online.playlist(al.album.url, 200).tracks.map { it.copy(album = al.name) } } }
                                .onSuccess { loaded[al.key] = it }.onFailure { a.snack(Online.explain(it)) }
                            loading = null
                        }
                    }
                }.padding(start = 18.dp, end = 10.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(al.art, 46.dp)
                    Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp)) {
                        Text(al.name, style = Type.name.copy(color = if (open == al.key) P.accent else P.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(al.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(when { al.count < 0 -> ""; al.count == 1 -> "1 track"; else -> "${al.count} tracks" }, style = Type.meta)
                }
            }
            if (open == al.key) {
                val list = when (al) { is AlbumHit.Local -> al.album.tracks; is AlbumHit.Online -> loaded[al.key].orEmpty() }
                if (loading == al.key) item(key = al.key + ":loading") { LinearProgressIndicator(Modifier.fillMaxWidth().padding(start = 40.dp).height(2.dp), color = P.accent, trackColor = P.hairline) }
                itemsIndexed(list, key = { i, t -> "${al.key}:$i:${t.key}" }) { i, t ->
                    // An album's tracks play as the album from the one tapped.
                    Box {
                        TrackRow(t, list, i, ui.track?.key == t.key, place, number = if (al is AlbumHit.Local && t.trackNo > 0) "%02d".format(t.trackNo) else "%02d".format(i + 1),
                            sub = t.artist.takeIf { !it.equals(al.artist, true) })
                    }
                }
            }
        }
        if (tracks.isNotEmpty() && albums.isNotEmpty()) item { ListHeading("Tracks") }
        itemsIndexed(tracks, key = { i, t -> "t:$i:${t.key}" }) { i, t -> TrackRow(t, tracks, i, ui.track?.key == t.key, place, single = single) }
    }
}

/** Recent searches; tap one to search again, ✕ to forget it. */
@Composable
private fun History(items: List<String>, onPick: (String) -> Unit, onForget: (String) -> Unit) {
    if (items.isEmpty()) return
    LazyColumn(Modifier.fillMaxSize()) {
        item { Text("RECENT", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(start = 18.dp, top = 12.dp, bottom = 4.dp)) }
        items(items, key = { it }) { q ->
            Row(Modifier.fillMaxWidth().tap { onPick(q) }.padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Sharp.History, null, Modifier.size(18.dp), tint = P.graphite)
                Text(q, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 12.dp, top = 12.dp, bottom = 12.dp))
                Box(Modifier.size(40.dp).tap { onForget(q) }, contentAlignment = Alignment.Center) { Icon(Icons.Sharp.Close, "Forget", Modifier.size(16.dp), tint = P.hairline) }
            }
        }
    }
}

/** The search box: typewriter face, square border, and a ✕ inside on the right to clear it. */
@Composable
private fun SearchBox(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier, onSubmit: () -> Unit) {
    val style = Type.name.copy(fontSize = 16.sp, lineHeight = 21.sp)
    BasicTextField(
        value, { onChange(it.replace("\n", "")) }, modifier, textStyle = style, singleLine = true, cursorBrush = SolidColor(P.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
        decorationBox = { inner ->
            Row(Modifier.padding(vertical = 5.dp).fillMaxWidth().border(1.dp, P.graphite).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).padding(vertical = 9.dp)) {
                    if (value.isEmpty()) Text(hint, style = style.copy(color = P.graphite), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
                if (value.isNotEmpty()) Box(Modifier.size(38.dp).tap { onChange("") }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Sharp.Close, "Clear", Modifier.size(18.dp), tint = P.graphite)
                } else Spacer(Modifier.height(38.dp))
            }
        },
    )
}
