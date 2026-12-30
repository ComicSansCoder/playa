package app.playa.ui

import app.playa.Incoming
import app.playa.Ask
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    val busy by a.app.shared.busy.collectAsStateWithLifecycle()
    val file = a.app.shared.artFile(list.id)
    // Read again when a check may have drawn a new picture.
    val bmp by produceState<ImageBitmap?>(null, list.id, list.art, list.checkedAt) {
        value = withContext(Dispatchers.IO) { if (file.exists()) BitmapFactory.decodeFile(file.path)?.asImageBitmap() else null }
    }
    Box(modifier.background(P.card)) {
        val pic = bmp ?: remember(list.id) { Dither.generated(list.id * 7919L + 17).asImageBitmap() }
        Image(pic, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.None)
        // Being checked against the site: the buffering sign over the picture.
        if (list.id in busy) Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) { PixelSpinner(Modifier.fillMaxSize(0.32f), Color.White) }
        if (showMark) Text(mark(list.service), style = Type.kicker.copy(fontSize = 9.sp, color = P.ink),
            modifier = Modifier.align(Alignment.BottomStart).background(Color(0xCC000000)).padding(horizontal = 5.dp, vertical = 1.dp))
    }
}

/** The Sync tab's row: one square per synced playlist. Nothing is checked until a playlist is opened. */
@UnstableApi
@Composable
fun SharedRow(starredOnly: Boolean, onImport: () -> Unit) {
    val a = LocalActions.current
    val lists by remember { a.dao.sharedLists() }.collectAsStateWithLifecycle(null)
    val all = lists?.filter { !starredOnly || "sh:${it.id}" in a.stars } ?: return
    val pinned by a.app.settings.pinned.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { a.tip("sync", "Playlists here stay in step with Spotify, Apple Music or YouTube.") }
    val sort by a.app.settings.sharedSort.collectAsStateWithLifecycle()
    val sorted = remember(all, sort, pinned) {
        when (sort) {
            "Added" -> all.sortedByDescending { it.createdAt }
            "A–Z" -> all.sortedBy { it.name.lowercase() }
            // Played: lists with new songs first, then the most recently played or added.
            else -> all.sortedWith(compareByDescending<SharedList> { it.fresh > 0 }.thenByDescending { maxOf(it.playedAt, it.createdAt) })
        }.let { l -> pinned.mapNotNull { k -> l.firstOrNull { "sh:${it.id}" == k } } + l.filterNot { "sh:${it.id}" in pinned } }
    }
    LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = EDGE, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(sorted, key = { it.id }) { l -> SharedSquare(l, "sh:${l.id}" in pinned, Modifier.width(112.dp)) }
        item(key = "+") { AddTile("Import a playlist", onAdd = onImport) }
    }
}

@UnstableApi
@Composable
private fun SharedSquare(l: SharedList, pinned: Boolean, modifier: Modifier) {
    val a = LocalActions.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val busy by a.app.shared.busy.collectAsStateWithLifecycle()
    val pick = Pick("sh:${l.id}", l.name, { a.dao.sharedTracksOnce(l.id) }, starKey = "sh:${l.id}", listKey = "sh:${l.id}")
    val selected = a.selection.has(pick.id)
    Column(modifier.tapOrHold(
        onTap = { if (a.selection.active) a.selection.toggle(pick) else a.nav.push(Route.SharedPage(l.id)) },
        onHold = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); a.selection.toggle(pick) })) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            SharedArt(l, Modifier.fillMaxSize())
            if ("sh:${l.id}" in a.stars) Text("★", style = Type.body.copy(color = P.accent, fontSize = 13.sp), modifier = Modifier.align(Alignment.TopEnd).background(P.badge).padding(horizontal = 5.dp))
            if (pinned) Text("▼", style = Type.body.copy(color = P.accent, fontSize = 11.sp), modifier = Modifier.align(Alignment.TopStart).background(P.badge).padding(horizontal = 4.dp))
            if (selected) Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) { Tick(true) }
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
            catch (e: Exception) { a.offer(e.message ?: "That playlist couldn't be added.", "Retry") { Incoming.ask = Ask.Link(text) } }
        }
    }
    Popup(done) {
        Text("SYNC A PLAYLIST", style = Type.kicker)
        Text("From Spotify, Apple Music or YouTube. It must be public.", style = Type.meta)
        Field(link, { link = it }, "Playlist link", plain = true, onSubmit = { go() })
        if (link.isNotBlank() && !ok) Text("That isn't a playlist link from Spotify, Apple Music or YouTube. Copy the link from the playlist's Share menu.", style = Type.meta.copy(color = P.accent))
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { done() }
            LinkText("Add", enabled = ok) { go() }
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
    val all by remember { a.dao.sharedLists() }.collectAsStateWithLifecycle(null)
    val l = all?.firstOrNull { it.id == id }
    if (l == null) {
        if (all != null) Empty("This playlist isn't in Sync any more.", "Library") { a.section("Library") }
        return
    }
    val tracks by remember(id) { a.dao.sharedTracks(id) }.collectAsStateWithLifecycle(emptyList())
    val busy by a.app.shared.busy.collectAsStateWithLifecycle()
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    val pinned by a.app.settings.pinned.collectAsStateWithLifecycle()
    var sort by rememberSaveable(id) { mutableStateOf("Custom") }
    var down by rememberSaveable(id) { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var showMissing by rememberSaveable(id) { mutableStateOf(false) }
    // Ticks so "checked 2 min ago" stays true while the page is open.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(30_000); now = System.currentTimeMillis() } }

    fun check(always: Boolean) {
        if (offline) { a.offline(); return }
        a.app.scope.launch {
            val before = a.dao.sharedList(id) ?: return@launch
            if (!always && System.currentTimeMillis() - before.checkedAt < 60_000) return@launch
            try {
                val c = a.app.shared.sync(id, retryMisses = always) ?: return@launch
                a.dao.seenShared(id)
                val parts = listOfNotNull(c.added.takeIf { it > 0 }?.let { "$it new" }, c.removed.takeIf { it > 0 }?.let { "$it gone" })
                if (parts.isNotEmpty()) a.snack("${before.name}: ${parts.joinToString(" · ")}")
                else if (always) a.snack("Nothing changed on ${SharedSync.serviceName(before.service)}")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { a.offer(Online.explain(e), "Retry") { check(always) } }
        }
    }
    LaunchedEffect(id) { a.dao.seenShared(id); if (!offline) check(false) }

    val here = if (offline) tracks.filter { a.app.cache.offline(it) } else tracks
    val shown = remember(here, sort, down) { sortedIndices(here, here.indices.toList(), sort, down).map { here[it] } }
    val missing = l.missing.lines().filter { it.isNotBlank() }
    val partial = !l.keyed && l.service != "youtube" && l.listed >= 100
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().snakeRail(listState), state = listState) {
        item(key = "header") {
            val checking = id in busy
            PageHeader(l.name, songs(tracks.size) + (shown.sumOf { it.durationMs }.takeIf { it > 0 }?.let { " · ${span(it)}" } ?: ""),
                note = if (checking) (if (l.checkedAt == 0L) "Reading the playlist…" else "Checking for changes…") else run { now; ago(l.checkedAt) },
                mark = { Mark(false, "sh:$id", canStar = true) }, artContent = { SharedArt(l, Modifier.fillMaxSize()) }) {
                SortButton(sort, down, SYNC_TRACK_SORTS, onSort = { sort = it; down = false }) { down = !down }
                Spacer(Modifier.weight(1f))
                ShuffleButton(shown) { a.app.scope.launch { a.dao.playedShared(id) } }
                val autoDl = "sh:$id" in a.app.settings.autoDownload.collectAsStateWithLifecycle().value
                MoreButton(listItems(a, "sh:$id", l.name, shown, "sh:$id" in pinned, autoDl,
                    more = listOfNotNull("Link" to { a.copyLink(l.name, l.url) }, ("Check" to { check(true) }).takeIf { !checking }),
                    last = listOf("Remove" to { removing = true })), tint = P.graphite)
            }
            val site = SharedSync.serviceName(l.service)
            l.error?.takeIf { !checking }?.let { Empty(it, "Retry") { check(true) } }
            if (partial) Empty("$site shows only the first ${l.listed}" + (if (l.total > l.listed) " of ${l.total} songs" else " songs") + " to visitors. Your own key gets all of them.", "Key") { a.settings("Accounts") }
        }
        itemsIndexed(shown, key = { i, t -> "$i:${t.key}" }) { i, t ->
            Box { TrackRow(t, shown, i, ui.track?.key == t.key, RowPlace.Shared) }
        }
        if (shown.isEmpty() && id !in busy) item {
            if (offline) Empty(if (tracks.isEmpty()) "This playlist hasn't been read yet, and Playa is in offline mode." else "None of these songs are on the phone, and Playa is in offline mode.", "Online") { a.goOnline { check(true) } }
            else if (l.error == null) Empty("No songs in it yet.", "Check") { check(true) }
        }
        if (missing.isNotEmpty()) {
            item(key = "missing") {
                Text((if (showMissing) "▾ " else "▸ ") + "Not found (${missing.size})", style = Type.kicker.copy(color = P.graphite),
                    modifier = Modifier.fillMaxWidth().tap { showMissing = !showMissing }.padding(horizontal = 18.dp, vertical = 14.dp))
            }
            if (showMissing) items(missing.size, key = { "m$it" }) { i ->
                // Looked for by hand: another spelling, or another site.
                Text(missing[i], style = Type.meta, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().tap { a.search(missing[i].replace(" – ", " ")) }.padding(horizontal = EDGE, vertical = 8.dp))
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
    if (removing) Popup({ removing = false }) {
        Text("REMOVE FROM SYNC?", style = Type.kicker)
        Text("It stays on ${SharedSync.serviceName(l.service)}.", style = Type.meta)
        PopupButtons {
            LinkText("Cancel", color = P.graphite) { removing = false }
            LinkText("Remove") { removing = false; a.nav.pop(); a.app.scope.launch { a.app.shared.remove(id); a.dao.unstar(listOf("sh:$id")); a.app.settings.setPinned("sh:$id", false) } }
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
    val names by secrets.names.collectAsStateWithLifecycle()
    var cid by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf<String?>(null) }
    var wrong by remember { mutableStateOf<Pair<String, String>?>(null) }
    /** Tries a key with its site before it's kept, and says what came of it beside it. */
    fun test(site: String, no: String, works: () -> Boolean, keep: () -> Unit) {
        testing = site; wrong = null
        a.app.scope.launch {
            withContext(Dispatchers.IO) { runCatching { works() } }.onSuccess { ok -> if (ok) { keep(); a.snack("$site accepted the key") } else wrong = site to no }
                .onFailure { wrong = site to Online.explain(it) }
            testing = null
        }
    }
    @Composable fun note(site: String) {
        if (testing == site) Loading("Checking with $site") else wrong?.takeIf { it.first == site }?.let { Text(it.second, style = Type.meta.copy(color = P.accent)) }
    }
    Text("SPOTIFY", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = 6.dp))
    if (Secrets.SPOTIFY_ID in names && Secrets.SPOTIFY_SECRET in names) KeyLine("Spotify") { secrets.put(Secrets.SPOTIFY_ID, null); secrets.put(Secrets.SPOTIFY_SECRET, null) }
    else {
        Field(cid, { cid = it }, "Client ID", plain = true)
        KeptField("", "Client secret", secret = true) { s ->
            val id = cid.trim()
            if (id.isEmpty()) wrong = "Spotify" to "The client ID is needed too: both are on your app's page at developer.spotify.com."
            else if (s.isNotBlank()) test("Spotify", "Spotify refused this ID and secret. Copy both again from your app's page at developer.spotify.com.", { spotifyKeyWorks(id, s.trim()) }) {
                secrets.put(Secrets.SPOTIFY_ID, id); secrets.put(Secrets.SPOTIFY_SECRET, s.trim()); cid = ""
            }
        }
        note("Spotify")
    }
    Text("APPLE MUSIC", style = Type.kicker.copy(color = P.graphite), modifier = Modifier.padding(top = 14.dp))
    if (Secrets.APPLE_TOKEN in names) KeyLine("Apple Music") { secrets.put(Secrets.APPLE_TOKEN, null) }
    else {
        KeptField("", "Developer token", secret = true) { t ->
            if (t.isNotBlank()) test("Apple Music", "Apple Music refused this token. It may have run out: make a new one at developer.apple.com.", { appleTokenWorks(t.trim()) }) { secrets.put(Secrets.APPLE_TOKEN, t.trim()) }
        }
        note("Apple Music")
    }
}

/** A key that's kept: never shown again, only removed. */
@Composable
fun KeyLine(site: String, onRemove: () -> Unit) {
    val a = LocalActions.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Saved", style = Type.body, modifier = Modifier.weight(1f))
        LinkText("Remove", color = P.graphite) { onRemove(); a.snack("$site key removed") }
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
