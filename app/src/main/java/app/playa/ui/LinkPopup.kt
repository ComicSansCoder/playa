package app.playa.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import app.playa.Incoming
import app.playa.importer.ImportResult
import app.playa.importer.SharedSync
import app.playa.online.Online
import app.playa.online.UrlResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LINK = Regex("""https?://\S+""")

/**
 * A link opened with Playa, or shared to it. A track, album or playlist on YouTube (Music),
 * SoundCloud or Bandcamp is looked up and can be played now, queued, starred or put in a playlist.
 * A playlist on Spotify, Apple Music or YouTube can be synced (kept as it is on the site, in the
 * Sync tab) or imported (a copy of your own, once). Other links can be imported as a playlist.
 */
@UnstableApi
@Composable
fun LinkPopup(text: String, done: () -> Unit) {
    val a = LocalActions.current
    val ctx = LocalContext.current
    val offline by a.app.settings.offlineOnly.collectAsStateWithLifecycle()
    val playlist = remember(text) { SharedSync.tidy(text) }
    val link = remember(text) { LINK.find(text)?.value }
    // Spotify and Apple Music can't be played from directly; their playlists are synced or imported.
    val site = remember(text) { Incoming.playableLink(text) }
    var found by remember(text) { mutableStateOf<UrlResult?>(null) }
    var failed by remember(text) { mutableStateOf<String?>(null) }
    var tries by remember(text) { mutableIntStateOf(0) }
    LaunchedEffect(site, offline, tries) {
        if (site == null || offline || found != null) return@LaunchedEffect
        failed = null
        try { found = withContext(Dispatchers.IO) { Online.openUrl(site) } }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { failed = Online.explain(e) }
    }
    fun home() { a.app.settings.setLastSection("Library"); a.nav.stack.clear() }
    fun imported(r: ImportResult) = if (r.playlists == 0) a.offer("None of its songs were found on YouTube Music.", "Retry") { Incoming.ask = app.playa.Ask.Link(text) }
        else a.snack("Imported ${r.tracks} tracks" + (if (r.skipped.isEmpty()) "" else " · ${r.skipped.size} not found") + (r.note?.let { " · $it" } ?: ""))

    val sync: @Composable () -> Unit = {
        if (playlist != null) LinkText("Sync") {
            done()
            a.app.scope.launch {
                try { val id = a.app.shared.add(text); home(); a.nav.push(Route.SharedPage(id)) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { a.offer(e.message ?: "That playlist couldn't be added.", "Retry") { Incoming.ask = app.playa.Ask.Link(text) } }
            }
        }
    }

    Popup(done) {
        Text("OPEN IN PLAYA", style = Type.kicker, modifier = Modifier.padding(bottom = 8.dp))
        val f = found
        when {
            offline -> { Text("Reading a link needs a connection, and Playa is in offline mode.", style = Type.meta); Buttons { LinkText("Online") { a.goOnline() } } }
            link == null -> { Text("There's no link in what was shared. Its words can be searched for.", style = Type.meta); Buttons { LinkText("Search") { done(); a.search(text.trim().take(100)) } } }
            site != null && f == null && failed == null -> Loading("Looking up the link")
            f is UrlResult.Single -> {
                val t = f.track
                Head(t.artUri, t.title, t.artist + if (t.durationMs > 0) " · ${fmt(t.durationMs)}" else "")
                Buttons {
                    LinkText("Play") { done(); a.play(listOf(t), 0, exact = true) }
                    LinkText("+ Playlist") { done(); a.addToPlaylist = listOf(t) }
                    LinkText("Next") { done(); a.playNext(listOf(t), exact = true) }
                    LinkText("Queue") { done(); a.enqueue(listOf(t), exact = true) }
                    if ("t:${t.key}" !in a.stars) LinkText("Star") { done(); a.toggleStar(t, "t:${t.key}") }
                    sync()
                }
            }
            f is UrlResult.List -> {
                Head(f.art ?: f.tracks.firstOrNull()?.artUri, f.name, if (f.tracks.size == 1) "1 track" else "${f.tracks.size} tracks",
                    playlist = "/album/" !in link && "list=OLAK5uy" !in link)
                if (f.tracks.isEmpty()) { Text("Nothing in it can be played.", style = Type.meta); Buttons { LinkText("Search") { done(); a.search(f.name) } } }
                else Buttons {
                    LinkText("Play") { done(); a.play(f.tracks, 0, exact = true) }
                    LinkText("+ Playlist") { done(); a.addToPlaylist = f.tracks }
                    LinkText("Queue") { done(); a.enqueue(f.tracks, exact = true) }
                    LinkText("Save") {
                        done()
                        a.app.scope.launch {
                            val name = a.app.settings.prefixed(f.name.ifBlank { "Imported" })
                            val id = a.dao.createWith(name, f.tracks, online = true)
                            home(); a.nav.push(Route.PlaylistPage(id)); a.snack("Saved as $name")
                        }
                    }
                    sync()
                }
                if (playlist != null) Text("Sync follows the site; Save makes your own copy.", style = Type.meta)
            }
            else -> {
                Text(playlist?.let { SharedSync.serviceName(it.first) + " playlist" } ?: link, style = Type.body, maxLines = 3, overflow = TextOverflow.Ellipsis)
                failed?.let { Text(it, style = Type.meta.copy(color = P.accent)) }
                if (playlist != null) Text("Sync follows the site; Import makes your own copy.", style = Type.meta)
                Buttons {
                    sync()
                    if (playlist != null || site == null) LinkText("Import") { done(); home(); startImport(a, text, "", ::imported) }
                    if (failed != null && site != null) LinkText("Retry") { tries++ }
                    // Playa may be what opens these links now, so one it can't play is passed on.
                    if (failed != null && site != null) LinkText("Browser") {
                        done()
                        val view = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(site)).addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                        runCatching {
                            ctx.startActivity(android.content.Intent.createChooser(view, null)
                                .putExtra(android.content.Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(ctx, app.playa.MainActivity::class.java))))
                        }.onFailure { a.offer("No other app on this phone opens this link.", "Link") { a.copyLink("", site) } }
                    }
                }
            }
        }
        PopupButtons { LinkText("Close", color = P.graphite) { done() } }
    }
}

@Composable
private fun Head(art: String?, title: String, sub: String, playlist: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(art, 64.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, style = Type.name, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(sub, style = Type.nameSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
