package app.playa.ui

import androidx.compose.foundation.border
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.launch

/** The welcome tour, over everything: three pages. Swipe or tap Next; Skip or the last page's button ends it. */
@UnstableApi
@Composable
fun Intro(done: () -> Unit) {
    val a = LocalActions.current
    val folders by a.app.settings.musicFolders.collectAsStateWithLifecycle()
    val addFolder = rememberAddFolder()
    val pager = rememberPagerState { 3 }
    val scope = rememberCoroutineScope()
    BackHandler { if (pager.currentPage > 0) scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } else done() }
    Box(Modifier.fillMaxSize().background(P.ground).systemBarsPadding()) {
        HorizontalPager(pager, Modifier.fillMaxSize()) { i ->
            // In the middle if it fits; if the text is large, it scrolls, clear of the buttons below.
            BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = 72.dp)) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 32.dp), verticalArrangement = Arrangement.Center) {
                    when (i) {
                        0 -> {
                            Page("♪", "Welcome to Playa", "Your own music and music online, in one place.")
                            Spacer(Modifier.height(18.dp))
                            if (folders.isEmpty()) {
                                Text("Where is your music?", style = Type.body)
                                LinkText("Choose", Modifier.padding(top = 4.dp)) { addFolder() }
                            } else Row(verticalAlignment = Alignment.CenterVertically) { Tick(true); Text("Music folder chosen", style = Type.body, modifier = Modifier.padding(start = 12.dp)) }
                        }
                        1 -> {
                            Page("⇆", "Try it", "Swipe this song right or left, or hold it.")
                            Spacer(Modifier.height(18.dp))
                            Practice()
                        }
                        else -> {
                            Page("◇ ◆ ★", "What the marks mean", null)
                            listOf("◇" to "Online", "◆" to "On your phone", "★" to "Starred").forEach { (m, w) ->
                                Row(Modifier.padding(vertical = 5.dp)) { Text(m, style = Type.body.copy(color = P.accent), modifier = Modifier.width(34.dp)); Text(w, style = Type.body) }
                            }
                            Text("Tap a mark to star a song.", style = Type.body, modifier = Modifier.padding(top = 10.dp))
                        }
                    }
                }
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = EDGE, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            LinkText("Skip", color = P.graphite) { done() }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center) {
                repeat(3) { k -> Box(Modifier.padding(3.dp).size(6.dp).background(if (k == pager.currentPage) P.accent else P.hairline)) }
            }
            val last = pager.currentPage == 2
            LinkText(if (last) "Start" else "Next") { if (last) done() else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } }
        }
    }
}

@Composable
private fun Page(sign: String, title: String, line: String?) {
    Text(sign, style = Type.masthead.copy(fontSize = 56.sp, color = P.accent))
    Spacer(Modifier.height(18.dp))
    Text(title, style = Type.headline)
    Spacer(Modifier.height(12.dp))
    if (line != null) Text(line, style = Type.body)
}

/** A song that isn't one, to try the gestures on: it says what each would have done. */
@Composable
private fun Practice() {
    var did by remember { mutableStateOf("") }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    CompositionLocalProvider(LocalGround provides P.ground) {
        Column(Modifier.border(1.dp, P.hairline)) {
            SwipeRow(listOf(SwipeAction("Next") { did = "It would play next. A longer swipe adds it to the end of the queue." }, SwipeAction("Queue") { did = "It would play at the end of the queue." }),
                SwipeAction("+ Playlist") { did = "Your playlists would open, to add it to one." }) {
                Row(Modifier.fillMaxWidth().tapOrHold(onTap = { did = "It would play, with the rest of its list after it." },
                    onHold = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); did = "It would be selected; slide on to select more." })
                    .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(null, 46.dp)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) { Text("So What", style = Type.name); Text("Miles Davis", style = Type.nameSmall) }
                    Text("9:22", style = Type.nameSmall)
                }
            }
        }
    }
    // Its room is always there, so the page doesn't jump.
    Text(did, style = Type.meta, minLines = 2, modifier = Modifier.padding(top = 10.dp))
}
