package app.playa.ui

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

/** One page of the tour: a big sign, a title, and a few short lines. */
private class IntroPage(val sign: String, val title: String, val lines: List<String>)

private val PAGES = listOf(
    IntroPage("♪", "Welcome to Playa", listOf(
        "Your music on the phone and music online, in one place.",
        "Playa plays the folders you choose, and nothing else on the phone.")),
    IntroPage("⌕", "Finding music", listOf(
        "Search shows your library as you type.",
        "Press Enter to look on YouTube Music, YouTube, SoundCloud or Bandcamp.",
        "Tap an artist for their page: what you have, and the rest of their releases.")),
    IntroPage("⇆", "Rows", listOf(
        "Swipe right: play next, or a longer swipe to add to the queue.",
        "Swipe left: add to a playlist, or a stream to your library.",
        "Hold a row to select it; keep holding and slide to select more.")),
    IntroPage("◇ ◆ ★", "What the marks mean", listOf(
        "◇ a stream, online.   ◆ on your phone.   ★ starred.",
        "Tap ◆ to star a song, and ☆ on an artist's page to star the artist.",
        "+ adds to your library; ◇ on the player means it's in already.")),
    IntroPage("▶", "The player", listOf(
        "Swipe the bar at the bottom up for Now Playing, sideways to skip.",
        "Hold its cover to peek at what's next, and slide to one to play it.",
        "In Now Playing, tap the title for the track and its album.")),
    IntroPage("∞", "Autoplay", listOf(
        "The line at the end of the queue: ∞ keeps the music going, ○ stops.",
        "It leans to music you don't know yet, and less-played songs.",
        "Songs it played that you didn't keep aren't suggested again.")),
    IntroPage("⚙", "Quick settings", listOf(
        "The sliders button by Search: offline only, light and night light, import, equaliser, sleep timer.",
        "SYNC on Home mirrors playlists from Spotify, Apple Music or YouTube.",
        "You can see this again from Settings → Advanced.")),
)

/** The welcome tour, over everything: swipe or tap Next; Skip or the last page's button ends it. */
@UnstableApi
@Composable
fun Intro(done: () -> Unit) {
    val a = LocalActions.current
    val folders by a.app.settings.musicFolders.collectAsStateWithLifecycle()
    val addFolder = rememberAddFolder()
    val pager = rememberPagerState { PAGES.size }
    val scope = rememberCoroutineScope()
    BackHandler { if (pager.currentPage > 0) scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } else done() }
    Box(Modifier.fillMaxSize().background(P.ground).systemBarsPadding()) {
        HorizontalPager(pager, Modifier.fillMaxSize()) { i ->
            val p = PAGES[i]
            // In the middle if it fits; if the text is large, it scrolls, clear of the buttons below.
            BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = 72.dp)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 32.dp), verticalArrangement = Arrangement.Center) {
                Text(p.sign, style = Type.masthead.copy(fontSize = 56.sp, color = P.accent))
                Spacer(Modifier.height(18.dp))
                Text(p.title, style = Type.headline)
                Spacer(Modifier.height(14.dp))
                p.lines.forEach { Text(it, style = Type.body, modifier = Modifier.padding(bottom = 10.dp)) }
                if (i == 0) {
                    Spacer(Modifier.height(10.dp))
                    if (folders.isEmpty()) LinkText("Choose your music folder") { addFolder() }
                    else Text("✓ Music folder chosen", style = Type.meta.copy(color = P.accent))
                }
            }
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            LinkText("Skip", color = P.graphite) { done() }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center) {
                repeat(PAGES.size) { k -> Box(Modifier.padding(3.dp).size(6.dp).background(if (k == pager.currentPage) P.accent else P.hairline)) }
            }
            val last = pager.currentPage == PAGES.size - 1
            LinkText(if (last) "Start" else "Next") { if (last) done() else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } }
        }
    }
}
