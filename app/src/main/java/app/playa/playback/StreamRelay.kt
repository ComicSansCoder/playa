package app.playa.playback

import app.playa.online.NetGate
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Streams reach libVLC through here rather than libVLC's own web client. YouTube answers libVLC's
 * requests only after about 30 seconds, but answers OkHttp at once, so libVLC is handed a local
 * address and this fetches the stream with OkHttp, a few megabytes at a time, through [NetGate].
 *
 * It listens on the phone's loopback address only. Other apps on the phone can reach that, so
 * every stream gets its own unguessable address (128 random bits), and nothing else is served:
 * no other paths, no methods but GET and HEAD, short request headers, a few connections at once.
 */
object StreamRelay {
    private const val CHUNK = 4L shl 20          // bytes asked of the site per request
    private const val MAX_HEAD = 8 * 1024        // request line and headers from libVLC
    private const val TTL = 6 * 3600_000L        // the site's addresses expire after about six hours
    private const val RETRIES = 4

    /** [url] is replaced if the site stops honouring it and [renew] gives another for the same file. */
    private class Stream(@Volatile var url: String, val at: Long, val renew: () -> String?, val tee: StreamCache.Tee?) { @Volatile var total = -1L }
    private val random = SecureRandom()
    private val streams = object : LinkedHashMap<String, Stream>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stream>?) = (size > 32).also { if (it) eldest?.value?.tee?.close() }
    }
    private val pool = ThreadPoolExecutor(0, 12, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "stream-relay").apply { isDaemon = true }
    }
    private var server: ServerSocket? = null

    /**
     * A local address that plays [url] (an http(s) address already checked by the player). What
     * passes through goes to [tee] too, which caches the song once all of it has.
     */
    @Synchronized fun address(url: String, tee: StreamCache.Tee? = null, renew: () -> String? = { null }): String {
        val s = server ?: start()
        val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        synchronized(streams) { streams[token] = Stream(url, System.currentTimeMillis(), renew, tee) }
        return "http://127.0.0.1:${s.localPort}/$token"
    }

    /** Another song is playing: the parts of earlier ones that never came whole are given up. */
    fun forgetParts(playing: String?) = synchronized(streams) { streams.forEach { (token, s) -> if (playing?.endsWith("/$token") != true) s.tee?.close() } }

    private fun start(): ServerSocket {
        val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread({
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { Thread.sleep(200); continue }
                try { pool.execute { serve(c) } } catch (e: RejectedExecutionException) { runCatching { c.close() } }
            }
        }, "stream-relay-accept").apply { isDaemon = true }.start()
        return s
    }

    private fun serve(sock: Socket) = sock.use<Socket, Unit> {
        try {
            sock.soTimeout = 15_000
            val head = readHead(sock.getInputStream()) ?: return
            val lines = head.split("\r\n")
            val req = lines[0].split(' ')
            val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
            if (req.size != 3 || req[0] !in setOf("GET", "HEAD")) return status(out, "405 Method Not Allowed")
            val stream = synchronized(streams) { streams[req[1].removePrefix("/")] }
            if (stream == null || System.currentTimeMillis() - stream.at > TTL) return status(out, "404 Not Found")
            val range = lines.drop(1).firstOrNull { it.startsWith("range:", ignoreCase = true) }?.substringAfter(':')?.trim()
            val m = range?.let { Regex("bytes=(\\d{1,15})-(\\d{0,15})").matchEntire(it) }
            relay(stream, out, m?.groupValues?.get(1)?.toLong() ?: 0L, m?.groupValues?.get(2)?.toLongOrNull(), ranged = m != null, head = req[0] == "HEAD")
        } catch (e: Exception) {
            // libVLC went away (a skip, a stop) or the site failed: the connection just ends.
        } catch (e: Error) {
            // Out of stack or memory in this one request (an odd page in the extractor): the song fails, not the app.
            android.util.Log.e("Playa", "stream relay", e)
        }
    }

    /** Request line and headers, up to the blank line; null if too long or cut short. */
    private fun readHead(input: InputStream): String? {
        val b = StringBuilder()
        while (b.length < MAX_HEAD) {
            val c = input.read(); if (c < 0) return null
            b.append(c.toChar())
            if (b.endsWith("\r\n\r\n")) return b.toString().trimEnd()
        }
        return null
    }

    private fun status(out: OutputStream, s: String) {
        out.write("HTTP/1.1 $s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
    }

    /**
     * A site's server that doesn't answer in a few seconds isn't going to: better to try again, or
     * another address, than to leave libVLC waiting until it gives the track up.
     */
    private val client by lazy { NetGate.client.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).build() }

    private fun fetch(url: String, from: Long, to: Long) = client.newCall(
        okhttp3.Request.Builder().url(url).header("User-Agent", NetGate.USER_AGENT).header("Range", "bytes=$from-$to").build()
    ).execute()

    /**
     * The first answer for a connection. A refusal or a dropped connection is tried again: the same
     * address once more, then a new one. Nothing has gone to libVLC yet, so it never notices.
     */
    private fun opened(s: Stream, from: Long, to: Long): okhttp3.Response {
        var attempt = 0
        while (true) {
            val r = try { fetch(s.url, from, to) } catch (e: app.playa.online.OfflineException) { throw e } catch (e: IOException) { if (attempt >= 3) throw e; null }
            if (r != null && (r.code == 206 || r.code == 416 || attempt >= 3)) return r
            // No answer, or a refusal: that server or address is no good, so ask for another at once.
            val refused = r == null || r.code in 400..499
            r?.close()
            android.util.Log.w("Playa", "stream: ${r?.code ?: "no answer"} from the site, trying again")
            if (refused || attempt == 1) renewed(s) else Thread.sleep(250)
            attempt++
        }
    }

    private fun renewed(s: Stream): Boolean {
        val u = try { s.renew() } catch (e: Exception) { null } catch (e: StackOverflowError) { null } ?: return false
        s.url = u; return true
    }

    private fun relay(s: Stream, out: OutputStream, start: Long, wantEnd: Long?, ranged: Boolean, head: Boolean) {
        if (wantEnd != null && wantEnd < start) return status(out, "416 Range Not Satisfiable")
        val first = opened(s, start, wantEnd?.coerceAtMost(start + CHUNK - 1) ?: (start + CHUNK - 1))
        var pos = start
        val end: Long
        first.use { r ->
            if (r.code == 416) return status(out, "416 Range Not Satisfiable")
            if (r.code != 206) return status(out, "502 Bad Gateway")
            val total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: return status(out, "502 Bad Gateway")
            // A new address must be for the same file, or the parts wouldn't fit together.
            if (s.total >= 0 && s.total != total) return status(out, "502 Bad Gateway")
            s.total = total
            if (start >= total) return status(out, "416 Range Not Satisfiable")
            end = (wantEnd ?: (total - 1)).coerceAtMost(total - 1)
            val type = r.header("Content-Type")?.takeIf { it.none { ch -> ch == '\r' || ch == '\n' } } ?: "application/octet-stream"
            val sb = StringBuilder(if (ranged) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            if (ranged) sb.append("Content-Range: bytes $start-$end/$total\r\n")
            sb.append("Content-Length: ${end - start + 1}\r\nContent-Type: $type\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n")
            out.write(sb.toString().toByteArray())
            if (head) { out.flush(); return }
            pos += try { copy(r.body.byteStream(), out, end - pos + 1, s, pos) } catch (e: UpstreamException) { e.copied }
        }
        // The rest, a chunk at a time; a chunk the site drops part-way is asked for again from where it stopped.
        var failures = 0
        while (pos <= end) {
            val got = try {
                val r0 = try { fetch(s.url, pos, minOf(pos + CHUNK - 1, end)) } catch (e: app.playa.online.OfflineException) { throw e } catch (e: IOException) { throw UpstreamException(0, e) }
                r0.use { r ->
                    if (r.code in 400..499) renewed(s)
                    if (r.code != 206 || r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() != s.total) throw UpstreamException(0, IOException("site answered ${r.code}"))
                    copy(r.body.byteStream(), out, minOf(CHUNK, end - pos + 1), s, pos).also { if (it == 0L) throw UpstreamException(0, IOException("no progress")) }
                }
            } catch (e: UpstreamException) { if (++failures > RETRIES) throw e; Thread.sleep(300L * failures); e.copied }
            pos += got
            if (got > 0) failures = 0
        }
        out.flush()
    }

    /** The site failed part-way; [copied] bytes had already gone to libVLC. */
    private class UpstreamException(val copied: Long, cause: Throwable) : IOException(cause)

    /** Copies up to [max] bytes. Failures reading the site are [UpstreamException]; failures writing to libVLC end the relay. */
    private fun copy(input: InputStream, out: OutputStream, max: Long, s: Stream, at: Long): Long {
        val buf = ByteArray(32 * 1024)
        var n = 0L
        while (n < max) {
            val k = try { input.read(buf, 0, minOf(buf.size.toLong(), max - n).toInt()) } catch (e: IOException) { throw UpstreamException(n, e) }
            if (k < 0) break
            s.tee?.write(at + n, buf, k, s.total)
            out.write(buf, 0, k); n += k
            out.flush()
        }
        return n
    }
}
