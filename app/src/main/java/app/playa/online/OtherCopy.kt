package app.playa.online

import app.playa.data.Names
import app.playa.data.Owned
import app.playa.data.Track
import app.playa.importer.SongSearch
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import kotlin.math.abs

/**
 * YouTube plays some songs only to people signed in and over 18, which Playa can't be. The same recording
 * is nearly always somewhere else without that: another upload, SoundCloud, Bandcamp. Only the same
 * recording will do: same title and artist, same kind of version, about the same length.
 */
object OtherCopy {
    /** Nothing else has it. */
    class None(cause: Throwable) : Exception(NONE, cause)
    const val NONE = "YouTube only plays this to people signed in and over 18, and no other copy of it was found."

    /** YouTube says it in more than one way: mostly as "not available", with the reason only in words. */
    fun isAge(e: Throwable) = e is AgeRestrictedContentException ||
        e is ContentNotAvailableException && e.message.orEmpty().let { it.contains("confirm your age", true) || it.contains("age-restricted", true) }

    /**
     * An upload's title as the song's own: without "| Official Audio" at its end, and with words that were
     * starred out ("f*ck", "F***") as [real] has them. These are the songs whose titles get that done to them.
     */
    internal fun plain(title: String, real: String): String {
        val words = real.split(' ')
        return title.replace(TAIL, "").split(' ').joinToString(" ") { w ->
            if ('*' !in w || w.all { it == '*' }) w
            else { val r = Regex(w.split(Regex("""\*+""")).joinToString("""[\p{L}\p{N}]+""") { Regex.escape(it) }, RegexOption.IGNORE_CASE); words.firstOrNull { r.matches(it) } ?: w }
        }
    }
    private val TAIL = Regex("""(?i)\s*[|/•-]\s*(official|audio|video|music|lyrics?|visuali[sz]er|explicit|hd|hq|4k|\s)+$""")

    /** What was found for a track, for as long as Playa runs: its address and the site. */
    private val found = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Source>>()
    /** Tracks with no other copy, and when that was: not searched for again at every skip. */
    private val none = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Told once for each track that plays from elsewhere (set by the app). */
    @Volatile var onFound: (Track, Source) -> Unit = { _, _ -> }

    /** [first] of the track's own address, or if that's age-restricted, of another copy. Blocking. */
    fun <T> of(t: Track, search: (String, Source) -> List<Track> = Online::search, first: (String) -> T): T {
        found[t.key]?.let { (url, _) -> try { return first(url) } catch (e: OfflineException) { throw e } catch (e: Exception) { found.remove(t.key) } }
        try { return first(t.uri) } catch (e: Exception) {
            if (!isAge(e)) throw e
            if (System.currentTimeMillis() - (none[t.key] ?: 0L) < 3600_000L) throw None(e)
            val (artist, title) = Names.stream(t)
            val want = Owned.index(listOf(t.copy(title = title, artist = artist)))
            var unreachable = false
            for (site in listOf(Source.YT_MUSIC, Source.YOUTUBE, Source.SOUNDCLOUD, Source.BANDCAMP)) {
                val hits = try { search(SongSearch.queries(title, artist).first(), site) }
                    catch (x: OfflineException) { throw x } catch (x: Exception) { unreachable = true; continue }
                // A music video is often longer than its song (an intro, credits): second choice, up to 45 seconds apart.
                val others = hits.take(8).filter { it.uri != t.uri }.map { it.copy(title = plain(it.title, title)) }
                val near = others.filter { it.durationMs > 0 && abs(it.durationMs - t.durationMs) <= 45_000 && Owned.match(it.copy(durationMs = t.durationMs), want) != null }
                for (h in (others.filter { Owned.match(it, want) != null } + near).distinct().take(2)) {
                    val got = try { first(h.uri) } catch (x: OfflineException) { throw x } catch (x: Exception) { continue }
                    found[t.key] = h.uri to site; onFound(t, site)
                    return got
                }
            }
            if (!unreachable) none[t.key] = System.currentTimeMillis()
            throw None(e)
        }
    }
}
