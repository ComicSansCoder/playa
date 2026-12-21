package app.playa.data

/**
 * Tidier names to show. Files without tags are named after the file, and site uploads often put
 * the artist in the title and decorations after it; neither reads well in a list.
 */
object Names {
    private val TOPIC = Regex("(?i)\\s*-\\s*topic$|vevo$")
    private val OFFICIAL = Regex("(?i)\\s*-\\s*topic$")
    private val DECOR = Regex("""(?i)\s*[(\[][^)\]]*(official|video|audio|lyric|visuali[sz]er|\bhd\b|\bhq\b|\b4k\b|explicit)[^)\]]*[)\]]""")
    /** A part that is only a track number: "02", "2.02", "01-10". */
    private val NUMBER = Regex("""^\d{1,3}([.\-]\d{1,3})?$""")
    /** A track number in front of the title: "02 ", "02. ", "2-03 - ", "1. ". */
    private val LEAD = Regex("""^(\d{1,3}[.\-]\d{1,3}|\d{2,3}|\d{1,3}\.)[\s._\-]+""")

    /** What a stream is shown as: (artist, title), the artist read from "Artist - Song" uploads under someone else's channel. */
    fun stream(t: Track): Pair<String, String> {
        val title = t.title.replace(DECOR, "").trim().ifBlank { t.title }
        val artist = t.artist.replace(TOPIC, "").trim()
        // Only YouTube's own "- Topic" channels are always the artist; VEVO uploads still say "Artist - Song".
        if (OFFICIAL.containsMatchIn(t.artist)) return artist to title
        val parts = title.split(" - ", " – ", " — ", limit = 2).takeIf { it.size == 2 }
            // "Stevie Wonder-Pastime Paradise": one unspaced dash with words on both sides ("Wu-Tang Clan" isn't split).
            ?: title.split('-').takeIf { it.size == 2 && ' ' in it[0].trim() && ' ' in it[1].trim() && !it[0].endsWith(' ') && !it[1].startsWith(' ') }
        if (parts == null || parts[0].isBlank() || parts[1].isBlank()) return artist to title
        return parts[0].trim() to parts[1].trim()
    }

    /** What a track is shown as: (artist, title). Files keep their own tags. */
    fun shown(t: Track): Pair<String, String> = if (t.isOnline) stream(t) else t.artist to t.title

    /**
     * An untagged file's name read as (artist or null, title, track number or 0):
     * "Ye - Donda - 02.02 - Jesus Lord, Pt. 2", "Aphex Twin_Drukqs_01-10_Mt Saint Michel",
     * "03 - Cuss Cuss", "16. Outro", "Artist - Title".
     */
    fun fromFileName(name0: String): Triple<String?, String, Int> {
        val name = name0.substringBeforeLast('.', name0).trim()
        // Underscores stand for the separators when there are no spaced dashes.
        val parts = (if (" - " in name) name.split(" - ") else if ('_' in name && name.count { it == '_' } >= 2) name.split('_') else listOf(name))
            .map { it.trim() }.filter { it.isNotEmpty() }
        val at = parts.indexOfFirst { NUMBER.matches(it) }
        if (at >= 0 && at < parts.size - 1) {
            val no = parts[at].split('.', '-').last().toIntOrNull() ?: 0
            return parts.firstOrNull()?.takeIf { at > 0 } to (parts.drop(at + 1).joinToString(" - ")) to no
        }
        val whole = parts.joinToString(" - ")
        val m = LEAD.find(whole)
        val no = m?.value?.trim(' ', '.', '_', '-')?.split('.', '-')?.last()?.toIntOrNull() ?: 0
        val rest = if (m != null && whole.length > m.value.length) whole.substring(m.value.length) else whole
        val p = rest.split(" - ", limit = 2)
        return if (p.size == 2 && p[0].isNotBlank() && p[1].isNotBlank()) Triple(p[0].trim(), p[1].trim(), no) else Triple(null, rest.trim(), no)
    }
    private infix fun <A, B, C> Pair<A, B>.to(c: C) = Triple(first, second, c)
}
