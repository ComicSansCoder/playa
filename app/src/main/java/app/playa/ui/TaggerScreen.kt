package app.playa.ui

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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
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
import kotlinx.coroutines.launch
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
    val offline by app.settings.offlineOnly.collectAsState()
    val script by app.settings.namingScript.collectAsState()
    val folder by app.settings.libraryFolder.collectAsState()
    val albumMode = tracks.size > 1

    var rows by remember { mutableStateOf<List<FileRow>?>(null) }
    var busy by remember { mutableStateOf<String?>("Reading files") }
    var err by remember { mutableStateOf<String?>(null) }
    var recMatches by remember { mutableStateOf<List<RecordingMatch>>(emptyList()) }
    var relMatches by remember { mutableStateOf<List<ReleaseMatch>>(emptyList()) }
    var chosen by remember { mutableStateOf<String?>(null) }
    var writeCover by remember { mutableStateOf(true) }
    var rename by remember { mutableStateOf(true) }
    var finished by remember { mutableStateOf(false) }
    var qTitle by remember { mutableStateOf("") }
    var qArtist by remember { mutableStateOf("") }
    var qAlbum by remember { mutableStateOf("") }

    fun search() {
        val r = rows ?: return
        err = null; busy = "Searching MusicBrainz"; chosen = null
        scope.launch {
            try {
                if (albumMode) relMatches = app.musicBrainz.searchReleases(qAlbum, qArtist, r.size)
                else recMatches = app.musicBrainz.searchRecordings(qTitle, qArtist, qAlbum).sortedWith(
                    // The album named in the search first, then the best score, then the original release.
                    compareByDescending<RecordingMatch> { if (qAlbum.isBlank()) 0.0 else Math.round(MusicBrainz.similarity(qAlbum, it.tags.album) * 5) / 5.0 }
                        .thenByDescending { it.score }.thenBy { it.tags.date.ifBlank { "9999" } })
                if (relMatches.isEmpty() && recMatches.isEmpty()) err = "No matches. Try fewer or different words."
            } catch (e: Exception) { err = e.message ?: e.toString() }
            busy = null
        }
    }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { tracks.map { t -> FileRow(t, app.tagWriter.read(Uri.parse(t.uri))) } }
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
        chosen = m.id; busy = "Loading tracklist"; err = null
        scope.launch {
            try {
                val rel = app.musicBrainz.releaseTracks(m.id)
                val pairs = r.indices.flatMap { f -> rel.indices.map { t -> Triple(f, t, score(r[f], rel[t])) } }.sortedByDescending { it.third }
                val usedF = mutableSetOf<Int>(); val usedT = mutableSetOf<Int>()
                r.forEach { it.include = false; it.confidence = 0f; it.tags = it.info.tags }
                for ((f, t, s) in pairs) {
                    if (f in usedF || t in usedT) continue
                    usedF += f; usedT += t
                    r[f].tags = rel[t].tags; r[f].confidence = s; r[f].include = s >= 0.5f
                }
            } catch (e: Exception) { err = e.message ?: e.toString() }
            busy = null
        }
    }

    fun write() {
        val todo = rows.orEmpty().filter { it.include }
        busy = "Writing tags"
        scope.launch {
            val covers = mutableMapOf<String?, ByteArray?>()
            for (row in todo) {
                try {
                    val cover = if (writeCover && !offline && row.tags.mbReleaseId != null)
                        covers.getOrPut(row.tags.mbReleaseId) { withContext(Dispatchers.IO) { runCatching { app.musicBrainz.cover(row.tags) }.getOrNull() } }
                    else null
                    row.result = withContext(Dispatchers.IO) {
                        val out = app.tagWriter.write(Uri.parse(row.track.uri), row.tags, cover, if (rename) script else null, folder)
                        // A renamed or moved file has a new address: playlists and history follow it.
                        app.tagWriter.moved?.let { n -> app.db.dao().rekey(row.track.key, row.track.copy(key = "local:$n", uri = n.toString(), artUri = n.toString())) }
                        out
                    }
                    row.failed = false
                } catch (e: Exception) { row.result = e.message ?: e.toString(); row.failed = true }
            }
            busy = null; finished = true
            app.library.rescan()
        }
    }
    // Folder access already lets Playa change these files; saving is still only on this button.
    fun save() { if (rows.orEmpty().any { it.include }) write() }

    val r = rows
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
        item {
            Text(if (albumMode) "Tag ${tracks.size} files as one album" else tracks.first().title, style = if (albumMode) Type.headline else Type.nameBig)
            if (offline) Text("Offline: editing only.", style = Type.deck)
        }
        busy?.let { item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp).height(2.dp), color = P.accent, trackColor = P.hairline); Text(it, style = Type.meta) } }
        err?.let { item { Text(it, style = Type.deck.copy(color = P.accent)) } }
        if (r == null) return@LazyColumn

        if (finished) {
            item { Kicker("Done") }
            items(r.filter { it.include }) { row ->
                Column(Modifier.padding(vertical = 6.dp)) {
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
            LinkText("Search", enabled = busy == null) { search() }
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
                }
            }
        }

        item { Kicker("Will write") }
        if (albumMode) {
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
                    val urls = listOfNotNull(first.tags.coverUrl, first.tags.mbReleaseGroupId?.let { "https://coverartarchive.org/release-group/$it/front-500" })
                    var i by remember(urls) { mutableIntStateOf(0) }
                    AsyncImage(urls[i.coerceAtMost(urls.size - 1)], null, Modifier.size(72.dp).background(Color(0xFF111111)),
                        contentScale = ContentScale.Crop, onError = { if (i < urls.size - 1) i++ })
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
            LinkText(r.count { it.include }.let { if (it == 1) "Save 1 file" else "Save $it files" }, enabled = busy == null && r.any { it.include }) { save() }
            Text(if (folder.isBlank()) "No library folder is set, so files are renamed where they are." else "Files are moved into ${app.tagWriter.rootName(folder)}.", style = Type.meta)
            Spacer(Modifier.height(30.dp))
        }
    }
}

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
