package app.playa.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.online.Online
import app.playa.tagger.Proposal
import app.playa.tagger.taggingLine
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit

/**
 * Kept outside the screen (and run in the app's scope) so looking up a big library carries on
 * while you go elsewhere, and the proposals are still there when you come back.
 */
private object Bulk {
    var stage by mutableStateOf("idle")            // idle, reading, matching, review, saving, done
    var progress by mutableStateOf("")
    var proposals by mutableStateOf<List<Proposal>>(emptyList())
    val ticked = mutableStateMapOf<String, Boolean>()
    var log by mutableStateOf<List<String>>(emptyList())
    var job: Job? = null
}

/**
 * Tag untagged files: every file in the library without a MusicBrainz ID is matched, and each
 * match is shown (old name → new place, which release) for review. Near-certain matches start
 * ticked, likely ones unticked; nothing is written until Save.
 */
@UnstableApi
@Composable
fun BulkTagScreen() {
    val a = LocalActions.current
    val app = a.app
    val offline by app.settings.offlineOnly.collectAsStateWithLifecycle()
    val b = Bulk
    var covers by remember { mutableStateOf(true) }

    /** On the app's scope; if it fails, says so instead of leaving the page busy for ever. */
    fun work(f: suspend () -> Unit) = app.scope.launch {
        try { f() } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { b.log = listOf("Stopped: " + Online.explain(e)); b.stage = "done" }
    }

    fun find() {
        b.job?.cancel()
        b.job = work {
            b.stage = "reading"; b.proposals = emptyList(); b.ticked.clear(); b.log = emptyList()
            val songs = app.library.library.value.songs
            val untagged = app.autoTagger.untagged(songs) { d, n -> b.progress = "Reading tags: $d of $n files" }
            if (untagged.isEmpty()) { b.stage = "done"; b.log = listOf("Every file already has MusicBrainz tags."); return@work }
            b.stage = "matching"
            b.proposals = app.autoTagger.propose(untagged, lenient = true) { msg -> b.progress = msg }
                .sortedWith(compareBy({ it.tags == null }, { it.target ?: it.track.title }))
            b.proposals.forEach { b.ticked[it.track.key] = it.certain && it.tags != null }
            b.stage = "review"
        }
    }

    fun save() {
        val todo = b.proposals.filter { b.ticked[it.track.key] == true && it.tags != null }
        b.job = work {
            b.stage = "saving"
            // A few at a time.
            val gate = kotlinx.coroutines.sync.Semaphore(4)
            var n = 0
            // Album by album, saying how much of each album is there.
            val albums = todo.filter { it.albumTracks > 0 }.groupBy { it.tags?.mbReleaseId }
            fun line(p: Proposal) = albums[p.tags?.mbReleaseId]?.takeIf { p.albumTracks > 0 }?.let { taggingLine(p.tags?.album.orEmpty(), it.size, p.albumTracks) } ?: "Tagging ${p.tags?.title ?: p.track.title}"
            fun say(p: Proposal) { b.progress = line(p) + if (todo.size > 1) "\n$n of ${todo.size} files saved" else "" }
            todo.firstOrNull()?.let(::say)
            val log = kotlinx.coroutines.coroutineScope {
                (albums.values.flatten() + todo.filter { it.albumTracks == 0 }).map { p -> async {
                    gate.withPermit { say(p); app.autoTagger.apply(p, covers && !offline) }.also { n++; say(p) }
                } }.awaitAll()
            }
            app.settings.logAutoTag(log)
            b.log = log; b.stage = "done"
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
        item {
            Text("Tag untagged files", style = Type.headline)
        }
        when (b.stage) {
            "idle" -> item {
                if (offline) Text("Offline only is on.", style = Type.deck.copy(color = P.accent))
                LinkText("Find untagged files", enabled = !offline) { find() }
            }
            "reading", "matching", "saving" -> item {
                Loading(b.progress, Modifier.padding(top = 6.dp))
                if (b.stage != "saving") LinkText("Stop", color = P.graphite) { b.job?.cancel(); b.stage = "idle" }
            }
            "review" -> {
                val ps = b.proposals
                val n = ps.count { b.ticked[it.track.key] == true }
                item {
                    Text("${ps.size} untagged · ${ps.count { it.certain }} certain · ${ps.count { !it.certain && it.tags != null }} likely · ${ps.count { it.tags == null }} not found",
                        style = Type.meta, modifier = Modifier.padding(top = 8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LinkText(if (n == 1) "Save 1 file" else "Save $n files", enabled = n > 0) { save() }
                        LinkText("Tick all found", color = P.graphite) { ps.filter { it.tags != null }.forEach { b.ticked[it.track.key] = true } }
                        LinkText("Untick all", color = P.graphite) { ps.forEach { b.ticked[it.track.key] = false } }
                    }
                    Toggle("Embed front covers", covers) { covers = it }
                    Rule()
                }
                items(ps, key = { it.track.key }) { p ->
                    val on = b.ticked[p.track.key] == true
                    Row(Modifier.fillMaxWidth().then(if (p.tags != null) Modifier.tap { b.ticked[p.track.key] = !on } else Modifier).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top) {
                        if (p.tags != null) Check(on) { b.ticked[p.track.key] = it } else Spacer(Modifier.width(40.dp))
                        Column(Modifier.weight(1f).padding(top = 6.dp)) {
                            Text(p.tags?.let { "${it.artist} – ${it.title}" } ?: "${p.track.artist} – ${p.track.title}", style = Type.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(p.note, style = Type.nameSmall.copy(color = if (p.certain) P.graphite else P.accent), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            p.target?.let { Text("→ $it", style = Type.nameSmall.copy(color = P.ink), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                    Rule()
                }
            }
            "done" -> {
                item {
                    Kicker("Done")
                    LinkText("Look again") { b.stage = "idle"; find() }
                }
                items(b.log) { Text(it, style = Type.nameSmall, modifier = Modifier.padding(vertical = 3.dp)) }
            }
        }
        item { Spacer(Modifier.height(40.dp)) }
    }
}
