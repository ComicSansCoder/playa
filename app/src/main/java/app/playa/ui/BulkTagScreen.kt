package app.playa.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.tagger.Proposal
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Kept outside the screen (and run in the app's scope) so looking up a big library carries on
 * while you go elsewhere, and the proposals are still there when you come back.
 */
private object Bulk {
    var stage by mutableStateOf("idle")            // idle, reading, matching, review, saving, done
    var progress by mutableStateOf("")
    var fraction by mutableFloatStateOf(0f)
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
    val offline by app.settings.offlineOnly.collectAsState()
    val b = Bulk
    var covers by remember { mutableStateOf(true) }

    fun find() {
        b.job?.cancel()
        b.job = app.scope.launch {
            b.stage = "reading"; b.proposals = emptyList(); b.ticked.clear(); b.log = emptyList()
            val songs = app.library.library.value.songs
            val untagged = app.autoTagger.untagged(songs) { d, n -> b.fraction = d / n.toFloat(); b.progress = "Reading tags: $d of $n files" }
            if (untagged.isEmpty()) { b.stage = "done"; b.log = listOf("Every file already has MusicBrainz tags."); return@launch }
            b.stage = "matching"; b.fraction = 0f
            val groups = untagged.groupBy { it.first.folder }.size
            var i = 0
            b.proposals = app.autoTagger.propose(untagged, lenient = true) { msg -> i++; b.fraction = i / groups.toFloat(); b.progress = msg }
                .sortedWith(compareBy({ it.tags == null }, { it.target ?: it.track.title }))
            b.proposals.forEach { b.ticked[it.track.key] = it.certain && it.tags != null }
            b.stage = "review"
        }
    }

    fun save() {
        val todo = b.proposals.filter { b.ticked[it.track.key] == true && it.tags != null }
        b.job = app.scope.launch {
            b.stage = "saving"
            val covermap = mutableMapOf<String?, ByteArray?>()
            val log = mutableListOf<String>()
            todo.forEachIndexed { i, p ->
                b.fraction = i / todo.size.toFloat(); b.progress = "Writing ${i + 1} of ${todo.size}: ${p.track.title}"
                log += app.autoTagger.apply(p, covermap, covers && !offline)
            }
            app.settings.logAutoTag(log)
            b.log = log; b.stage = "done"
            app.library.refresh()
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
        item {
            Text("Tag untagged files", style = Type.headline)
            Text("Files without MusicBrainz tags are matched, then renamed and moved by your naming script. You check every change first; nothing is written until you press Save.",
                style = Type.deck)
        }
        when (b.stage) {
            "idle" -> item {
                if (offline) Text("Offline only is on. Turn it off in Settings to look things up on MusicBrainz.", style = Type.deck.copy(color = P.accent))
                LinkText("Find untagged files", enabled = !offline) { find() }
                Text("MusicBrainz allows one lookup a second, so a large library takes a few minutes. You can leave this page meanwhile.", style = Type.meta)
            }
            "reading", "matching", "saving" -> item {
                LinearProgressIndicator(progress = { b.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(2.dp), color = P.accent, trackColor = P.hairline)
                Text(b.progress, style = Type.meta, maxLines = 2)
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
