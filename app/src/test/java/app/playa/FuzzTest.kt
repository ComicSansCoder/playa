package app.playa

import app.playa.tagger.DirectRead
import app.playa.tagger.PicardScript
import app.playa.tagger.TagSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * Throws damaged and hostile input at the parts of Playa that read files from anywhere
 * (DirectRead) and that turn tags into file paths (PicardScript). Seeded, so a failure repeats.
 */
class DirectReadFuzzTest {
    private fun le(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun be(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()
    private fun syncsafe(n: Int) = byteArrayOf(((n shr 21) and 0x7f).toByte(), ((n shr 14) and 0x7f).toByte(), ((n shr 7) and 0x7f).toByte(), (n and 0x7f).toByte())
    private fun ascii(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun id3(frames: ByteArray = ascii("TIT2") + be(6) + byteArrayOf(0, 0, 0) + ascii("Title")) =
        ascii("ID3") + byteArrayOf(3, 0, 0) + syncsafe(frames.size) + frames

    private fun flac(): ByteArray {
        val comment = ascii("TITLE=So What")
        val vorbis = le(4) + ascii("test") + le(1) + le(comment.size) + comment
        val pic = be(3) + be(10) + ascii("image/jpeg") + be(0) + be(1) + be(1) + be(24) + be(0) + be(4) + byteArrayOf(1, 2, 3, 4)
        fun block(type: Int, last: Boolean, b: ByteArray) =
            byteArrayOf(((if (last) 0x80 else 0) or type).toByte(), (b.size shr 16).toByte(), (b.size shr 8).toByte(), b.size.toByte()) + b
        return ascii("fLaC") + block(0, false, ByteArray(34)) + block(4, false, vorbis) + block(6, true, pic)
    }

    private fun wav(): ByteArray {
        val info = ascii("INFO") + ascii("INAM") + le(6) + ascii("Title\u0000")
        val tag = id3()
        val body = ascii("WAVE") + ascii("fmt ") + le(16) + ByteArray(16) + ascii("LIST") + le(info.size) + info + ascii("id3 ") + le(tag.size) + tag
        return ascii("RIFF") + le(body.size) + body
    }

    private fun aiff(): ByteArray {
        val tag = id3()
        val body = ascii("AIFF") + ascii("ID3 ") + be(tag.size) + tag
        return ascii("FORM") + be(body.size) + body
    }

    private fun dsf(): ByteArray {
        val tag = id3()
        val head = ascii("DSD ") + le(28) + le(0) + ByteArray(8) + ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(28).array()
        return head + tag
    }

    private val seeds = mapOf("flac" to ::flac, "mp3" to { id3() + ByteArray(32) }, "wav" to ::wav, "aiff" to ::aiff, "dsf" to ::dsf)

    private fun read(bytes: ByteArray, ext: String): Any? {
        val f = File.createTempFile("fuzz", ".$ext")
        try {
            f.writeBytes(bytes)
            return RandomAccessFile(f, "r").use { DirectRead.read(it.channel, ext)?.let { p -> p.getFirst(org.jaudiotagger.tag.FieldKey.TITLE) to p.cover } }
        } finally { f.delete() }
    }

    @Test fun seedsParse() {
        for ((ext, make) in seeds) {
            val got = read(make(), ext) as Pair<*, *>?
            assertTrue("$ext seed should read", got != null)
            assertTrue("$ext title", (got!!.first as String).startsWith("Title") || got.first == "So What")
        }
    }

    /** Random byte flips, cuts and insertions of size fields. Must never throw, hang or run out of memory. */
    @Test(timeout = 120_000) fun mutations() {
        val rnd = Random(20261208)
        val evil = listOf(0, 1, -1, Int.MAX_VALUE, Int.MIN_VALUE, 0x7fffff, 0x0fffffff, 0xffffff)
        for ((ext, make) in seeds) repeat(1500) {
            val b = make().toMutableList()
            repeat(1 + rnd.nextInt(6)) {
                when (rnd.nextInt(4)) {
                    0 -> { val i = rnd.nextInt(b.size); b[i] = rnd.nextInt(256).toByte() }
                    1 -> { val i = rnd.nextInt(b.size); val v = if (rnd.nextBoolean()) le(evil.random(rnd)) else be(evil.random(rnd)); for (k in v.indices) if (i + k < b.size) b[i + k] = v[k] }
                    2 -> { val cut = rnd.nextInt(b.size); while (b.size > cut && b.size > 1) b.removeAt(b.size - 1) }
                    else -> { val i = rnd.nextInt(b.size); repeat(rnd.nextInt(8)) { b.add(i, rnd.nextInt(256).toByte()) } }
                }
            }
            read(b.toByteArray(), ext)   // any result is fine; an exception or Error escaping is not
        }
    }

    /** A 4 GB ID3 chunk claimed by a 100-byte WAV: must not allocate 64 MB per read. */
    @Test(timeout = 5_000) fun hugeClaimedChunk() {
        val head = ascii("ID3") + byteArrayOf(4, 0, 0) + syncsafe(0x0fffffff)
        val body = ascii("WAVE") + ascii("id3 ") + le(-1) + head
        val free = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        repeat(50) { read(ascii("RIFF") + le(body.size) + body, "wav") }
        val after = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        assertTrue("reads should stay small", after - free < 256L shl 20)
    }

    /** FLAC comment block claiming 2^31 comments used to loop two billion times. */
    @Test(timeout = 5_000) fun hugeCommentCount() {
        val vorbis = le(0) + le(Int.MAX_VALUE)
        val bytes = ascii("fLaC") + byteArrayOf(0x84.toByte(), 0, 0, vorbis.size.toByte()) + vorbis
        val got = read(bytes, "flac") as Pair<*, *>?
        assertEquals("", got?.first)
    }

    @Test fun unknownFormat() = assertNull(read(ByteArray(100), "ogg"))
}

class PicardScriptFuzzTest {
    private val base = TagSet(title = "So What", artist = "Miles Davis", album = "Kind of Blue", albumArtist = "Miles Davis", date = "1959", track = 1)
    private val pieces = listOf("$", "(", ")", ",", "%", "\\", "/", "..", ".", "%title%", "%artist%", "%album%", "%tracknumber%",
        "\$if(", "\$if2(", "\$left(", "\$num(", "\$gt(", "\$replace(", "\$upper(", "\$noop(", "\$nope(", "a", " ", "\n", ":", "*", "?", "\"", "|", "\u0000", "1", "-3")

    private fun checkPath(out: String, input: String) {
        assertFalse("starts with / : $input", out.startsWith("/"))
        for (seg in out.split('/')) {
            assertTrue("empty segment from: $input -> $out", seg.isNotEmpty())
            assertFalse("dot segment from: $input -> $out", seg == "." || seg == ".." || seg.endsWith("."))
            assertFalse("bad character from: $input -> $out", seg.any { it in "\\:*?\"<>|" || it.isISOControl() })
            assertTrue("segment too long", seg.length <= 150)
        }
    }

    /** Random scripts: never throw, and whatever comes out is a safe relative path. */
    @Test(timeout = 60_000) fun randomScripts() {
        val rnd = Random(1959)
        repeat(20_000) {
            val script = buildString { repeat(1 + rnd.nextInt(25)) { append(pieces.random(rnd)) } }
            val out = PicardScript.render(script, base)
            if (out.isNotEmpty()) checkPath(out, script)
        }
    }

    /** Hostile tag values (MusicBrainz is editable by anyone) can't climb out of the library or make folders. */
    @Test fun hostileValues() {
        val nasty = listOf("../../etc", "..", "a/../../b", "\\..\\x", "/abs", "C:\\x", "con.", "x\u0000y", "....//....//", ".", "a".repeat(400))
        for (v in nasty) {
            val t = base.copy(title = v, artist = v, album = v, albumArtist = v)
            val out = PicardScript.render(app.playa.data.Settings.DEFAULT_SCRIPT, t)
            if (out.isNotEmpty()) checkPath(out, v)
            assertTrue("a value must not add folders: $v -> $out", out.count { it == '/' } <= 2)
        }
    }
}

class SmallChecksTest {
    @Test fun extractorVersions() {
        assertTrue(app.playa.online.ExtractorCheck.isNewer("v0.28.0", "v0.27.1"))
        assertTrue(app.playa.online.ExtractorCheck.isNewer("v0.27.10", "v0.27.9"))
        assertFalse(app.playa.online.ExtractorCheck.isNewer("v0.27.1", "v0.27.1"))
        assertFalse(app.playa.online.ExtractorCheck.isNewer("v0.26.0", "v0.27.1"))
        assertFalse(app.playa.online.ExtractorCheck.isNewer("nightly", "v0.27.1"))
    }

    /** Under an artist's heading, a track shows only who else is on it. */
    @Test fun featuringArtists() {
        val f: (String, String) -> String? = { a, b -> app.playa.ui.featuring(a, b) }
        assertNull(f("Burial", "Burial"))
        assertNull(f("burial", "Burial"))
        // YouTube's "- Topic" channels are the same artist.
        assertNull(f("Horace Andy - Topic", "Horace Andy"))
        assertEquals("Horace Andy", f("Horace Andy - Topic", "Massive Attack"))
        assertEquals("Four Tet", f("Burial & Four Tet", "Burial"))
        assertEquals("Drake", f("Rihanna feat. Drake", "Rihanna"))
        assertEquals("Kendrick Lamar", f("SZA, Kendrick Lamar", "SZA"))
        assertEquals("Lowell", f("Lowell", "Low"))
        assertEquals("Four Tet & Burial", f("Four Tet & Burial", "Burial"))
    }

    /** Swiping a queue entry to "play next" lands it right after the playing one, from either side. */
    @Test fun queuePlayNext() {
        fun move(q: List<String>, at: Int, cur: Int): List<String> {
            val to = app.playa.ui.nextSlot(at, cur)
            val m = q.toMutableList(); val x = m.removeAt(at); m.add(to, x); return m
        }
        val q = listOf("a", "b", "c", "d", "e")
        // Playing "b" (1): "e" moves up to after it.
        assertEquals(listOf("a", "b", "e", "c", "d"), move(q, 4, 1))
        // Playing "d" (3): "a" moves down to after it.
        assertEquals(listOf("b", "c", "d", "a", "e"), move(q, 0, 3))
        // Already next: unchanged.
        assertEquals(q, move(q, 2, 1))
    }

    /** Restored backups only bring back entries shaped like Playa's own. */
    @Test fun backupEntries() {
        val b = app.playa.data.Backup
        assertTrue(b.sane("web:https://www.youtube.com/watch?v=x", "https://www.youtube.com/watch?v=x"))
        assertTrue(b.sane("local:content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fa.flac",
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fa.flac"))
        assertFalse(b.sane("local:file:///data/data/app.playa/databases/music.db", "file:///data/data/app.playa/databases/music.db"))
        assertFalse(b.sane("local:content://evil.provider/x.mkv", "content://evil.provider/x.mkv"))
        assertFalse(b.sane("web:smb://nas/x", "smb://nas/x"))
        assertFalse(b.sane("web:https://a", "https://b"))
    }
}
