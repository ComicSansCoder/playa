package app.playa.tagger

import android.net.Uri
import app.playa.data.MusicDao
import app.playa.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * What tagging a file would do: the tags MusicBrainz suggests ([tags], null if nothing was found),
 * whether the match is near certain, and where the naming script would put the file.
 */
data class Proposal(val track: Track, val old: TagSet, val tags: TagSet?, val certain: Boolean, val note: String, val target: String?,
    /** Tracks on the release this matched as an album (0: matched as a single track). */
    val albumTracks: Int = 0)

/** "Tagging 24/25 tracks from Kind of Blue": how many of an album's tracks are being tagged, of how many it has (0: not known). */
fun taggingLine(album: String, have: Int, of: Int): String =
    "Tagging " + (if (of > 0) "$have/$of" else "$have") + (if ((if (of > 0) of else have) == 1) " track" else " tracks") + (if (album.isBlank()) "" else " from $album")

/** An album's length from its tags alone: every disc's track total, if each is known (else 0). */
fun tracksOn(tags: List<TagSet>): Int {
    val byDisc = tags.groupBy { it.disc ?: 1 }.mapValues { (_, t) -> t.firstNotNullOfOrNull { it.trackTotal } ?: return 0 }
    val discs = tags.firstNotNullOfOrNull { it.discTotal } ?: 1
    return if (byDisc.size >= discs) byDisc.values.sum() else 0
}

/**
 * Matches files with MusicBrainz. Used two ways:
 *  - when Playa starts, for files that arrived since last time: near-certain matches are written
 *    straight away, the rest are only noted in the log;
 *  - "Tag untagged files" in Settings: every file without a MusicBrainz ID gets a proposal, and
 *    nothing is written until the user ticks proposals and saves.
 *
 * A folder of three or more files is matched as one album; anything else track by track.
 * When a file names its album it must land on that album (not a compilation it's also on), and
 * among equal matches the original release wins over reissues.
 */
class AutoTagger(
    private val mb: MusicBrainz,
    private val writer: TagWriter,
    private val dao: MusicDao,
    private val script: () -> String,
    private val folder: () -> String,
    /** Told of each file written: its old address and its new one. */
    private val onWritten: (String, String) -> Unit = { _, _ -> },
    /** Told what automatic tagging is on, album by album. */
    private val onAlbum: (String) -> Unit = {},
) {
    private class File(val track: Track, val tags: TagSet)

    /** Files among [tracks] with no MusicBrainz ID, with the tags they have. Reads 4 at a time. */
    suspend fun untagged(tracks: List<Track>, progress: (Int, Int) -> Unit = { _, _ -> }): List<Pair<Track, TagSet>> = coroutineScope {
        val gate = Semaphore(4)
        val done = AtomicInteger()
        tracks.map { t ->
            async(Dispatchers.IO) {
                val tags = gate.withPermit { runCatching { writer.read(Uri.parse(t.uri)).tags }.getOrNull() }
                progress(done.incrementAndGet(), tracks.size)
                tags?.takeIf { it.mbRecordingId.isNullOrBlank() }?.let { t to it }
            }
        }.awaitAll().filterNotNull()
    }

    /** Keys of the tracks among [tracks] whose files have no MusicBrainz ID. */
    suspend fun untaggedKeys(tracks: List<Track>): Set<String> = untagged(tracks).mapTo(HashSet()) { it.first.key }

    /** Proposals for [files0]. [lenient] also proposes likely (not certain) matches, for review. */
    suspend fun propose(files0: List<Pair<Track, TagSet>>, lenient: Boolean, progress: (String) -> Unit = {}): List<Proposal> {
        val files = files0.map { File(it.first, it.second) }
        val groups = files.groupBy { it.track.folder }.values.toList()
        // A few folders at a time: MusicBrainz takes one question a second, but there's no need to
        // sit out each answer before asking the next. A search made meanwhile goes first.
        val gate = Semaphore(4)
        val at = AtomicInteger()
        return withContext(MusicBrainz.Background) {
            groups.map { group ->
                async {
                    gate.withPermit {
                        progress("Matching ${at.incrementAndGet()} of ${groups.size}: ${group.first().track.album ?: group.first().track.title}")
                        val album = if (group.size >= 3) orNull { matchAlbum(group, lenient) } else null
                        album ?: group.map { f -> orNull { matchOne(f, lenient) } ?: none(f, "MusicBrainz didn't answer") }
                    }
                }
            }.awaitAll().flatten()
        }
    }

    private suspend fun <T> orNull(f: suspend () -> T?): T? = try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }

    /** Auto-tagging on launch: writes near-certain matches for [fresh] files. Returns log lines. */
    suspend fun run(fresh: List<Track>): List<String> {
        val files = untagged(fresh.filter { it.uri !in writer.written })
        if (files.isEmpty()) return emptyList()
        val found = propose(files, lenient = false)
        val albums = found.filter { it.certain && it.albumTracks > 0 }.groupBy { it.tags?.mbReleaseId }
        val told = HashSet<String?>()
        return found.map { p ->
            val id = p.tags?.mbReleaseId
            albums[id]?.takeIf { p.certain && p.albumTracks > 0 && told.add(id) }?.let { onAlbum(taggingLine(p.tags?.album.orEmpty(), it.size, p.albumTracks)) }
            if (p.certain && p.tags != null) apply(p, true) else "?  ${p.track.artist} – ${p.track.title}: ${p.note}, left as is"
        }
    }

    /** Writes [p]: tags, the cover if [cover], then rename and move. Returns a log line. */
    suspend fun apply(p: Proposal, cover: Boolean): String {
        val tags = p.tags ?: return "?  ${p.track.title}: no match"
        val art = if (!cover) null else mb.cover(tags)
        return try {
            // Once begun it is finished: stopped between moving the file and telling the playlists, they'd lose the song.
            val path = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                val out = writer.write(Uri.parse(p.track.uri), tags.copy(genre = tags.genre.ifBlank { p.old.genre }), art, script(), folder())
                // A moved file has a new address: playlists, history and stars follow it.
                out.moved?.let { n -> dao.rekey(p.track.key, p.track.copy(key = "local:$n", uri = n.toString(), artUri = n.toString())) }
                onWritten(p.track.uri, (out.moved ?: p.track.uri).toString())
                out.path
            }
            "✓  ${tags.artist} – ${tags.title} → $path"
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { "✗  ${p.track.title}: ${e.message ?: e.javaClass.simpleName}" }
    }

    private fun target(f: File, tags: TagSet) = runCatching {
        val ext = f.track.uri.substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 } ?: "flac"
        TagWriter.plan(script(), tags, writer.rootName(folder()), ext).let { it.first + it.second }
    }.getOrNull()

    private fun none(f: File, why: String) = Proposal(f.track, f.tags, null, false, why, null)

    /** Matches [group] (one folder) to one release; null if no release fits well enough. */
    private suspend fun matchAlbum(group: List<File>, lenient: Boolean): List<Proposal>? {
        val album = group.map { it.tags.album.ifBlank { it.track.album ?: "" } }.filter { it.isNotBlank() }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: return null
        val artist = group.map { it.tags.albumArtist.ifBlank { it.tags.artist }.ifBlank { it.track.artist } }.groupingBy { it }.eachCount().maxBy { it.value }.key
        val releases = mb.searchReleases(album, artist.takeUnless { it == "Unknown artist" } ?: "", group.size)
        // Strong matches only; among them the original release before reissues.
        val candidates = releases.filter { it.score >= (if (lenient) 75 else 90) && it.trackCount >= group.size && MusicBrainz.similarity(album, it.title) >= 0.6 }
            .take(5).sortedBy { it.date.ifBlank { "9999" } }
        var best: Pair<List<ReleaseTrack>, Double>? = null
        var bestRelease: ReleaseMatch? = null
        var total = 0
        for (rel in candidates) {
            val tracks = runCatching { mb.releaseTracks(rel.id) }.getOrNull() ?: continue
            val pairs = group.indices.flatMap { f -> tracks.indices.map { t -> Triple(f, t, score(group[f], tracks[t])) } }.sortedByDescending { it.third }
            val usedF = mutableSetOf<Int>(); val usedT = mutableSetOf<Int>()
            val chosen = arrayOfNulls<ReleaseTrack>(group.size)
            var worst = 1.0
            for ((f, t, s) in pairs) {
                if (f in usedF || t in usedT) continue
                usedF += f; usedT += t; chosen[f] = tracks[t]; worst = minOf(worst, s)
            }
            if (chosen.any { it == null }) continue
            if (worst >= 0.75 && rel.score >= 90) { best = chosen.map { it!! } to worst; bestRelease = rel; total = tracks.size; break }
            if (lenient && worst >= 0.5 && (best == null || worst > best.second)) { best = chosen.map { it!! } to worst; bestRelease = rel; total = tracks.size }
        }
        val (tracks, worst) = best ?: return null
        val rel = bestRelease!!
        val certain = worst >= 0.75 && rel.score >= 90
        val note = (if (certain) "album match" else "likely album match (%.0f%%)".format(worst * 100)) + " · ${rel.title} ${rel.date.take(4)} ${rel.country}".trimEnd()
        return group.mapIndexed { i, f -> Proposal(f.track, f.tags, tracks[i].tags, certain, note, target(f, tracks[i].tags), total) }
    }

    private suspend fun matchOne(f: File, lenient: Boolean): Proposal {
        val title = f.tags.title.ifBlank { f.track.title }
        val artist = f.tags.artist.ifBlank { f.track.artist }.takeUnless { it == "Unknown artist" } ?: ""
        if (artist.isBlank()) return none(f, "no artist to search by")
        val matches = mb.searchRecordings(title, artist, f.tags.album)
        val len = f.track.durationMs
        fun fits(m: RecordingMatch, strict: Boolean) =
            m.score >= (if (strict) 95 else 80) &&
                MusicBrainz.similarity(title, m.tags.title) >= (if (strict) 0.9 else 0.7) &&
                MusicBrainz.similarity(artist, m.tags.artist) >= (if (strict) 0.8 else 0.6) &&
                (len <= 0 || m.lengthMs <= 0 || abs(len - m.lengthMs) <= (if (strict) 3000 else 8000)) &&
                // A file that names its album must land on that album, not a compilation it's also on.
                (f.tags.album.isBlank() || MusicBrainz.similarity(f.tags.album, m.tags.album) >= (if (strict) 0.8 else 0.6))
        val order = compareByDescending<RecordingMatch> { m -> if (f.tags.album.isBlank()) 0.0 else Math.round(MusicBrainz.similarity(f.tags.album, m.tags.album) * 10) / 10.0 }
            .thenBy { m -> m.tags.date.ifBlank { "9999" } }
        matches.filter { fits(it, true) }.sortedWith(order).firstOrNull()?.let {
            return Proposal(f.track, f.tags, it.tags, true, "track match · ${it.releaseInfo}", target(f, it.tags))
        }
        if (lenient) matches.filter { fits(it, false) }.sortedWith(order).firstOrNull()?.let {
            return Proposal(f.track, f.tags, it.tags, false, "likely track match (${it.score}%) · ${it.releaseInfo}", target(f, it.tags))
        }
        return none(f, "no certain match")
    }

    private fun score(f: File, t: ReleaseTrack): Double {
        val title = MusicBrainz.similarity(f.tags.title.ifBlank { f.track.title }, t.tags.title)
        val fLen = f.track.durationMs
        val len = if (fLen > 0 && t.lengthMs > 0) (1.0 - abs(fLen - t.lengthMs) / 10_000.0).coerceAtLeast(0.0) else 0.5
        val no = if (f.tags.track != null && f.tags.track == t.tags.track) 1.0 else 0.0
        return 0.65 * title + 0.2 * len + 0.15 * no
    }
}
