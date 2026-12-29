package app.playa.data

import kotlin.math.abs

/** Finds the file a backed-up track is now: the same address, or (moved since) the same title, artist and length. */
class Relink(songs: List<Track>) {
    private val keys = songs.mapTo(HashSet()) { it.key }
    private val byName = songs.groupBy { name(it) }
    private fun name(t: Track) = t.title.lowercase() to t.artist.lowercase()

    fun find(t: Track): Track =
        if (t.isOnline || t.key in keys) t
        else byName[name(t)]?.firstOrNull { t.durationMs == 0L || abs(it.durationMs - t.durationMs) < 2500 } ?: t
}
