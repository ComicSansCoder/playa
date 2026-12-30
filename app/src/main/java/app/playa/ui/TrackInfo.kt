package app.playa.ui

import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.PlayaApp
import app.playa.data.Names
import app.playa.data.Owned
import app.playa.data.Track
import app.playa.discover.Release
import app.playa.online.Online
import app.playa.tagger.MusicBrainz
import app.playa.tagger.ReleaseTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** What MusicBrainz knows about one recording: when it first came out, what it's on, its genres, and the album's tracklist. */
data class RecordingInfo(
    val firstDate: String, val genres: List<String>, val appearsOn: List<Release>,
    /** The album it's from (the one named, else the earliest), and that release's tracks. */
    val album: Release?, val albumTracks: List<ReleaseTrack>,
)

/**
 * Looks a track up on MusicBrainz: by the recording id in the file's tags when there is one,
 * else by title and artist (a close match only). Two questions at most, kept for the session.
 */
object TrackLookup {
    private val kept = ConcurrentHashMap<String, RecordingInfo>()
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun q(s: String) = "\"" + s.replace("\\", "").replace("\"", "") + "\""

    suspend fun find(app: PlayaApp, t: Track, artist: String, title: String): RecordingInfo? {
        kept[t.key]?.let { return it }
        val mb = app.musicBrainz
        val id = if (t.isOnline) null else withContext(Dispatchers.IO) { runCatching { app.tagWriter.read(Uri.parse(t.uri)).tags.mbRecordingId }.getOrNull() }
        val rec: JSONObject = if (id != null) mb.json("recording/$id?inc=releases+release-groups+genres+artist-credits+media&fmt=json")
        else {
            val hits = mb.json("recording?query=${enc("recording:${q(title)} AND artist:${q(artist)}")}&limit=8&fmt=json").optJSONArray("recordings") ?: return null
            (0 until hits.length()).map { hits.getJSONObject(it) }.filter { r ->
                r.optInt("score") >= 85 && MusicBrainz.similarity(r.optString("title"), title) >= 0.8 &&
                    (t.durationMs <= 0 || r.optLong("length") <= 0 || kotlin.math.abs(r.optLong("length") - t.durationMs) < 15_000)
            }.maxByOrNull { it.optJSONArray("releases")?.length() ?: 0 } ?: return null
        }
        val rels = rec.optJSONArray("releases")
        val list = (0 until (rels?.length() ?: 0)).map { rels!!.getJSONObject(it) }
        val groups = list.mapNotNull { r -> r.optJSONObject("release-group")?.let { g -> r to g } }
        val appears = groups.distinctBy { it.second.optString("id") }.map { (r, g) ->
            Release(g.optString("id"), g.optString("title").ifBlank { r.optString("title") }, artist,
                g.optString("primary-type").ifBlank { "Release" }, r.optString("date"),
                art = "https://coverartarchive.org/release-group/${g.optString("id")}/front-250")
        }.sortedBy { it.date.ifBlank { "9999" } }
        // The album named on the track, else the earliest album, else the earliest release.
        val named = t.album?.takeIf { it.isNotBlank() }?.let { n -> list.firstOrNull { MusicBrainz.similarity(it.optString("title"), n) >= 0.85 } }
        val pick = named ?: list.filter { it.optJSONObject("release-group")?.optString("primary-type") == "Album" }.minByOrNull { it.optString("date").ifBlank { "9999" } }
            ?: list.minByOrNull { it.optString("date").ifBlank { "9999" } }
        val album = pick?.let { p -> appears.firstOrNull { it.id == p.optJSONObject("release-group")?.optString("id") } }
        val tracks = pick?.let { runCatching { mb.releaseTracks(it.optString("id")) }.getOrNull() }.orEmpty()
        val genres = (rec.optJSONArray("genres") ?: org.json.JSONArray()).let { g -> (0 until g.length()).mapNotNull { g.optJSONObject(it)?.optString("name") } }
        return RecordingInfo(rec.optString("first-release-date").ifBlank { appears.firstOrNull()?.date.orEmpty() }, genres, appears, album, tracks)
            .also { kept[t.key] = it }
    }
}

/**
 * One track: what it is (length, file or site, when you heard it), and its album with its songs. For a
 * file with an album all of that comes from the files; MusicBrainz is asked only on "More". A
 * stream, or a file that doesn't say what it's from, is looked up there at once.
 */
@UnstableApi
@Composable
fun TrackInfoPage(t: Track, ui: PlayerUi) {
    val a = LocalActions.current
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    val lib by a.app.library.library.collectAsStateWithLifecycle()
    val (artist, title) = Names.shown(t)
    val local = a.localOf(t)
    var info by remember(t.key) { mutableStateOf<RecordingInfo?>(null) }
    val album = lib.albums.firstOrNull { !local.isOnline && it.id == local.albumId }
    // The files answer for themselves; asked further only by hand.
    var ask by remember(t.key) { mutableStateOf(album == null) }
    var looking by remember(t.key) { mutableStateOf(!offline && album == null) }
    var failed by remember(t.key) { mutableStateOf<String?>(null) }
    var tries by remember(t.key) { mutableIntStateOf(0) }
    LaunchedEffect(t.key, offline, tries, ask) {
        if (offline || !ask) { looking = false; return@LaunchedEffect }
        looking = true; failed = null
        runCatching { TrackLookup.find(a.app, local, artist, title) }.onSuccess { info = it; if (it == null) failed = "MusicBrainz doesn't know this song by its title and artist." }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; failed = Online.explain(it) }
        looking = false
    }
    val heard by produceState(emptyList<Long>(), t.key) { value = (a.dao.playTimes(t.key) + if (local.key != t.key) a.dao.playTimes(local.key) else emptyList()).sorted() }
    val facts by produceState(emptyList<Pair<String, String>>(), local.key) { value = withContext(Dispatchers.IO) { factsOf(a.app, local) } }
    // Songs of the album you have: matched by title among the artist's files.
    val mine = remember(lib.songs, artist) { lib.songs.filter { Owned.norm(it.artist).contains(Owned.norm(artist)) || Owned.norm(artist).contains(Owned.norm(it.artist)) } }
    // "&" and "and" are the same word; a close title is the same song.
    fun same(x: String, y: String) = MusicBrainz.similarity(x.replace("&", "and"), y.replace("&", "and")) >= 0.85
    fun fileFor(title: String) = mine.firstOrNull { same(it.title, title) }
    val dates = remember { java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy") }
    fun day(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate().format(dates)

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        item {
            Column(Modifier.padding(horizontal = EDGE, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Artwork(t.artUri, 110.dp)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(title, style = Type.nameBig, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        Text(artist, style = Type.name.copy(color = P.accent), maxLines = 2, modifier = Modifier.tap { a.nav.push(Route.ArtistPage(artist)) })
                        (t.album ?: local.album)?.let { al -> Text(al, style = Type.nameSmall, maxLines = 2,
                            modifier = Modifier.tap { if (lib.albums.any { it.id == local.albumId }) a.nav.push(Route.AlbumPage(local.albumId)) }) }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PlayAllButton(listOf(t))
                    Spacer(Modifier.weight(1f))
                    Mark(!local.isOnline, a.starKey(t), canStar = true) { a.toggleStar(t) }
                    ContextDots({ songMenu(a, t, info = false) }, Modifier.offset(x = EDGE))
                }
                Spacer(Modifier.height(6.dp))
                facts.forEach { (k, v) -> InfoRow(k, v) }
                InfoRow("Heard", when (heard.size) { 0 -> "not yet"; 1 -> "once, ${day(heard[0])}"; else -> "${heard.size} times · first ${day(heard.first())} · last ${day(heard.last())}" })
                info?.let { i ->
                    if (i.firstDate.isNotBlank()) InfoRow("First out", shortDate(i.firstDate))
                    if (i.genres.isNotEmpty() && facts.none { it.first == "Genre" }) InfoRow("Genre", i.genres.take(4).joinToString(", "))
                }
            }
            Rule()
        }
        album?.let { al ->
            val songs = oneOfEach(al.tracks, a.stars)
            item { ListHeading("Album") }
            item { GroupRow(Pick("al:${al.id}", al.name, { al.tracks }, starKey = "al:${al.id}"), al.name, albumLine(al, songs), al.artUri) { a.nav.push(Route.AlbumPage(al.id)) } }
            itemsIndexed(songs, key = { n, x -> "al:$n:${x.key}" }) { n, x -> TrackRow(x, songs, n, ui.track?.key == x.key, sub = featuring(x.artist, al.artist), number = (if (x.trackNo > 0) "%02d".format(x.trackNo) else "–").let { no -> if (x.discNo > 0 && songs.any { it.discNo != x.discNo }) "${x.discNo}-$no" else no }) }
            if (!ask) item { Empty("MusicBrainz may know when it first came out, and what else it's on.", "More") { if (offline) a.offline { ask = true } else ask = true } }
        }
        if (offline && ask) item { Empty("Its release and genres need a connection, and Playa is in offline mode.", "Online") { a.goOnline() } }
        if (looking) item { Loading("Looking it up on MusicBrainz", Modifier.padding(horizontal = EDGE)) }
        if (!looking && info == null) failed?.let { f -> item { Empty(f, "Retry") { tries++ } } }
        info?.let { i ->
            i.album?.takeIf { album == null }?.let { al ->
                item {
                    ListHeading("Album · ${al.title}" + (al.date.take(4).takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""))
                    Row(Modifier.fillMaxWidth().tap { a.nav.push(Route.ReleasePage(al)) }.padding(horizontal = EDGE, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Artwork(al.art, 72.dp)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(listOfNotNull(kindOf(al.type), songs(i.albumTracks.size), span(i.albumTracks.sumOf { it.lengthMs })).joinToString(" · "), style = Type.meta, maxLines = 1)
                            val have = i.albumTracks.count { fileFor(it.tags.title) != null }
                            Text(if (have == 0) "None of it in your library" else "$have of ${i.albumTracks.size} in your library", style = Type.meta)
                        }
                        IconBtn(Glyph.Download, "Download the album", Modifier.offset(x = 10.dp), tint = P.graphite) { a.download(al) }
                    }
                }
                itemsIndexed(i.albumTracks, key = { n, _ -> "at:$n" }) { _, rt ->
                    val file = fileFor(rt.tags.title)
                    val thisOne = same(rt.tags.title, title)
                    Row(Modifier.fillMaxWidth().then(if (file != null) Modifier.tap { a.play(listOf(file), 0) } else Modifier)
                        .padding(horizontal = EDGE, vertical = 7.dp).alpha(if (file != null || thisOne) 1f else 0.55f), verticalAlignment = Alignment.CenterVertically) {
                        Text("%02d".format(rt.tags.track ?: 0), style = Type.meta, modifier = Modifier.width(34.dp))
                        Text(rt.tags.title, style = Type.name.copy(color = if (thisOne) P.accent else P.ink), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(if (file != null) "◆" else "", style = Type.nameSmall, modifier = Modifier.padding(horizontal = 8.dp))
                        Text(if (rt.lengthMs > 0) fmt(rt.lengthMs) else "", style = Type.nameSmall)
                    }
                }
            }
            val others = i.appearsOn.filter { r -> if (album != null) MusicBrainz.similarity(r.title, album.name) < 0.85 else r.id != i.album?.id }
            if (others.isNotEmpty()) {
                item { ListHeading("Also on · ${others.size}") }
                itemsIndexed(others, key = { n, r -> "r:$n:${r.id}" }) { _, r -> ReleaseRow(r, showArtist = false) }
            }
        }
        item { Spacer(Modifier.height(30.dp)) }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(label, style = Type.meta, modifier = Modifier.width(92.dp))
        Text(value, style = Type.meta.copy(color = P.ink))
    }
}

/** Length, and for a file its format, quality, size and folder; for a stream its site and channel. */
private fun factsOf(app: PlayaApp, t: Track): List<Pair<String, String>> = buildList {
    if (t.durationMs > 0) add("Length" to fmt(t.durationMs))
    if (t.isOnline) {
        val host = runCatching { Uri.parse(t.uri).host?.removePrefix("www.") }.getOrNull()
        host?.let { add("From" to it) }
        if (t.artist.isNotBlank()) add("Channel" to t.artist)
        Online.views[t.key]?.let { add("Plays" to "%,d on the site".format(it)) }
        return@buildList
    }
    val u = Uri.parse(t.uri)
    val name = runCatching { DocumentsContract.getDocumentId(u).substringAfterLast('/') }.getOrNull()
    runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(app, u)
            val mime = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.substringAfter('/')?.uppercase()
            val kbps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.div(1000)
            val hz = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toLongOrNull()
            val bits = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull()
            add("Format" to listOfNotNull(name?.substringAfterLast('.', "")?.uppercase()?.ifBlank { null } ?: mime, bits?.let { "$it-bit" },
                hz?.let { "%.1f kHz".format(it / 1000.0) }, kbps?.let { "$it kbps" }).joinToString(" · "))
        } finally { r.release() }
    }
    runCatching {
        app.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) add("Size" to "%.1f MB".format(c.getLong(0) / 1_048_576.0))
        }
    }
    runCatching { app.tagWriter.read(u).tags }.getOrNull()?.let { g ->
        if (g.date.isNotBlank()) add("Out" to shortDate(g.date))
        if (g.genre.isNotBlank()) add("Genre" to g.genre)
    }
    name?.let { add("File" to it) }
    t.folder?.let { add("Folder" to it) }
}
