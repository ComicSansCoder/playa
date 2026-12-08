package app.playa.discover

import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import app.playa.PlayaApp
import app.playa.data.Track
import app.playa.online.NetGate
import app.playa.online.Online
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sorts a mix while it plays. The mix starts in YouTube's order at once; meanwhile each track is
 * listened to (a 30-second slice) and its lyrics read, four at a time, next-up first, and after
 * each four the part of the queue not yet played is reordered so the tracks closest to the one
 * the mix started from come first. Nothing is removed. If the queue is changed by hand, the
 * sorting stops and leaves it as it is.
 *
 * Listening to a stream downloads that slice (about half a megabyte), so with Wi-Fi only on and
 * no Wi-Fi only lyrics are used. Files on the phone are always listened to.
 */
@UnstableApi
class SmartMix(private val app: PlayaApp) {
    private var job: Job? = null
    private val sounds = object : LinkedHashMap<String, Sound>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Sound>) = size > 400
    }

    fun stop() { job?.cancel(); job = null }

    /** Starts sorting the tracks queued after the playing one, by closeness to [seed]. */
    fun start(seed: Track) {
        stop()
        if (!app.settings.smartMix.value) return
        val p = app.player
        val edits = p.queueEdits
        val mix = p.queueTracks.drop(p.currentMediaItemIndex + 1).distinctBy { it.key }
        if (mix.size < 3) return
        job = app.scope.launch {
            try { sort(seed, mix, edits) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("Playa", "mix sorting stopped", e) }
        }
    }

    private fun streamsAllowed() = !NetGate.offline && (!app.settings.wifiOnly.value || app.network.unmetered.value)

    private suspend fun sort(seed: Track, mix: List<Track>, edits: Long) {
        val p = app.player
        val seedSound = soundOf(seed)
        val seedWords = wordsOf(seed)
        val sound = HashMap<String, Sound?>(); val words = HashMap<String, String?>()
        for (batch in mix.chunked(4)) {
            coroutineScope {
                batch.map { t -> async { Triple(t.key, soundOf(t), wordsOf(t)) } }.awaitAll()
            }.forEach { (k, s, w) -> sound[k] = s; words[k] = w }
            if (p.queueEdits != edits) { Log.i("Playa", "mix sorting: queue edited, stopped"); return }
            val lyric = if (seedWords != null) Words.similarity(seedWords, words.filterValues { it != null }.mapValues { it.value!! }) else emptyMap()
            val cands = mix.withIndex().filter { it.value.key in sound }.map { (i, t) ->
                MixRanker.Candidate(t.key, t.artist, i, sound[t.key], lyric[t.key])
            }
            // Leave the next track alone when it's about to start.
            val left = p.duration - p.currentPosition
            val after = p.currentMediaItemIndex + if (left in 0..15_000) 1 else 0
            // What's just played (the playing track last) counts when spacing artists.
            val before = p.queueTracks.take(after + 1).takeLast(MixRanker.ARTIST_GAP).map { it.artist }.ifEmpty { listOf(seed.artist) }
            val ranked = MixRanker.order(cands, MixRanker.scores(seedSound, cands), before)
            p.arrange(ranked, after)
        }
        Log.i("Playa", "mix sorted: ${mix.size} tracks, ${sound.values.count { it != null }} listened to, ${words.values.count { it != null }} with lyrics" +
            (if (seedSound == null) ", seed not listened to" else "") + (if (seedWords == null) ", seed has no lyrics" else ""))
    }

    /** What [t] sounds like, or null if it can't be listened to now. */
    private suspend fun soundOf(t0: Track): Sound? {
        val t = app.library.owned(t0) ?: t0
        synchronized(sounds) { sounds[t.key] }?.let { return it }
        if (t.isOnline && !streamsAllowed()) return null
        val s = withContext(Dispatchers.IO) {
            runCatching {
                val pcm = if (!t.isOnline) Slice.decode(online = false) { it.setDataSource(app, Uri.parse(t.uri), null) }
                else {
                    val pick = Online.resolveAudio(t.uri)
                    // Segmented streams can't be read a slice at a time by Android's reader.
                    if (!pick.progressive) null
                    else Slice.decode(online = true) { it.setDataSource(pick.url, mapOf("User-Agent" to NetGate.USER_AGENT)) }
                }
                pcm?.let(SoundMath::analyse)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        } ?: return null
        synchronized(sounds) { sounds[t.key] = s }
        return s
    }

    /** [t]'s lyrics as plain text (null for instrumentals and songs without them). */
    private suspend fun wordsOf(t0: Track): String? {
        val t = app.library.owned(t0) ?: t0
        // YouTube's titles and channel names get in the way of finding the song.
        val look = if (t.isOnline) t.copy(
            artist = t.artist.removeSuffix(" - Topic").trim(),
            title = t.title.replace(Regex("""\s*[(\[][^)\]]*[)\]]"""), "").trim().ifBlank { t.title },
        ) else t
        val l = runCatching { app.lyrics.find(look) }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        if (l.instrumental) return null
        return (l.plain ?: l.lines.joinToString("\n") { it.text }).ifBlank { null }
    }
}
