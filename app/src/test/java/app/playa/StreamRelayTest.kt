package app.playa

import app.playa.playback.StreamRelay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** The relay gives libVLC exactly the bytes asked for, and nothing to anyone without the address. */
class StreamRelayTest {
    private val size = 9 * 1024 * 1024 + 123           // more than two of the relay's chunks
    private val data = ByteArray(size) { (it % 251).toByte() }

    /** A site that answers ranges, and drops every [dropEvery]th answer part-way through. */
    private fun site(dropEvery: Int = 0): ServerSocket {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        var n = 0
        thread(isDaemon = true) {
            while (true) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                val drop = dropEvery > 0 && ++n % dropEvery == 0
                thread(isDaemon = true) {
                    c.use {
                        val head = generateSequence { readLine(c) }.takeWhile { it.isNotEmpty() }.toList()
                        val r = head.first { it.startsWith("Range:", true) }.substringAfter('=').split('-')
                        val a = r[0].toInt(); val b = minOf(r[1].toInt(), size - 1)
                        val o = c.getOutputStream()
                        o.write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $a-$b/$size\r\nContent-Length: ${b - a + 1}\r\nContent-Type: audio/webm\r\nConnection: close\r\n\r\n".toByteArray())
                        o.write(data, a, if (drop) (b - a + 1) / 3 else b - a + 1)
                        o.flush()
                    }
                }
            }
        }
        return s
    }

    private fun readLine(c: Socket): String {
        val b = StringBuilder()
        while (true) { val ch = c.getInputStream().read(); if (ch < 0 || ch == '\n'.code) break; if (ch != '\r'.code) b.append(ch.toChar()) }
        return b.toString()
    }

    /** A raw request to the relay: (status line, body). */
    private fun get(address: String, path: String? = null, method: String = "GET", range: String? = null, extra: String = ""): Pair<String, ByteArray> {
        val u = java.net.URI(address)
        Socket(u.host, u.port).use { c ->
            c.soTimeout = 20_000
            c.getOutputStream().write(("$method ${path ?: u.path} HTTP/1.1\r\nHost: x\r\n" + (range?.let { "Range: $it\r\n" } ?: "") + extra + "\r\n").toByteArray())
            val all = c.getInputStream().readBytes()
            val split = (0 until all.size - 3).firstOrNull { all[it] == '\r'.code.toByte() && all[it + 1] == '\n'.code.toByte() && all[it + 2] == '\r'.code.toByte() && all[it + 3] == '\n'.code.toByte() }
                ?: return String(all).substringBefore("\r\n") to ByteArray(0)
            return String(all, 0, split).substringBefore("\r\n") to all.copyOfRange(split + 4, all.size)
        }
    }

    @Test fun wholeAndRanges() {
        val s = site()
        val addr = StreamRelay.address("http://127.0.0.1:${s.localPort}/videoplayback")
        val (st, body) = get(addr)
        assertEquals("HTTP/1.1 200 OK", st)
        assertArrayEquals(data, body)
        val (st2, part) = get(addr, range = "bytes=5000000-")
        assertEquals("HTTP/1.1 206 Partial Content", st2)
        assertArrayEquals(data.copyOfRange(5000000, size), part)
        val (_, small) = get(addr, range = "bytes=10-19")
        assertArrayEquals(data.copyOfRange(10, 20), small)
        assertEquals("HTTP/1.1 416 Range Not Satisfiable", get(addr, range = "bytes=$size-").first)
        s.close()
    }

    @Test fun siteDroppingPartWay() {
        val s = site(dropEvery = 2)
        val addr = StreamRelay.address("http://127.0.0.1:${s.localPort}/videoplayback")
        assertArrayEquals(data, get(addr).second)
        s.close()
    }

    @Test fun onlyItsOwnAddresses() {
        val s = site()
        val addr = StreamRelay.address("http://127.0.0.1:${s.localPort}/videoplayback")
        assertEquals("HTTP/1.1 404 Not Found", get(addr, path = "/" + "0".repeat(32)).first)
        assertEquals("HTTP/1.1 404 Not Found", get(addr, path = java.net.URI(addr).path + "/../x").first)
        assertEquals("HTTP/1.1 405 Method Not Allowed", get(addr, method = "POST").first)
        // Headers past the limit: the connection is just closed.
        assertEquals("", get(addr, extra = "X: " + "a".repeat(10_000) + "\r\n").first)
        // Addresses are long and random.
        val other = StreamRelay.address("http://127.0.0.1:${s.localPort}/videoplayback")
        assertTrue(java.net.URI(addr).path.length == 33 && addr != other)
        s.close()
    }

    /** A site that refuses the address it gave after [good] answers, or from the start. */
    private fun refusing(good: Int): ServerSocket {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        var n = 0
        thread(isDaemon = true) {
            while (true) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                c.use {
                    val head = generateSequence { readLine(c) }.takeWhile { it.isNotEmpty() }.toList()
                    val o = c.getOutputStream()
                    if (n++ >= good) { o.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return@use }
                    val r = head.first { it.startsWith("Range:", true) }.substringAfter('=').split('-')
                    val a = r[0].toInt(); val b = minOf(r[1].toInt(), size - 1)
                    o.write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $a-$b/$size\r\nContent-Length: ${b - a + 1}\r\nConnection: close\r\n\r\n".toByteArray())
                    o.write(data, a, b - a + 1); o.flush()
                }
            }
        }
        return s
    }

    /** An address the site stops honouring, at the start or half way, is replaced without libVLC noticing. */
    @Test fun refusedAddressIsRenewed() {
        val well = site()
        for (good in listOf(0, 1)) {
            val bad = refusing(good)
            var asked = 0
            val addr = StreamRelay.address("http://127.0.0.1:${bad.localPort}/a") { asked++; "http://127.0.0.1:${well.localPort}/b" }
            val (st, body) = get(addr)
            assertEquals("HTTP/1.1 200 OK", st)
            assertArrayEquals(data, body)
            assertEquals(1, asked)
            bad.close()
        }
        // Nothing better to be had: it says so rather than hanging.
        val bad = refusing(0)
        assertEquals("HTTP/1.1 502 Bad Gateway", get(StreamRelay.address("http://127.0.0.1:${bad.localPort}/a")).first)
        bad.close(); well.close()
    }
}
