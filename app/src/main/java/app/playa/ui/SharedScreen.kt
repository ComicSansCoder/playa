package app.playa.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import app.playa.data.Secrets
import app.playa.data.SharedList
import app.playa.importer.SharedSync
import app.playa.online.NetGate
import app.playa.online.Online
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "Spotify · 42 tracks", or what's new, or why it couldn't be checked. */
private fun SharedList.line(count: Int): String = SharedSync.serviceName(service) + " · " + if (count == 1) "1 track" else "$count tracks"

/** Short mark for the corner of the art. */
private fun mark(service: String) = when (service) { "spotify" -> "SPOTIFY"; "apple" -> "APPLE"; else -> "YOUTUBE" }

/**
 * A shared playlist's picture: the site's cover in its own three to five colours, dithered.
 * While the list is being checked a line sweeps down it, leaving a fading trail.
 */
@UnstableApi
@Composable
fun SharedArt(list: SharedList, modifier: Modifier = Modifier, showMark: Boolean = true) {
    val a = LocalActions.current
    val busy by a.app.shared.busy.collectAsState()
    val file = a.app.shared.artFile(list.id)
    // Read again when a check may have drawn a new picture.
    val bmp by produceState<ImageBitmap?>(null, list.id, list.art, list.checkedAt) {
        value = withContext(Dispatchers.IO) { if (file.exists()) BitmapFactory.decodeFile(file.path)?.asImageBitmap() else null }
    }
    Box(modifier.background(Color.Black).then(if (list.id in busy) sweep() else Modifier)) {
        val pic = bmp ?: remember(list.id) { Dither.generated(list.id * 7919L + 17).asImageBitmap() }
        Image(pic, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.None)
        if (showMark) Text(mark(list.service), style = Type.kicker.copy(fontSize = 9.sp, color = P.ink),
            modifier = Modifier.align(Alignment.BottomStart).background(Color(0xCC000000)).padding(horizontal = 5.dp, vertical = 1.dp))
    }
}

/** A scan line moving down the picture, with a fading trail: "checking". */
@Composable
private fun sweep(): Modifier {
    val t = rememberInfiniteTransition(label = "sweep")
    val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "p")
    val accent = P.accent
    return Modifier.drawWithContent {
        drawContent()
        val y = p * size.height
        val trail = size.height * 0.35f
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, accent.copy(alpha = 0.35f)), startY = y - trail, endY = y),
            topLeft = Offset(0f, (y - trail).coerceAtLeast(0f)), size = Size(size.width, y - (y - trail).coerceAtLeast(0f)))
        drawRect(accent, topLeft = Offset(0f, y - 1.5f), size = Size(size.width, 3f))
    }
}

/** The Shared tab's row: one square per shared playlist. Opening the tab checks lists not checked lately. */
@UnstableApi
@Composable
fun SharedRow() {
    val a = LocalActions.current
    val lists by a.dao.sharedLists().collectAsState(null)
    val offline by a.app.settings.offlineOnly.collectAsState()
    LaunchedEffect(Unit) { if (!offline) a.app.shared.refreshStale(15 * 60_000L) }
    val all = lists ?: return
    if (all.isEmpty()) {
        Text("Import a playlist from Spotify, Apple Music or YouTube Music. It stays as it is there: songs added or removed on the site follow here. Shared playlists aren't part of your library.",
            style = Type.meta, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
        return
    }
    val sorted = remember(all) { all.sortedWith(compareByDescending<SharedList> { it.fresh > 0 }.thenByDescending { maxOf(it.playedAt, it.createdAt) }) }
    LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(sorted, key = { it.id }) { l -> SharedSquare(l, Modifier.width(112.dp)) }
    }
}

@UnstableApi
@Composable
private fun SharedSquare(l: SharedList, modifier: Modifier) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val busy by a.app.shared.busy.collectAsState()
    val pick = Pick("sh:${l.id}", l.name, { a.dao.sharedTracksOnce(l.id) }, listKey = "sh:${l.id}")
    val selected = a.selection.has(pick.id)
    Column(modifier.tapOrHold(
        onTap = { if (a.selection.active) a.selection.toggle(pick) else a.nav.push(Route.SharedPage(l.id)) },
        onHold = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); a.selection.toggle(pick) })) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            SharedArt(l, Modifier.fillMaxSize())
            if (selected) Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) { Text("✓", style = Type.headline) }
        }
        Text(l.name, style = Type.nameSmall.copy(color = P.ink), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        val (sub, hot) = when {
            l.id in busy && l.checkedAt == 0L -> "Reading…" to false
            l.id in busy -> "Checking…" to false
            l.fresh > 0 -> "+${l.fresh} new" to true
            l.error != null && l.checkedAt == 0L -> "Couldn't read it" to false
            else -> SharedSync.serviceName(l.service) to false
        }
        Text(sub + if (hot) " ●" else "", style = Type.meta.copy(fontSize = 12.sp, color = if (hot) P.accent else P.graphite), maxLines = 1)
    }
}

/** Asks for a playlist link and adds it, then opens it. */
@UnstableApi
@Composable
fun SharedImportPopup(done: () -> Unit) {
    val a = LocalActions.current
    var link by remember { mutableStateOf("") }
    val ok = SharedSync.tidy(link) != null
    fun go() {
        if (!ok) return
        val text = link
        done()
        a.app.scope.launch {
            try { a.nav.push(Route.SharedPage(a.app.shared.add(text))) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { a.snack(e.message ?: "Couldn't add that playlist") }
        }
    }
    Popup(done) {
        Text("SHARED PLAYLIST", style = Type.kicker)
        Text("A link to a public playlist on Spotify, Apple Music or YouTube Music. Playa keeps it as it is there and checks it each time you open it.", style = Type.meta)
        Field(link, { link = it }, "Playlist link", plain = true, onSubmit = { go() })
        if (link.isNotBlank() && !ok) Text("That isn't a playlist link from those sites.", style = Type.meta.copy(color = P.accent))
        Row {
            LinkText("Add", enabled = ok) { go() }
            LinkText("Cancel", color = P.graphite) { done() }
        }
    }
}

/** How long ago, in a few words. */
private fun ago(at: Long): String {
    val m = (System.currentTimeMillis() - at) / 60_000
    return when {
        at == 0L -> "not checked yet"
        m < 1 -> "checked just now"
        m < 60 -> "checked $m min ago"
        m < 48 * 60 -> "checked ${m / 60} h ago"
        else -> "checked ${m / 1440} days ago"
    }
}

/**
 * A shared playlist: its songs as the site has them (read-only). Opening it checks the site
 * again (unless it was checked in the last minute); what changed is said in a message.
 */
@UnstableApi
@Composable
fun SharedPage(id: Long, ui: PlayerUi) {
    val a = LocalActions.current
    val list by a.dao.sharedListFlow(id).collectAsState(null)
    val l = list ?: return
    val tracks by a.dao.sharedTracks(id).collectAsState(emptyList())
    val busy by a.app.shared.busy.collectAsState()
    val offline by a.app.settings.offlineOnly.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var removing by remember { mutableStateOf(false) }
    var showMissing by rememberSaveable(id) { mutableStateOf(false) }
    // Ticks so "checked 2 min ago" stays true while the page is open.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(30_000); now = System.currentTimeMillis() } }

    fun check(always: Boolean) {
        if (offline) { a.snack("Offline only is on"); return }
        a.app.scope.launch {
            val before = a.dao.sharedList(id) ?: return@launch
            if (!always && System.currentTimeMillis() - before.checkedAt < 60_000) return@launch
            try {
                val c = a.app.shared.sync(id, retryMisses = always) ?: return@launch
                a.dao.seenShared(id)
                val parts = listOfNotNull(c.added.takeIf { it > 0 }?.let { "$it new" }, c.removed.takeIf { it > 0 }?.let { "$it gone" })
                if (parts.isNotEmpty()) a.snack("${before.name}: ${parts.joinToString(" · ")}")
                else if (always) a.snack("No changes")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { a.snack(Online.explain(e)) }
        }
    }
    LaunchedEffect(id) { a.dao.seenShared(id); if (!offline) check(false) }

    val shown = if (offline) tracks.filter { a.isLocal(it) } else tracks
    val missing = l.missing.lines().filter { it.isNotBlank() }
    val partial = !l.keyed && l.service != "youtube" && l.listed >= 100
    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "header") {
            val checking = id in busy
            PageHeader(l.name, "shared · " + l.line(tracks.size), shown, onPlay = { a.app.scope.launch { a.dao.playedShared(id) } },
                artContent = { SharedArt(l, Modifier.fillMaxSize()) }) {
                Text(if (checking) (if (l.checkedAt == 0L) "Reading the playlist…" else "Checking for changes…") else run { now; ago(l.checkedAt) },
                    style = Type.meta.copy(color = if (checking) P.accent else P.graphite), modifier = Modifier.weight(1f).padding(vertical = 10.dp))
                MoreButton(listOfNotNull(
                    ("Check now" to { check(true) }).takeIf { !checking },
                    "Copy link" to {
                        ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText(l.name, l.url))
                        a.snack("Link copied")
                    },
                    "Copy to my playlists" to {
                        a.app.scope.launch {
                            val ts = a.dao.sharedTracksOnce(id)
                            if (ts.isEmpty()) { a.snack("Nothing to copy yet"); return@launch }
                            a.dao.createWith(a.app.settings.prefixed(l.name), ts, online = ts.any { it.isOnline })
                            a.snack("Copied to your playlists: you can change that one")
                        }
                    },
                    "Remove" to { removing = true },
                ), tint = P.graphite)
            }
            val notes = listOfNotNull(
                l.error?.takeIf { !checking },
                if (partial) "${SharedSync.serviceName(l.service)}'s public page shows the first ${l.listed}" +
                    (if (l.total > l.listed) " of ${l.total} songs" else " songs") +
                    ". Add your own key in Settings → Shared playlists to get all of them." else null,
            )
            notes.forEach { Text(it, style = Type.meta, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) }
        }
        itemsIndexed(shown, key = { i, t -> "$i:${t.key}" }) { i, t ->
            Box { TrackRow(t, shown, i, ui.track?.key == t.key, RowPlace.Library) }
        }
        if (shown.isEmpty() && id !in busy) item {
            Text(if (offline && tracks.isNotEmpty()) "None of these songs are on the phone." else "No songs yet.", style = Type.deck, modifier = Modifier.padding(18.dp))
        }
        if (missing.isNotEmpty()) {
            item(key = "missing") {
                Text((if (showMissing) "▾ " else "▸ ") + "Not found (${missing.size})", style = Type.kicker.copy(color = P.graphite),
                    modifier = Modifier.fillMaxWidth().tap { showMissing = !showMissing }.padding(horizontal = 18.dp, vertical = 14.dp))
            }
            if (showMissing) items(missing.size, key = { "m$it" }) { i ->
                Text(missing[i], style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 18.dp, vertical = 3.dp))
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
    if (removing) Popup({ removing = false }) {
        Text("REMOVE SHARED PLAYLIST?", style = Type.kicker)
        Text("Playa forgets \"${l.name}\". The playlist on ${SharedSync.serviceName(l.service)} isn't touched, and you can add it again from its link.", style = Type.meta)
        Row {
            LinkText("Remove") { removing = false; a.nav.pop(); a.app.scope.launch { a.app.shared.remove(id) } }
            LinkText("Cancel", color = P.graphite) { removing = false }
        }
    }
}

/**
 * Settings: the user's own Spotify and Apple Music keys, for whole playlists. Each is checked
 * with the site before it's kept; once saved it's never shown again, only removed.
 */
@UnstableApi
@Composable
fun SharedKeys() {
    val a = LocalActions.current
    val secrets = a.app.secrets
    val names by secrets.names.collectAsState()
    var cid by remember { mutableStateOf("") }
    var sec by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    Text("Without a key, Spotify and Apple Music show only the first 100 songs of a playlist. With your own key Playa reads all of it. Keys stay on this phone, encrypted, and are only sent to Spotify or Apple.",
        style = Type.meta, modifier = Modifier.padding(vertical = 6.dp))

    Text("SPOTIFY", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = 10.dp))
    if (Secrets.SPOTIFY_ID in names && Secrets.SPOTIFY_SECRET in names) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Your key is saved.", style = Type.body, modifier = Modifier.weight(1f))
        LinkText("Remove", color = P.graphite) { secrets.put(Secrets.SPOTIFY_ID, null); secrets.put(Secrets.SPOTIFY_SECRET, null); a.snack("Spotify key removed") }
    } else {
        Text("At developer.spotify.com, open the Dashboard, create an app (any name; redirect URI https://localhost), then copy its Client ID and Client secret here.", style = Type.meta)
        Field(cid, { cid = it }, "Client ID", plain = true)
        Field(sec, { sec = it }, "Client secret", secret = true)
        LinkText(if (testing) "Checking…" else "Save", enabled = cid.isNotBlank() && sec.isNotBlank() && !testing) {
            testing = true
            val id = cid.trim(); val s = sec.trim()
            a.app.scope.launch {
                val ok = withContext(Dispatchers.IO) { runCatching { spotifyKeyWorks(id, s) } }
                testing = false
                ok.onSuccess { works ->
                    if (works) { secrets.put(Secrets.SPOTIFY_ID, id); secrets.put(Secrets.SPOTIFY_SECRET, s); cid = ""; sec = ""; a.snack("Spotify accepted the key") }
                    else a.snack("Spotify didn't accept that Client ID and secret")
                }.onFailure { a.snack(Online.explain(it)) }
            }
        }
    }

    Text("APPLE MUSIC", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = 14.dp))
    if (Secrets.APPLE_TOKEN in names) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Your token is saved.", style = Type.body, modifier = Modifier.weight(1f))
        LinkText("Remove", color = P.graphite) { secrets.put(Secrets.APPLE_TOKEN, null); a.snack("Apple Music token removed") }
    } else {
        Text("A MusicKit developer token, made with an Apple Developer account (developer.apple.com → Keys → Media Services).", style = Type.meta)
        Field(token, { token = it }, "Developer token", secret = true)
        LinkText(if (testing) "Checking…" else "Save", enabled = token.isNotBlank() && !testing) {
            testing = true
            val t = token.trim()
            a.app.scope.launch {
                val ok = withContext(Dispatchers.IO) { runCatching { appleTokenWorks(t) } }
                testing = false
                ok.onSuccess { works ->
                    if (works) { secrets.put(Secrets.APPLE_TOKEN, t); token = ""; a.snack("Apple Music accepted the token") }
                    else a.snack("Apple Music didn't accept that token")
                }.onFailure { a.snack(Online.explain(it)) }
            }
        }
    }
}

/** True if Spotify gives a token for this app's ID and secret. */
private fun spotifyKeyWorks(id: String, secret: String): Boolean {
    val basic = android.util.Base64.encodeToString("$id:$secret".toByteArray(), android.util.Base64.NO_WRAP)
    val req = okhttp3.Request.Builder().url("https://accounts.spotify.com/api/token").header("Authorization", "Basic $basic")
        .post(okhttp3.FormBody.Builder().add("grant_type", "client_credentials").build()).build()
    return NetGate.client.newCall(req).execute().use { r ->
        when { r.isSuccessful -> true; r.code == 400 || r.code == 401 -> false; else -> throw java.io.IOException("Spotify answered ${r.code}") }
    }
}

/** True if Apple Music answers a catalog request made with this token. */
private fun appleTokenWorks(token: String): Boolean {
    val req = okhttp3.Request.Builder().url("https://api.music.apple.com/v1/storefronts/us").header("Authorization", "Bearer $token").build()
    return NetGate.client.newCall(req).execute().use { r ->
        when { r.isSuccessful -> true; r.code == 401 || r.code == 403 -> false; else -> throw java.io.IOException("Apple Music answered ${r.code}") }
    }
}
