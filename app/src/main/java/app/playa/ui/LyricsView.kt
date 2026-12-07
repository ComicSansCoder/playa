package app.playa.ui

import android.app.Activity
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Track
import app.playa.lyrics.Lyrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lyrics for [t], looked up when the track changes; null while looking or when there are none. */
@UnstableApi
@Composable
fun rememberLyrics(t: Track?): Lyrics? {
    val a = LocalActions.current
    var l by remember(t?.key) { mutableStateOf<Lyrics?>(null) }
    LaunchedEffect(t?.key) { l = t?.let { runCatching { a.app.lyrics.find(it) }.getOrNull() } }
    return l
}

/**
 * Synced lyrics follow the song: the current line is lit and kept near the middle; tap a line
 * to jump there. Plain lyrics just scroll. Lyrics from LRCLIB can be saved into a file on the
 * phone, but only after the user says yes (and Android asks too).
 */
@UnstableApi
@Composable
fun LyricsView(t: Track, lyrics: Lyrics, ui: PlayerUi) {
    val a = LocalActions.current
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var saved by remember(t.key) { mutableStateOf(false) }
    val canEmbed = !t.isOnline && !lyrics.fromFile && !saved

    fun write() = scope.launch {
        val ok = withContext(Dispatchers.IO) { runCatching { a.app.tagWriter.writeLyrics(Uri.parse(t.uri), lyrics.forTag()) } }
        ok.onSuccess { saved = true; a.snack("Lyrics saved into the file") }.onFailure { a.snack(it.message ?: "Couldn't save the lyrics") }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (lyrics.synced) {
                val lines = lyrics.lines
                val current = remember(ui.positionMs, lines) { lines.indexOfLast { it.ms <= ui.positionMs + 250 } }
                val state = rememberLazyListState()
                LaunchedEffect(current) { if (current >= 0) state.animateScrollToItem(current, -260) }
                LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 120.dp)) {
                    itemsIndexed(lines) { i, line ->
                        val color by animateColorAsState(when { i == current -> P.accent; i < current -> P.graphite; else -> P.ink.copy(alpha = 0.55f) }, Motion.standard(250), label = "lyric")
                        Text(line.text.ifBlank { "·" }, style = Type.body.copy(fontSize = 22.sp, lineHeight = 30.sp, color = color,
                            fontWeight = if (i == current) FontWeight.SemiBold else FontWeight.Normal),
                            modifier = Modifier.fillMaxWidth().tap { ui.p.seekTo(line.ms); if (!ui.playing) ui.p.play() }.padding(vertical = 7.dp))
                    }
                }
            } else {
                Text(lyrics.plain.orEmpty(), style = Type.body.copy(fontSize = 19.sp, lineHeight = 28.sp),
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 16.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
            Text((if (lyrics.synced) "Synced lyrics" else "Lyrics") + " from ${lyrics.source}", style = Type.meta, modifier = Modifier.weight(1f).padding(start = 4.dp, top = 10.dp))
            if (canEmbed) LinkText("Save to file") { asking = true }
        }
    }

    if (asking) Popup({ asking = false }) {
        Text("SAVE LYRICS INTO THE FILE?", style = Type.kicker)
        Text("Playa will write these ${if (lyrics.synced) "synced " else ""}lyrics into the lyrics tag of this file, so other players can show them too.", style = Type.body)
        Text(t.title, style = Type.name, modifier = Modifier.padding(top = 6.dp))
        Row {
            LinkText("Save") { asking = false; write() }
            LinkText("Cancel", color = P.graphite) { asking = false }
        }
    }
}
