package app.playa.ui

import app.playa.online.Online
import android.app.Activity
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.tagger.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.math.abs

private class FileRow(val track: Track, val info: FileInfo) {
    var tags by mutableStateOf(info.tags)
    var include by mutableStateOf(true)
    var confidence by mutableFloatStateOf(1f)
    var result by mutableStateOf<String?>(null)
    var failed by mutableStateOf(false)
}

@UnstableApi
@Composable
fun TaggerScreen(tracks: List<Track>) {
    val a = LocalActions.current
    val app = a.app
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val offline by app.settings.offlineOnly.collectAsStateWithLifecycle()
    val script by app.settings.namingScript.collectAsStateWithLifecycle()
    val folder by app.settings.libraryFolder.collectAsStateWithLifecycle()
    val albumMode = tracks.size > 1

    var rows by remember { mutableStateOf<List<FileRow>?>(null) }
    var busy by remember { mutableStateOf<String?>("Reading files") }
    var err by remember { mutableStateOf<String?>(null) }
    var recMatches by remember { mutableStateOf<List<RecordingMatch>>(emptyList()) }
    var relMatches by remember { mutableStateOf<List<ReleaseMatch>>(emptyList()) }
    var chosen by remember { mutableStateOf<String?>(null) }
    /** Tracks on the chosen release (0: none chosen). */
    var releaseTotal by remember { mutableIntStateOf(0) }
    var writeCover by remember { mutableStateOf(true) }
    var rename by remember { mutableStateOf(true) }
    var finished by remember { mutableStateOf(false) }
    var qTitle by remember { mutableStateOf("") }
    var qArtist by remember { mutableStateOf("") }
    var qAlbum by remember { mutableStateOf("") }

    var looking by remember { mutableStateOf<Job?>(null) }
    fun search() {
        val r = rows ?: return
        looking?.cancel()
        err = null; busy = "Searching MusicBrainz"; chosen = null; releaseTotal = 0
        looking = scope.launch {
            try {
                if (albumMode) relMatches = app.musicBrainz.searchReleases(qAlbum, qArtist, r.size)
                else recMatches = app.musicBrainz.searchRecordings(qTitle, qArtist, qAlbum).sortedWith(
                    // The album named in the search first, then the best score, then the original release.
                    compareByDescending<RecordingMatch> { if (qAlbum.isBlank()) 0.0 else Math.round(MusicBrainz.similarity(qAlbum, it.tags.album) * 5) / 5.0 }
                        .thenByDescending { it.score }.thenBy { it.tags.date.ifBlank { "9999" } })
                if (relMatches.isEmpty() && recMatches.isEmpty()) err = "No matches. Try fewer or different words."
                // The likeliest match is got ready while the list is read: its tracks and its cover
                // are then there when it's tapped, and when it's saved.
                if (writeCover) (recMatches.firstOrNull()?.tags ?: relMatches.firstOrNull()?.let(::coverOf))?.let(app.musicBrainz::prepareCover)
                relMatches.firstOrNull()?.let { m -> scope.launch { runCatching { app.musicBrainz.releaseTracks(m.id) } } }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { err = Online.explain(e) }
            busy = null
        }
    }

    LaunchedEffect(Unit) {
        // A file that's gone, or can't be read, is left out; the others can still be tagged.
        val loaded = withContext(Dispatchers.IO) {
            val gate = Semaphore(4)
            tracks.map { t -> async { gate.withPermit { runCatching { FileRow(t, app.tagWriter.read(Uri.parse(t.uri))) }.getOrNull() } } }.awaitAll().filterNotNull()
        }
        if (loaded.size < tracks.size) err = if (loaded.isEmpty()) "${if (tracks.size == 1) "This file" else "These files"} couldn't be opened: moved or deleted, most likely. The library is read again when you go back." else "${tracks.size - loaded.size} of ${tracks.size} files couldn't be read"
        if (loaded.isEmpty()) { busy = null; return@LaunchedEffect }
        rows = loaded
        val first = loaded.first().info.tags
        qTitle = first.title
        qArtist = (first.albumArtist.ifBlank { first.artist }).ifBlank { tracks.first().artist.takeUnless { it == "Unknown artist" } ?: "" }
        // Never guess the album from the folder name (downloads sit in a folder called "Playa").
        qAlbum = first.album.ifBlank { tracks.first().album ?: "" }.takeUnless { it == tracks.first().folder?.substringAfterLast('/') } ?: ""
        busy = null
        if (!offline && (qTitle.isNotBlank() || qAlbum.isNotBlank())) search()
    }

    fun pickRelease(m: ReleaseMatch) {
        val r = rows ?: return
        looking?.cancel()
        releaseTotal = 0
        chosen = m.id; busy = "Loading tracklist"; err = null
        if (writeCover) app.musicBrainz.prepareCover(coverOf(m))
        looking = scope.launch {
            try {
                val rel = app.musicBrainz.releaseTracks(m.id)
                releaseTotal = rel.size
                val pairs = r.indices.flatMap { f -> rel.indices.map { t -> Triple(f, t, score(r[f], rel[t])) } }.sortedByDescending { it.third }
                val usedF = mutableSetOf<Int>(); val usedT = mutableSetOf<Int>()
                r.forEach { it.include = false; it.confidence = 0f; it.tags = it.info.tags }
                for ((f, t, s) in pairs) {
                    if (f in usedF || t in usedT) continue
                    usedF += f; usedT += t
                    r[f].tags = rel[t].tags; r[f].confidence = s; r[f].include = s >= 0.5f
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { err = Online.explain(e) }
            busy = null
        }
    }

    fun write() {
        val todo = rows.orEmpty().filter { it.include }
        val covers = writeCover && !offline; val by = if (rename) script else null
        looking?.cancel(); busy = null
        // The list of files shows at once, each ticked as it's done; leaving the page doesn't stop it.
        finished = true
        app.scope.launch {
            val gate = Semaphore(4)
            todo.map { row -> launch {
                gate.withPermit {
                    try {
                        // Nearly always here already; a slow archive doesn't hold the tags up for long.
                        val cover = if (covers && row.tags.mbReleaseId != null) withTimeoutOrNull(15_000) { app.musicBrainz.cover(row.tags) } else null
                        val out = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            app.tagWriter.write(Uri.parse(row.track.uri), row.tags, cover, by, folder).also { w ->
                                // A renamed or moved file has a new address: playlists and history follow it.
                                w.moved?.let { n -> app.db.dao().rekey(row.track.key, row.track.copy(key = "local:$n", uri = n.toString(), artUri = n.toString())) }
                            }
                        }
                        app.fileChanged(row.track.uri, (out.moved ?: row.track.uri).toString())
                        row.failed = false
                        row.result = out.path + if (covers && row.tags.mbReleaseId != null && cover == null) " · no cover found" else ""
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: Exception) { row.failed = true; row.result = e.message ?: e.toString() }
                }
            } }
        }
    }
    // Folder access already lets Playa change these files; saving is still only on this button.
    fun save() { if (rows.orEmpty().any { it.include }) write() }

    val r = rows
    // "Tagging 24/25 tracks from …": the album's length from the chosen release, or from the tags themselves.
    fun albumLine(on: List<FileRow>) = taggingLine(on.firstOrNull()?.tags?.album.orEmpty(), on.size, if (releaseTotal > 0) releaseTotal else tracksOn(on.map { it.tags }).takeIf { it >= on.size } ?: 0)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = EDGE, vertical = 8.dp)) {
        item {
            Text(if (albumMode) "Tag ${tracks.size} files as one album" else tracks.first().title, style = if (albumMode) Type.headline else Type.nameBig)
            if (offline) { Text("Matches from MusicBrainz need a connection; you can still edit by hand.", style = Type.meta); LinkText("Online") { a.goOnline { search() } } }
        }
        busy?.let { item { Loading(it) } }
        err?.let { item { Text(it, style = Type.deck.copy(color = P.accent)); if (rows == null) LinkText("Library") { app.library.refresh(); a.section("Library") } else if (!offline) LinkText("Retry") { search() } } }
        if (r == null) return@LazyColumn

        if (finished) {
            val mine = r.filter { it.include }
            val left = mine.count { it.result == null }
            item {
                Kicker(if (left > 0) "Saving" else "Done")
                if (albumMode) Text(albumLine(mine).let { if (left > 0) it else it.replaceFirst("Tagging", "Tagged") } + if (left in 1 until mine.size) " · ${mine.size - left} done" else "", style = Type.body)
            }
            items(mine) { row ->
                if (row.result == null) Loading(row.tags.title)
                else Column(Modifier.padding(vertical = 6.dp)) {
                    Text((if (row.failed) "✗ " else "✓ ") + row.tags.title, style = Type.name.copy(color = if (row.failed) P.accent else P.ink))
                    Text(row.result ?: "", style = Type.nameSmall)
                }
            }
            item { LinkText("Close") { a.nav.pop() } }
            return@LazyColumn
        }

        if (!offline) item {
            Kicker("Search MusicBrainz")
            if (!albumMode) Field(qTitle, { qTitle = it }, "Title")
            Field(qArtist, { qArtist = it }, "Artist")
            Field(qAlbum, { qAlbum = it }, "Album", onSubmit = ::search)
            LinkText("Search") { search() }
        }
        if (albumMode && relMatches.isNotEmpty()) {
            item { Kicker("Releases") }
            itemsIndexed(relMatches.take(12), key = { n, m -> "$n:" + m.id }) { _, m ->
                MatchRow(chosen == m.id, m.score, "${m.title} — ${m.artist}",
                    listOf(m.date, m.country, m.format, "${m.trackCount} tracks").filter { it.isNotBlank() }.joinToString("  ")) { pickRelease(m) }
            }
        }
        if (!albumMode && recMatches.isNotEmpty()) {
            item { Kicker("Matches") }
            items(recMatches.take(15)) { m ->
                MatchRow(chosen == m.tags.mbRecordingId + m.tags.mbReleaseId, m.score, "${m.tags.title} — ${m.tags.artist}",
                    listOfNotNull(m.releaseInfo, fmt(m.lengthMs).takeIf { m.lengthMs > 0 }).joinToString("  ")) {
                    val row = r.first(); chosen = m.tags.mbRecordingId + m.tags.mbReleaseId
                    row.tags = m.tags.copy(genre = row.tags.genre); row.include = true
                    if (writeCover) app.musicBrainz.prepareCover(m.tags)
                }
            }
        }

        item { Kicker("Will write") }
        if (albumMode) {
            item { Text(albumLine(r.filter { it.include }), style = Type.body.copy(color = P.accent)) }
            item { AlbumFields(r) }
            items(r) { row ->
                Row(Modifier.fillMaxWidth().tap { row.include = !row.include }, verticalAlignment = Alignment.CenterVertically) {
                    Check(row.include) { row.include = it }
                    Column(Modifier.weight(1f)) {
                        Text("${row.tags.track?.let { "%02d ".format(it) } ?: ""}${row.tags.title}", style = Type.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(row.info.displayName + if (row.confidence < 0.5f) "  weak match" else "", style = Type.nameSmall.copy(color = if (row.confidence < 0.5f) P.accent else P.graphite),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else item { SingleFields(r.first()) }

        item {
            val first = r.firstOrNull { it.include } ?: r.first()
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (writeCover && !offline && first.tags.coverUrl != null) {
                    // The same download the save uses, so what's shown here is ready to be written.
                    val pic by produceState<ByteArray?>(null, first.tags.mbReleaseId) { value = null; value = app.musicBrainz.cover(first.tags) }
                    AsyncImage(pic, null, Modifier.size(72.dp).background(P.lifted), contentScale = ContentScale.Crop)
                }
                Column(Modifier.weight(1f)) {
                    Toggle("Embed front cover", writeCover && !offline) { if (!offline) writeCover = it }
                    Toggle("Rename and move", rename) { rename = it }
                }
            }
            if (rename) {
                val ext = first.info.displayName.substringAfterLast('.', "")
                val (dir, name) = TagWriter.plan(script, first.tags, app.tagWriter.rootName(folder), ext)
                Text("$dir$name", style = Type.nameSmall)
            }
            LinkText("Save", enabled = busy == null && r.any { it.include }) { save() }
            if (rename) Text(if (folder.isBlank()) "Files keep their folder." else "Moved into ${app.tagWriter.rootName(folder)}.", style = Type.meta)
            Spacer(Modifier.height(30.dp))
        }
    }
}

/** Enough of a release's tags to find its cover. */
private fun coverOf(m: ReleaseMatch) = TagSet(mbReleaseId = m.id, mbReleaseGroupId = m.releaseGroupId, coverUrl = "https://coverartarchive.org/release/${m.id}/front-500")

private fun score(f: FileRow, t: ReleaseTrack): Float {
    val title = MusicBrainz.similarity(f.info.tags.title.ifBlank { f.track.title }, t.tags.title)
    val fLen = f.track.durationMs
    val len = if (fLen > 0 && t.lengthMs > 0) (1.0 - abs(fLen - t.lengthMs) / 10_000.0).coerceAtLeast(0.0) else 0.5
    val no = if (f.info.tags.track != null && f.info.tags.track == t.tags.track) 1.0 else 0.0
    return (0.65 * title + 0.2 * len + 0.15 * no).toFloat()
}

@Composable
private fun MatchRow(selected: Boolean, score: Int, title: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(if (selected) P.accent.copy(alpha = 0.16f) else Color.Transparent).tap(onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(sub, style = Type.nameSmall)
        }
        Text("$score%", style = Type.action, modifier = Modifier.padding(start = 8.dp))
    }
    Rule()
}

@Composable
private fun SingleFields(row: FileRow) {
    val t = row.tags
    Column {
        LabeledField("Title", t.title) { row.tags = t.copy(title = it) }
        LabeledField("Artist", t.artist) { row.tags = t.copy(artist = it) }
        LabeledField("Album", t.album) { row.tags = t.copy(album = it) }
        LabeledField("Album artist", t.albumArtist) { row.tags = t.copy(albumArtist = it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LabeledField("Date", t.date, Modifier.weight(2f)) { row.tags = t.copy(date = it) }
            LabeledField("Track", t.track?.toString() ?: "", Modifier.weight(1f), number = true) { row.tags = t.copy(track = it.toIntOrNull()) }
            LabeledField("Disc", t.disc?.toString() ?: "", Modifier.weight(1f), number = true) { row.tags = t.copy(disc = it.toIntOrNull()) }
        }
        LabeledField("Genre", t.genre) { row.tags = t.copy(genre = it) }
    }
}

@Composable
private fun AlbumFields(rows: List<FileRow>) {
    val t = rows.first().tags
    fun all(f: (TagSet) -> TagSet) = rows.forEach { it.tags = f(it.tags) }
    Column {
        LabeledField("Album", t.album) { v -> all { it.copy(album = v) } }
        LabeledField("Album artist", t.albumArtist) { v -> all { it.copy(albumArtist = v) } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LabeledField("Date", t.date, Modifier.weight(1f)) { v -> all { it.copy(date = v) } }
            LabeledField("Genre", t.genre, Modifier.weight(1f)) { v -> all { it.copy(genre = v) } }
        }
    }
}
