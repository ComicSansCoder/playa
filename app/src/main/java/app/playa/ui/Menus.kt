package app.playa.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.media3.common.util.UnstableApi
import app.playa.data.Album
import app.playa.data.Track
import app.playa.discover.Release
import kotlinx.coroutines.launch

/**
 * The four quick actions, the same in every menu and in the selection bar. Download fills in what
 * isn't on the phone yet; once all of it is, the icon says so, and a tap makes the files streams
 * again (it asks first). [starred] and [star]: null where there's nothing to star.
 */
@UnstableApi
fun quickFour(a: Actions, tracks: List<Track>, starred: Boolean, exact: Boolean = false, done: () -> Unit = {}, star: (() -> Unit)?): List<Quick> {
    val any = tracks.isNotEmpty()
    val streams = tracks.filterNot(a::isLocal)
    val have = any && streams.isEmpty()
    return listOf(
        Quick("Next", Glyph.Next, enabled = any) { done(); a.playNext(tracks, exact) },
        Quick("Queue", Glyph.Enqueue, enabled = any) { done(); a.enqueue(tracks, exact) },
        if (have) Quick("Downloaded", Glyph.Downloaded, on = true) { done(); a.replaceWithStream(tracks) }
        else Quick("Download", Glyph.Download, enabled = any) { done(); a.download(streams) },
        Quick(if (starred) "Unstar" else "Star", if (starred) Glyph.StarOn else Glyph.Star, on = starred, enabled = star != null) { done(); star?.invoke() },
    )
}

@UnstableApi
private fun pin(a: Actions, keys: List<String>): Quick {
    val on = a.app.settings.pinned.value.let { p -> keys.all { it in p } }
    return Quick(if (on) "Unpin" else "Pin", if (on) Glyph.PinOn else Glyph.Pin, on = on) { a.app.settings.setPinned(keys, !on) }
}

/**
 * A list's menu (a playlist, a synced one, an automatic one): [words] of its own go before Copy and
 * the like. [link]: the page of a synced one.
 */
@UnstableApi
fun listMenu(a: Actions, key: String, name: String, sub: String, tracks: List<Track>, first: List<Pair<String, () -> Unit>> = emptyList(), last: List<Pair<String, () -> Unit>> = emptyList(),
             link: String? = null, art: @Composable (Modifier) -> Unit): MenuOf = MenuOf(name, sub,
    words = first + listOfNotNull(
        if (!key.startsWith("sh:")) "Picture" to { a.picture(key) } else null,
        if (tracks.isNotEmpty()) "Copy" to {
            a.app.scope.launch {
                val called = a.app.settings.prefixed(name)
                val id = a.dao.createWith(called, tracks.distinctBy { it.key }, online = tracks.any { it.isOnline })
                a.offer("Copied as $called", "Open") { a.nav.push(Route.PlaylistPage(id)) }
            }; Unit
        } else null,
    ) + last,
    quick = quickFour(a, tracks, key in a.stars) { a.toggleStar(key) },
    corner = listOfNotNull(link?.let { url -> Quick("Link", Glyph.Link) { a.copyLink(name, url) } }, pin(a, listOf(key))),
    art = art)

/**
 * One song's menu. [playing]: opened in Now Playing, where the title, the artist and the album are
 * there to tap, so they aren't words here too. [info]: its own page isn't the one it's opened on.
 */
@UnstableApi
fun songMenu(a: Actions, t: Track, playing: Boolean = false, info: Boolean = true, sleep: (() -> Unit)? = null, go: (() -> Unit) -> Unit = { it() }): MenuOf {
    val local = a.isLocal(t); val saved = a.inLibrary(t)
    val (artist, title) = app.playa.data.Names.shown(t)
    return MenuOf(title, artist, words = buildList {
        if (local) add("Tag" to { go { a.tag(listOf(t)) } }) else if (saved) add("Rename" to { a.renaming = t })
        if (!playing) {
            add("Artist" to { go { a.openArtist(t) } })
            add("Album" to { go { a.openAlbum(t) } })
            if (info) add("Info" to { go { a.nav.push(Route.TrackInfo(t)) } })
        }
        sleep?.let { add("Sleep" to it) }
        add((if (saved) "Playlist" else "Library") to { a.addToPlaylist = listOf(t) })
    }, quick = quickFour(a, listOf(t), a.starred(t)) { a.toggleStar(t) },
        corner = if (t.isOnline) listOf(Quick("Link", Glyph.Link) { a.copyLink(t) }) else emptyList(),
        art = { Artwork(t.artUri, null, it) })
}

/** An artist's menu, for their songs in the library ([tracks]). Block keeps them out of autoplay, and nothing else. */
@UnstableApi
fun artistMenu(a: Actions, name: String, tracks: List<Track>, blocked: Boolean, art: Any?): MenuOf = MenuOf(name, if (tracks.isEmpty()) "Not in your library yet" else songs(tracks.size),
    words = listOfNotNull((if (blocked) "Unblock" else "Block") to { a.block(name, !blocked) }, if (tracks.isNotEmpty()) "Playlist" to { a.addToPlaylist = tracks } else null),
    quick = quickFour(a, tracks, a.artistStarred(name)) { a.toggleArtistStar(name) }, art = { Artwork(art, null, it) })

/** An album's menu. [tracks]: its songs, once each. */
@UnstableApi
fun albumMenu(a: Actions, al: Album, tracks: List<Track>, gaps: AlbumGaps.Gaps): MenuOf = MenuOf(al.name, al.artist, words = listOf(
    "Delete" to { a.trash(al.tracks) }, "Tag" to { a.tag(al.tracks) }, "Artist" to { a.nav.push(Route.ArtistPage(al.artist)) }, "Playlist" to { a.addToPlaylist = tracks }),
    // Songs of it missing: Download gets those, and only then does it turn into a tick.
    quick = quickFour(a, tracks, "al:${al.id}" in a.stars) { a.toggleStar("al:${al.id}") }.map { q -> if (gaps.absent.isNotEmpty() && q.label == "Downloaded") Quick("Download", Glyph.Download) { a.getMissing(al, gaps) } else q }, art = { Artwork(al.artUri, null, it) })

/** The menu of an album that isn't in the library, with the songs found for it. Its star is on all of them. */
@UnstableApi
fun releaseMenu(a: Actions, r: Release, tracks: List<Track>, art: Any?): MenuOf {
    val all = tracks.isNotEmpty() && tracks.all(a::starred)
    return MenuOf(r.title, r.artist, words = listOf("Artist" to { a.nav.push(Route.ArtistPage(r.artist)) }, "Library" to { a.addToPlaylist = tracks }).filter { it.first != "Library" || tracks.isNotEmpty() },
        quick = quickFour(a, tracks, all, star = if (tracks.isEmpty()) null else ({ if (all) a.setStar(tracks.map(a::starKey), false) else a.starAll(tracks) })),
        corner = listOfNotNull(r.url?.let { u -> Quick("Link", Glyph.Link) { a.copyLink(r.title, u) } }), art = { Artwork(art, null, it) })
}

/** Everything that can be done to the current selection, whose songs are [tracks]. */
@UnstableApi
fun selectionMenu(a: Actions, tracks: List<Track>): MenuOf {
    // The app's scope: this menu goes as soon as nothing is selected, and would take its work with it.
    val scope = a.app.scope
    val picks = a.selection.picks.values.toList()
    fun run(f: (List<Track>) -> Unit): () -> Unit = { scope.launch { val t = picks.flatMap { it.tracks() }; a.selection.clear(); f(t) } }
    val playlists = picks.mapNotNull { it.playlistId }
    val rows = picks.filter { it.inPlaylist != null }
    val one = picks.singleOrNull()
    val song = one?.takeIf { it.id.startsWith("t:") }
    val stars = picks.mapNotNull { it.starKey }
    val starred = stars.isNotEmpty() && stars.all { it in a.stars }
    val lists = picks.mapNotNull { it.listKey }.takeIf { it.isNotEmpty() && it.size == picks.size }
    // Files on the phone: songs (not streams) and albums. Playlists and other lists can hold streams.
    fun onPhone(p: Pick) = (p.starKey?.startsWith("t:") == true && !p.stream) || p.starKey?.startsWith("al:") == true
    val words = buildList {
        if (picks.isNotEmpty() && picks.all(::onPhone)) add("Delete" to run { a.trash(it) })
        if (playlists.isNotEmpty() && playlists.size == picks.size) add("Delete" to { a.selection.clear(); a.deletePlaylists(playlists) })
        if (rows.isNotEmpty() && rows.size == picks.size) add("Remove" to {
            val byList = rows.groupBy { it.inPlaylist!! }; a.selection.clear()
            scope.launch { byList.forEach { (id, r) -> a.removeFromPlaylist(id, r.mapNotNull { it.position }) } }
            Unit
        })
        lists?.singleOrNull()?.takeIf { !it.startsWith("sh:") }?.let { k -> add("Picture" to { a.selection.clear(); a.picture(k) }) }
        if (picks.any(::onPhone)) add("Tag" to run { a.tag(it) })
        if (song != null) {
            if (song.stream && !song.outside) add("Rename" to run { it.firstOrNull()?.let { t -> a.renaming = t } })
            add("Artist" to run { it.firstOrNull()?.let { t -> a.openArtist(t) } })
            if (!song.stream) add("Album" to run { it.firstOrNull()?.let { t -> a.openAlbum(t) } })
            add("Info" to run { it.firstOrNull()?.let { t -> a.nav.push(Route.TrackInfo(t)) } })
        }
        add("Shuffle" to run { if (it.isNotEmpty()) a.start(it, it.indices.random(), shuffled = true) })
        add("Play" to run { if (it.isNotEmpty()) a.start(it) })
        // One way in for both: the playlists open, where a stream can also be downloaded. With several songs they're up already.
        if (!a.selectingMany) add((if (picks.any { it.outside || (it.starKey == null && it.playlistId == null) }) "Library" else "Playlist") to run { a.addToPlaylist = it })
    }
    val t = song?.let { tracks.firstOrNull() }
    return MenuOf(one?.label ?: "${picks.size} selected", if (t != null) t.artist else songs(tracks.size), words,
        quick = quickFour(a, tracks, starred, done = { a.selection.clear() }, star = if (stars.isEmpty()) null else ({
            if (starred) a.setStar(stars, false)
            else scope.launch { a.dao.keepTracks(picks.filter { it.stream }.flatMap { it.tracks() }.filter { it.isOnline }); a.setStar(stars, true) }
            Unit
        })),
        corner = listOfNotNull(lists?.let { l -> val p = pin(a, l); Quick(p.label, p.icon, p.on) { a.selection.clear(); p.run() } },
            t?.takeIf { it.isOnline }?.let { Quick("Link", Glyph.Link) { a.selection.clear(); a.copyLink(it) } }),
        art = { Artwork(tracks.firstOrNull()?.artUri, null, it) })
}
