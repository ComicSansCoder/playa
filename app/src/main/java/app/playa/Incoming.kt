package app.playa

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.playa.discover.Releases

/** What another app, a widget or the notification asked Playa for, waiting for the screen to do it. */
sealed interface Ask {
    /** A link (or text with one in it), shared to Playa or opened with it. */
    data class Link(val text: String) : Ask
    /** An audio file opened with Playa. */
    data class AudioFile(val uri: Uri) : Ask
    /** "Play this": what Android's Now Playing and voice search send the phone's music player. */
    data class Search(val query: SongQuery, val play: Boolean) : Ask
    /** A list ("pl:12", "sh:3", "auto:starred"), from the playlists widget. */
    data class OpenList(val key: String, val play: Boolean) : Ask
    /** Now Playing, or (when nothing is) just Playa. */
    data object NowPlaying : Ask
    data object NewReleases : Ask
}

/** The words of a "play this" request: a [title], [artist] or [album] if the other app said which is which, and all of it as [text]. */
data class SongQuery(val text: String, val title: String = "", val artist: String = "", val album: String = "")

/**
 * Reads the intents Playa answers. Any app can send them, so each is taken only as far as it's
 * safe: links of the sites Playa plays from, a file by the address Android granted, words to look
 * for. Nothing in them is opened, played or added without going through Playa's own checks.
 */
object Incoming {
    var ask by mutableStateOf<Ask?>(null)

    const val NOW_PLAYING = "now_playing"
    const val LIST = "list"
    const val PLAY = "play"

    /** Hosts whose links open in Playa (the manifest lists the same ones). */
    private val YOUTUBE = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
    private val SOUNDCLOUD = setOf("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com", "on.soundcloud.com")

    /** The first link in [text] to a track, album or playlist site Playa plays from (null: there's none). */
    fun playableLink(text: String): String? = Regex("""https?://[^\s"'<>]+""").findAll(text)
        .map { it.value.trimEnd(',', '.', ')', ']', ';') }.firstOrNull { ours(it) }

    private fun ours(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
        return host in YOUTUBE || host in SOUNDCLOUD || host.endsWith(".bandcamp.com")
    }

    fun take(i: Intent?) {
        // Reopened from the recent apps after Playa was closed: that request was answered long ago.
        if (i == null || i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        ask = read(i) ?: return
        // Not again when the screen is made afresh from the same intent.
        i.action = null; i.replaceExtras(null as android.os.Bundle?)
    }

    private fun read(i: Intent): Ask? {
        fun words(k: String) = i.getStringExtra(k)?.trim()?.take(300).orEmpty()
        return when (i.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)?.take(100_000)?.takeIf { it.isNotBlank() }?.let { Ask.Link(it) }
            Intent.ACTION_VIEW -> {
                val u = i.data ?: return null
                when (u.scheme) {
                    "http", "https" -> u.toString().take(4000).takeIf(::ours)?.let { Ask.Link(it) }
                    "content" -> Ask.AudioFile(u)
                    else -> null
                }
            }
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH, MediaStore.INTENT_ACTION_MEDIA_SEARCH, Intent.ACTION_SEARCH -> {
                val q = query(words(SearchManager.QUERY), words(MediaStore.EXTRA_MEDIA_TITLE), words(MediaStore.EXTRA_MEDIA_ARTIST), words(MediaStore.EXTRA_MEDIA_ALBUM))
                // "Play some music": no words. Whatever is in the queue carries on.
                if (q.text.isBlank() && i.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) null
                else Ask.Search(q, play = i.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            }
            // Opened as the phone's music player: what's playing, if something is.
            Intent.ACTION_MAIN -> if (i.hasCategory(Intent.CATEGORY_APP_MUSIC)) Ask.NowPlaying else extras(i)
            "android.intent.action.MUSIC_PLAYER" -> Ask.NowPlaying
            else -> extras(i)
        }
    }

    private fun extras(i: Intent): Ask? = when {
        i.getBooleanExtra(NOW_PLAYING, false) -> Ask.NowPlaying
        i.getBooleanExtra(Releases.EXTRA_RELEASES, false) -> Ask.NewReleases
        else -> i.getStringExtra(LIST)?.takeIf { LIST_KEY.matches(it) }?.let { Ask.OpenList(it, i.getBooleanExtra(PLAY, false)) }
    }
    private val LIST_KEY = Regex("""(pl|sh):\d{1,18}|auto:(most|starred)""")

    fun query(text: String, title: String, artist: String, album: String): SongQuery =
        SongQuery(listOf(title.ifBlank { album }, artist).filter { it.isNotBlank() }.joinToString(" ").ifBlank { text }, title, artist, album)

    /**
     * The library's answer to [q]: the song (best match first), else the album, else everything by
     * the artist; empty if it isn't there. Words with nothing said about them match a title and
     * artist together, a title alone, or an artist.
     */
    fun find(q: SongQuery, songs: List<app.playa.data.Track>): List<app.playa.data.Track> {
        fun n(s: String?) = app.playa.data.Owned.norm(s.orEmpty())
        val title = n(q.title); val artist = n(q.artist); val album = n(q.album); val all = n(q.text)
        fun by(t: app.playa.data.Track) = artist.isEmpty() || n(t.artist).let { it == artist || (it.isNotEmpty() && (artist in it || it in artist)) }
        if (title.isNotEmpty()) 
            // The same version if it's there: "Song (Live)" isn't what "Song" asks for.
            return songs.filter { n(it.title) == title && by(it) }.sortedBy { app.playa.data.Owned.version(it.title) != app.playa.data.Owned.version(q.title) }.take(1)
        if (album.isNotEmpty()) return songs.filter { n(it.album) == album && by(it) }.sortedWith(compareBy({ it.discNo }, { it.trackNo }))
        if (artist.isNotEmpty()) return songs.filter { n(it.artist) == artist }
        if (all.isEmpty()) return emptyList()
        songs.firstOrNull { val t = n(it.title); val a = n(it.artist); t.isNotEmpty() && (all == t + a || all == a + t || all == "$t $a" || all == "$a $t") }?.let { return listOf(it) }
        songs.firstOrNull { n(it.title) == all }?.let { return listOf(it) }
        return songs.filter { n(it.artist) == all }.ifEmpty { songs.filter { n(it.album) == all }.sortedWith(compareBy({ it.discNo }, { it.trackNo })) }
    }
}
