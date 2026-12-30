package app.playa.online

import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.Description
import org.schabi.newpipe.extractor.stream.StreamInfo

/** What a video's page says about it: its description, and its chapters if it has any. */
data class About(val text: String, val chapters: List<Chapter>) {
    data class Chapter(val title: String, val ms: Long)

    companion object {
        /** Long enough that you'd want to find your way in it. */
        const val LONG_MS = 10 * 60_000L
        /** "1:02:03" or "4:05", not part of a longer number, date or score. */
        private val TIME = Regex("""(?<![\d:.])(?:(\d{1,2}):)?([0-5]?\d):([0-5]\d)(?![\d:]|\.\d)""")

        /** Whether [url] is on YouTube, the site whose videos have these. */
        fun has(url: String) = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase().let { h -> h == "youtu.be" || h == "youtube.com" || h?.endsWith(".youtube.com") == true }

        /** The times written in [text] and where: only ones inside the video. */
        fun times(text: String, lengthMs: Long): List<Pair<IntRange, Long>> = TIME.findAll(text).mapNotNull { m ->
            val (h, min, s) = m.destructured
            val ms = ((h.ifEmpty { "0" }.toLong() * 60 + min.toLong()) * 60 + s.toLong()) * 1000
            (m.range to ms).takeIf { lengthMs <= 0 || ms < lengthMs }
        }.toList()

        /** Chapters as YouTube reads them from a description: at least three lines with a time each, going up. */
        fun chapters(text: String, lengthMs: Long): List<Chapter> {
            val found = text.lines().mapNotNull { line ->
                val (at, ms) = times(line, lengthMs).firstOrNull() ?: return@mapNotNull null
                val title = line.removeRange(at).replace(Regex("""\(\s*\)|\[\s*]"""), "").trim().trim('-', '–', '—', ':', '|', '•', '.', ' ').trim()
                Chapter(title.ifEmpty { return@mapNotNull null }, ms)
            }
            return if (found.size >= 3 && found.zipWithNext().all { (a, b) -> a.ms < b.ms }) found else emptyList()
        }

        /** Blocking. */
        fun of(url: String, lengthMs: Long): About {
            Online.init(); NetGate.check()
            val info = StreamInfo.getInfo(NewPipe.getServiceByUrl(url), url)
            val d = info.description
            val text = if (d == null) "" else if (d.type() == Description.Type.HTML) android.text.Html.fromHtml(d.content(), android.text.Html.FROM_HTML_MODE_COMPACT).toString() else d.content()
            val clean = text.replace('\u00a0', ' ').trim().take(20_000)
            val own = info.streamSegments.orEmpty().map { Chapter(it.title.orEmpty().trim(), it.startTimeSeconds * 1000L) }.filter { it.title.isNotEmpty() }
            return About(clean, own.ifEmpty { chapters(clean, lengthMs) })
        }
    }
}
