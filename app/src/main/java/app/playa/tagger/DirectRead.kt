package app.playa.tagger

import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.id3.ID3v22Tag
import org.jaudiotagger.tag.id3.ID3v23Tag
import org.jaudiotagger.tag.id3.ID3v24Tag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Tags read from a file: text by field, and the embedded front cover if there is one. */
interface Peeked {
    fun getFirst(k: FieldKey): String
    val cover: ByteArray?
}

/** A jaudiotagger tag seen as [Peeked]. */
class TagPeek(private val tag: Tag) : Peeked {
    override fun getFirst(k: FieldKey): String = runCatching { tag.getFirst(k) }.getOrNull().orEmpty()
    override val cover: ByteArray? get() = runCatching { tag.firstArtwork?.binaryData }.getOrNull()
}

/**
 * Reads tags from an already-open file. Android won't let an app reopen a document's descriptor
 * by path (/proc/self/fd/N), and jaudiotagger only reads by path, so the containers are walked
 * here: FLAC's comment and picture blocks, an ID3 tag at the start (MP3) or in a chunk (WAV,
 * AIFF, DSF), and WAV's INFO list. ID3 frames are still decoded by jaudiotagger.
 * Returns null for other formats (the caller copies the file instead).
 */
object DirectRead {
    /**
     * Files come from anywhere (Soulseek, downloads), so every size in them is a claim: reads
     * never go past the end of the file, and a damaged or hostile file gives null, not a crash.
     */
    fun read(ch: FileChannel, ext: String): Peeked? = try {
        when (ext) {
            "flac" -> flac(ch)
            "mp3" -> id3At(ch, 0)?.let(::TagPeek)
            "wav" -> wav(ch)
            "aif", "aiff", "aifc" -> aiff(ch)
            "dsf" -> dsf(ch)
            else -> null
        }
    } catch (e: Exception) { null }

    /** Up to [n] bytes at [pos], never more than the file holds from there. */
    private fun bytes(ch: FileChannel, pos: Long, n: Int): ByteBuffer {
        val left = (ch.size() - pos).coerceAtLeast(0)
        val b = ByteBuffer.allocate(minOf(n.toLong().coerceAtLeast(0), left).toInt())
        var p = pos
        while (b.hasRemaining()) { val r = ch.read(b, p); if (r <= 0) break; p += r }
        b.flip(); return b
    }

    private fun id(b: ByteBuffer, at: Int) = String(ByteArray(4) { b.get(at + it) }, Charsets.ISO_8859_1)

    /** An ID3v2 tag starting at [pos], or null. */
    private fun id3At(ch: FileChannel, pos: Long, max: Long = Long.MAX_VALUE): Tag? {
        val h = bytes(ch, pos, 10)
        if (h.limit() < 10 || id(h, 0).take(3) != "ID3") return null
        val size = ((h.get(6).toInt() and 0x7f) shl 21) or ((h.get(7).toInt() and 0x7f) shl 14) or ((h.get(8).toInt() and 0x7f) shl 7) or (h.get(9).toInt() and 0x7f)
        val total = (10L + size + if (h.get(5).toInt() and 0x10 != 0) 10 else 0).coerceAtMost(max).coerceAtMost(64L * 1024 * 1024).toInt()
        val buf = bytes(ch, pos, total)
        return when (h.get(3).toInt()) {
            2 -> ID3v22Tag(buf, "")
            3 -> ID3v23Tag(buf, "")
            else -> ID3v24Tag(buf, "")
        }
    }

    private fun wav(ch: FileChannel): Peeked? {
        val head = bytes(ch, 0, 12)
        if (head.limit() < 12 || id(head, 0) != "RIFF" || id(head, 8) != "WAVE") return null
        var pos = 12L
        var id3: Tag? = null
        val info = HashMap<String, String>()
        val end = ch.size()
        while (pos + 8 <= end) {
            val c = bytes(ch, pos, 8).order(ByteOrder.LITTLE_ENDIAN)
            val cid = id(c, 0); val size = c.getInt(4).toLong() and 0xffffffffL
            when {
                cid.equals("id3 ", true) -> id3 = runCatching { id3At(ch, pos + 8, size) }.getOrNull() ?: id3
                cid == "LIST" && size in 4..1_000_000 -> {
                    val l = bytes(ch, pos + 8, size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                    if (id(l, 0) == "INFO") {
                        var p = 4
                        while (p + 8 <= l.limit()) {
                            val k = id(l, p); val n = l.getInt(p + 4)
                            if (n < 0 || p + 8 + n > l.limit()) break
                            info[k] = String(ByteArray(n) { l.get(p + 8 + it) }, Charsets.UTF_8).trimEnd('\u0000').trim()
                            p += 8 + n + (n and 1)
                        }
                    }
                }
            }
            pos += 8 + size + (size and 1)
        }
        val tag = id3?.let(::TagPeek)
        if (info.isEmpty()) return tag
        val infoKeys = mapOf(FieldKey.TITLE to "INAM", FieldKey.ARTIST to "IART", FieldKey.ALBUM to "IPRD", FieldKey.YEAR to "ICRD",
            FieldKey.TRACK to "ITRK", FieldKey.GENRE to "IGNR", FieldKey.ALBUM_ARTIST to "IAAR")
        // ID3 first (it holds more, such as MusicBrainz IDs); INFO fills the gaps.
        return object : Peeked {
            override fun getFirst(k: FieldKey) = tag?.getFirst(k)?.takeIf { it.isNotBlank() } ?: infoKeys[k]?.let { info[it] }.orEmpty()
            override val cover get() = tag?.cover
        }
    }

    private fun aiff(ch: FileChannel): Peeked? {
        val head = bytes(ch, 0, 12)
        if (head.limit() < 12 || id(head, 0) != "FORM") return null
        var pos = 12L
        val end = ch.size()
        while (pos + 8 <= end) {
            val c = bytes(ch, pos, 8)
            val size = c.getInt(4).toLong() and 0xffffffffL
            if (id(c, 0).equals("ID3 ", true)) return id3At(ch, pos + 8, size)?.let(::TagPeek)
            pos += 8 + size + (size and 1)
        }
        return null
    }

    private fun dsf(ch: FileChannel): Peeked? {
        val h = bytes(ch, 0, 28).order(ByteOrder.LITTLE_ENDIAN)
        if (h.limit() < 28 || id(h, 0) != "DSD ") return null
        val meta = h.getLong(20)
        return if (meta <= 0) null else id3At(ch, meta)?.let(::TagPeek)
    }

    private val VORBIS = mapOf(
        FieldKey.TITLE to listOf("TITLE"), FieldKey.ARTIST to listOf("ARTIST"), FieldKey.ALBUM to listOf("ALBUM"),
        FieldKey.ALBUM_ARTIST to listOf("ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST"), FieldKey.YEAR to listOf("DATE", "YEAR", "ORIGINALDATE"),
        FieldKey.TRACK to listOf("TRACKNUMBER"), FieldKey.DISC_NO to listOf("DISCNUMBER"), FieldKey.TRACK_TOTAL to listOf("TRACKTOTAL", "TOTALTRACKS"),
        FieldKey.DISC_TOTAL to listOf("DISCTOTAL", "TOTALDISCS"), FieldKey.GENRE to listOf("GENRE"),
        FieldKey.MUSICBRAINZ_TRACK_ID to listOf("MUSICBRAINZ_TRACKID"), FieldKey.MUSICBRAINZ_RELEASEID to listOf("MUSICBRAINZ_ALBUMID"),
        FieldKey.MUSICBRAINZ_RELEASE_GROUP_ID to listOf("MUSICBRAINZ_RELEASEGROUPID"), FieldKey.MUSICBRAINZ_ARTISTID to listOf("MUSICBRAINZ_ARTISTID"),
        FieldKey.MUSICBRAINZ_RELEASEARTISTID to listOf("MUSICBRAINZ_ALBUMARTISTID"),
        FieldKey.LYRICS to listOf("LYRICS", "UNSYNCEDLYRICS"),
    )

    private fun flac(ch: FileChannel): Peeked? {
        var pos = 0L
        // Some FLAC files carry an ID3 tag in front; skip it.
        val h0 = bytes(ch, 0, 10)
        if (h0.limit() == 10 && id(h0, 0).take(3) == "ID3") {
            val size = ((h0.get(6).toInt() and 0x7f) shl 21) or ((h0.get(7).toInt() and 0x7f) shl 14) or ((h0.get(8).toInt() and 0x7f) shl 7) or (h0.get(9).toInt() and 0x7f)
            pos = 10L + size
        }
        if (id(bytes(ch, pos, 4), 0) != "fLaC") return null
        pos += 4
        val comments = HashMap<String, String>()
        var picture: ByteArray? = null
        var front = false
        while (true) {
            val bh = bytes(ch, pos, 4)
            if (bh.limit() < 4) break
            val last = bh.get(0).toInt() and 0x80 != 0
            val type = bh.get(0).toInt() and 0x7f
            val len = ((bh.get(1).toInt() and 0xff) shl 16) or ((bh.get(2).toInt() and 0xff) shl 8) or (bh.get(3).toInt() and 0xff)
            if (type == 4) {
                val b = bytes(ch, pos + 4, len).order(ByteOrder.LITTLE_ENDIAN)
                val vendor = b.getInt(0)
                if (vendor < 0 || 8L + vendor > b.limit()) { pos += 4 + len; if (last) break else continue }
                var p = 4 + vendor
                val n = b.getInt(p); p += 4
                // The count is a claim too: stop at the end of the block, not after n turns.
                var k = 0
                while (k++ < n) {
                    if (p + 4 > b.limit()) break
                    val l = b.getInt(p); p += 4
                    if (l < 0 || p + l > b.limit()) break
                    val s = String(ByteArray(l) { b.get(p + it) }, Charsets.UTF_8); p += l
                    val eq = s.indexOf('=')
                    if (eq > 0) comments.putIfAbsent(s.substring(0, eq).uppercase(), s.substring(eq + 1))
                }
            } else if (type == 6 && !front) {
                val b = bytes(ch, pos + 4, len)
                var p = 0
                val ptype = b.getInt(p); p += 4
                p += 4 + b.getInt(p)            // MIME type
                p += 4 + b.getInt(p)            // description
                p += 16                          // width, height, depth, colours
                val dl = b.getInt(p); p += 4
                if (dl > 0 && p + dl <= b.limit()) { picture = ByteArray(dl) { b.get(p + it) }; front = ptype == 3 }
            }
            pos += 4 + len
            if (last || type == 127) break
        }
        val cover = picture
        return object : Peeked {
            override fun getFirst(k: FieldKey) = VORBIS[k]?.firstNotNullOfOrNull { comments[it]?.takeIf { v -> v.isNotBlank() } }.orEmpty()
            override val cover get() = cover
        }
    }
}
