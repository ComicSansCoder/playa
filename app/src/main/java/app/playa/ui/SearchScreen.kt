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
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

/**
 * The source is kept while the app runs. The words and results are cleared each time search
 * opens, and kept while something opened from them is on top (so Back returns to them).
 */
object SearchState {
    var source by mutableStateOf(Source.YT_MUSIC)
    /** Set from Settings the first time Search opens. */
    var sourceChosen = false
    /** Search for [query] as soon as Search opens (another app asked). */
    var asked = false
    var query by mutableStateOf("")
    /** The words last searched online; while the box still says this, online results show. */
    var submitted by mutableStateOf<String?>(null)
    var results by mutableStateOf<List<Track>>(emptyList())
    var albums by mutableStateOf<List<app.playa.online.OnlineAlbum>>(emptyList())
    var err by mutableStateOf<String?>(null)
    /** Looking online (the title says "Searching…"): a search, or an album's tracks. */
    var busy by mutableStateOf(false)
    var albumLoading by mutableStateOf(false)
    /** The search under way; a new one replaces it, so a slow answer can't overwrite a newer one. */
    var job: kotlinx.coroutines.Job? = null
    fun reset() { job?.cancel(); job = null; busy = false; albumLoading = false; query = ""; submitted = null; results = emptyList(); albums = emptyList(); err = null }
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
    val offlineOnly by settings.offlineOnly.collectAsStateWithLifecycle()
    val history by settings.searchHistory.collectAsStateWithLifecycle()
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    // The library's songs: files, and saved streams when Settings list them in the library.
    val songs by a.app.songs.collectAsStateWithLifecycle()
    val s = SearchState
    var query by s::query
    var submitted by s::submitted
    var results by s::results
    var albums by s::albums
    val single by settings.searchPlaysSingle.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val box = remember { FocusRequester() }
    var busy by s::busy
    var err by s::err
    if (!s.sourceChosen) { s.sourceChosen = true; s.source = Source.entries.firstOrNull { it.label == settings.searchSource.value } ?: Source.YT_MUSIC }
    // The keyboard comes up for a new search, not when coming back to results.
    LaunchedEffect(Unit) { if (query.isEmpty()) runCatching { box.requestFocus() } }

    fun run(q0: String = query) {
        val q = q0.trim(); if (q.isEmpty()) return
        query = q
        settings.rememberSearch(q)
        focus.clearFocus()
        if (offlineOnly) { err = "Offline only: library results only."; return }
        if (app.playa.importer.AppleMusicImport.linkIn(q) != null) { err = "A playlist: import it in Settings, Playlists."; return }
        s.job?.cancel()
        submitted = q; busy = true; err = null; results = emptyList(); albums = emptyList()
        // The app's scope, not this screen's: the answer is kept if the screen is left and come back to.
        s.job = a.app.scope.launch {
            try {
                results = if (q.startsWith("http://") || q.startsWith("https://")) {
                    when (val r = withContext(Dispatchers.IO) { Online.openUrl(q) }) {
                        is UrlResult.Single -> listOf(r.track)
                        is UrlResult.List -> { err = "A playlist: import it in Settings, Playlists."; emptyList() }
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
                            }.distinctBy { it.url }.take(8)
                        }
                    }
                }
                if (results.isEmpty() && err == null) err = "Nothing found."
                busy = false
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { err = Online.explain(e); busy = false }
        }
    }
    LaunchedEffect(s.asked) { if (s.asked) { s.asked = false; run() } }
    val online = submitted != null && submitted == query.trim()

    // Library matches are instant: titles, artists and albums of the music on the phone.
    val localAlbums = remember(query, lib.albums) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) emptyList() else lib.albums.filter { q in it.name.lowercase() || q in it.artist.lowercase() }
            .sortedWith(compareBy({ !it.name.lowercase().startsWith(q) }, { it.artist.lowercase() }, { it.year }))
    }
    val local = remember(query, songs, localAlbums) {
        val q = query.trim().lowercase()
        // Tracks of an album already listed above aren't repeated: the album opens to them.
        val shown = localAlbums.mapTo(HashSet()) { it.id }
        fun hit(t: Track) = listOfNotNull(t.title, t.artist, t.album).any { q in it.lowercase() }
        val order = compareBy<Track> { !it.title.lowercase().startsWith(q) }.thenBy { it.title.lowercase() }
        if (q.isEmpty()) emptyList()
        // Files first, then saved streams (only there if the library includes them).
        else songs.filter { t -> (t.isOnline || t.albumId !in shown) && hit(t) }.sortedWith(compareBy<Track> { it.isOnline }.then(order))
    }

    // Artists by that name: yours, and (searching online) whoever the results are by. Tap one for
    // their page: what you have, and the rest of their releases to stream or download.
    val artists = remember(query, lib.albums, songs, online, results, albums) {
        val q = query.trim().lowercase()
        if (q.length < 2) emptyList() else {
            val have = LinkedHashMap<String, String>()
            (lib.albums.asSequence().map { it.artist } + songs.asSequence().map { it.artist.replace(TOPIC, "") })
                .filter { q in it.lowercase() && it != "Unknown artist" }.forEach { have.putIfAbsent(it.trim().lowercase(), it.trim()) }
            val found = if (!online) emptyList() else (albums.map { it.artist } + results.map { it.artist.replace(TOPIC, "") })
                .map { it.trim() }.filter { app.playa.tagger.MusicBrainz.similarity(it, q) >= 0.85 }
            (have.values.sortedWith(compareBy({ it.lowercase() != q }, { !it.lowercase().startsWith(q) }, { it.length })) + found)
                .distinctBy { it.lowercase() }.take(if (online) 3 else 5).map { n ->
                    val k = n.lowercase()
                    ArtistHit(n, lib.albums.count { it.artist.lowercase() == k }, songs.count { it.artist.replace(TOPIC, "").trim().lowercase() == k })
                }
        }
    }

    Column(Modifier.fillMaxSize()) {
        SearchBox(query, { query = it; err = null; if (it.isEmpty()) { s.job?.cancel(); busy = false; results = emptyList(); albums = emptyList(); submitted = null } },
            if (offlineOnly) "Library" else "Library, or Enter for online", Modifier.padding(horizontal = 18.dp).focusRequester(box), onSubmit = { run() })
        if (online) Switcher(Source.entries.map { it.label }, s.source.label, Modifier.padding(horizontal = 14.dp)) { l ->
            s.source = Source.entries.first { it.label == l }; run()
        }
        Rule()
        err?.let { Text(it, style = Type.deck, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) }
        when {
            query.isEmpty() -> History(history, onPick = { query = it; run(it) }, onForget = { settings.forget(it) })
            online -> Results(artists, albums.map { AlbumHit.Online(it) }, results.distinctBy { it.key }, ui, RowPlace.Search, single, null)
            else -> Results(artists, localAlbums.map { AlbumHit.Local(it) }, local, ui, RowPlace.Library, single,
                if (local.isEmpty() && localAlbums.isEmpty() && artists.isEmpty()) "Nothing in your library."
                else null)
        }
    }
}

/** YouTube's automatic channels are "Name - Topic". */
private val TOPIC = Regex("(?i)\\s*-\\s*topic$")

/** An artist in search results, and how much of theirs is in the library. */
data class ArtistHit(val name: String, val albums: Int, val tracks: Int)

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
private fun Results(artists: List<ArtistHit>, albums: List<AlbumHit>, tracks: List<Track>, ui: PlayerUi, place: RowPlace, single: Boolean, heading: String?) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    var open by androidx.compose.runtime.saveable.rememberSaveable(albums.map { it.key }) { mutableStateOf<String?>(null) }
    val loaded = remember(albums) { mutableStateMapOf<String, List<Track>>() }
    var loading by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(loading) { SearchState.albumLoading = loading != null }
    // Albums arrive after the tracks, above them: a list keeps its first visible row in place, so
    // they'd load out of sight. Jump up to them once, when they first arrive (not when coming back).
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    var jumped by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(albums.isNotEmpty()) }
    LaunchedEffect(albums.isEmpty()) { if (albums.isEmpty()) jumped = false else if (!jumped) { jumped = true; state.scrollToItem(0) } }

    /** An album's tracks: at hand for one on the phone, looked up for one online. */
    fun tracksOf(al: AlbumHit, then: (List<Track>) -> Unit) {
        when (al) {
            is AlbumHit.Local -> then(al.album.tracks)
            is AlbumHit.Online -> loaded[al.key]?.let(then) ?: run {
                loading = al.key
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { Online.playlist(al.album.url, 200).tracks.map { it.copy(album = al.name) } } }
                        .onSuccess { loaded[al.key] = it; then(it) }.onFailure { a.snack(Online.explain(it)) }
                    loading = null
                }
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize().snakeRail(state), state = state) {
        heading?.let { h -> item { Text(h, style = Type.deck, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) } }
        if (artists.isNotEmpty()) {
            item { ListHeading("Artists") }
            items(artists, key = { "ar:" + it.name.lowercase() }) { h ->
                Row(Modifier.fillMaxWidth().tap { a.nav.push(Route.ArtistPage(h.name)) }.padding(start = 18.dp, end = 18.dp, top = 11.dp, bottom = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(h.name, style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    val n = listOfNotNull(
                        when (h.albums) { 0 -> null; 1 -> "1 album"; else -> "${h.albums} albums" },
                        when (h.tracks) { 0 -> null; 1 -> "1 track"; else -> "${h.tracks} tracks" })
                    Text((if (n.isEmpty()) "not in your library" else n.joinToString(" · ")) + "  ›", style = Type.meta, modifier = Modifier.padding(start = 10.dp))
                }
            }
        }
        if (albums.isNotEmpty()) item { ListHeading("Albums") }
        albums.forEach { al ->
            item(key = al.key) {
                // Swipe adds the album to the queue (short: next, long: at the end); the cover plays it;
                // the name opens its tracks beneath.
                SwipeRow(listOf(
                    SwipeAction("Play next") { tracksOf(al) { a.playNext(it, al is AlbumHit.Online) } },
                    SwipeAction("Add to queue") { tracksOf(al) { a.enqueue(it, al is AlbumHit.Online) } },
                ), null) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.tap { tracksOf(al) { if (it.isNotEmpty()) a.play(it, 0, al is AlbumHit.Online) } }) { Artwork(al.art, 46.dp) }
                    Row(Modifier.weight(1f).tap {
                        open = if (open == al.key) null else al.key
                        if (open == al.key) tracksOf(al) {}
                    }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp)) {
                            Text(al.name, style = Type.name.copy(color = if (open == al.key) P.accent else P.ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(al.artist, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(if (al.count > 0) "${al.count}" else "", style = Type.meta)
                    }
                }
                }
            }
            if (open == al.key) {
                val list = when (al) { is AlbumHit.Local -> al.album.tracks; is AlbumHit.Online -> loaded[al.key].orEmpty() }
                itemsIndexed(list, key = { i, t -> "${al.key}:$i:${t.key}" }) { i, t ->
                    // An album's tracks play as the album from the one tapped.
                    Box {
                        TrackRow(t, list, i, ui.track?.key == t.key, place, number = if (al is AlbumHit.Local && t.trackNo > 0) "%02d".format(t.trackNo) else "%02d".format(i + 1),
                            sub = featuring(t.artist, al.artist))
                    }
                }
            }
        }
        if (tracks.isNotEmpty() && (albums.isNotEmpty() || artists.isNotEmpty())) item { ListHeading("Tracks") }
        itemsIndexed(tracks, key = { i, t -> "t:$i:${t.key}" }) { i, t -> TrackRow(t, tracks, i, ui.track?.key == t.key, place, single = single) }
    }
}

/** Recent searches; tap one to search again, ✕ to forget it. */
@Composable
private fun History(items: List<String>, onPick: (String) -> Unit, onForget: (String) -> Unit) {
    if (items.isEmpty()) return
    LazyColumn(Modifier.fillMaxSize()) {
        item { Text("RECENT", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(start = 18.dp, top = 12.dp, bottom = 4.dp)) }
        items(items.distinct(), key = { it }) { q ->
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
    val style = Type.list.copy(fontSize = 16.sp, lineHeight = 21.sp)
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
