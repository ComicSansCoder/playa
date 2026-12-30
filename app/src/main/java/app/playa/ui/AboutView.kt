package app.playa.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.online.About
import app.playa.online.Online
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Whether [t] is a long YouTube stream, which has a description worth opening. */
fun hasAbout(t: Track?, lengthMs: Long) = t != null && t.isOnline && maxOf(t.durationMs, lengthMs) >= About.LONG_MS && About.has(t.uri)

/** The description of a long YouTube stream: its chapters first, then the text; tap a chapter or any time in the text to go there. */
@UnstableApi
@Composable
fun AboutView(t: Track, ui: PlayerUi) {
    val a = LocalActions.current
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    var about by remember(t.key) { mutableStateOf<About?>(null) }
    var failed by remember(t.key) { mutableStateOf<String?>(null) }
    val length = maxOf(t.durationMs, ui.durationMs)
    var tries by remember(t.key) { mutableIntStateOf(0) }
    LaunchedEffect(t.key, offline, tries) {
        if (about != null || offline) return@LaunchedEffect
        failed = null
        try { about = withContext(Dispatchers.IO) { About.of(t.uri, length) } }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { failed = Online.explain(e) }
    }
    fun go(ms: Long) { ui.p.seekTo(ms); if (!ui.playing) ui.p.play() }
    val x = about
    if (x == null) return Box(Modifier.fillMaxSize().padding(EDGE), contentAlignment = Alignment.Center) {
        if (offline) Empty("The description needs a connection, and Playa is in offline mode.", "Online") { a.goOnline() }
        else failed?.let { Empty(it, "Retry") { failed = null; tries++ } } ?: Loading("Reading the description")
    }
    val current by remember(x) { derivedStateOf { x.chapters.indexOfLast { it.ms <= ui.positionMs + 250 } } }
    val link = TextLinkStyles(SpanStyle(color = P.accent))
    val text = remember(x, P.accent) {
        buildAnnotatedString {
            append(x.text)
            About.times(x.text, length).forEach { (at, ms) -> addLink(LinkAnnotation.Clickable("t$ms", link) { go(ms) }, at.first, at.last + 1) }
        }
    }
    // Opens at the chapter that's playing.
    val list = remember(x) { LazyListState(if (current > 2) current else 0) }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(horizontal = EDGE, vertical = 12.dp)) {
        if (x.chapters.isNotEmpty()) item { Text("CHAPTERS", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(vertical = 6.dp)) }
        itemsIndexed(x.chapters) { i, c ->
            Row(Modifier.fillMaxWidth().tap { go(c.ms) }.padding(vertical = 8.dp)) {
                Text(fmtPos(c.ms), style = Type.name.copy(color = if (i == current) P.accent else P.graphite), modifier = Modifier.widthIn(min = 72.dp))
                Text(c.title, style = Type.name.copy(color = if (i == current) P.accent else P.ink), modifier = Modifier.weight(1f))
            }
        }
        item {
            if (x.chapters.isNotEmpty()) Text("DESCRIPTION", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = EDGE, bottom = 6.dp))
            if (x.text.isEmpty()) Text("This video has no description.", style = Type.deck) else Text(text, style = Type.body)
        }
    }
}
