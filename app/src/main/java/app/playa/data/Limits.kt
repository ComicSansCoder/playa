package app.playa.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Size limits for things read from outside (files you pick, web pages, downloads). */
object Limits {
    const val NEWPIPE_DB = 512L shl 20      // a NewPipe database, unzipped
    const val TEXT_FILE = 32L shl 20        // a backup or a list of links
    const val WEB_PAGE = 16L shl 20         // an Apple Music playlist page
    const val DOWNLOAD = 4L shl 30          // one downloaded track (a long DJ set fits)

    class TooBig(what: String) : IOException("$what is too big")

    /** Copies at most [max] bytes; more than that fails instead of filling the phone. */
    fun copy(input: InputStream, out: OutputStream, max: Long, what: String): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf); if (n < 0) return total
            total += n
            if (total > max) throw TooBig(what)
            out.write(buf, 0, n)
        }
    }

    fun text(input: InputStream, max: Long, what: String): String =
        java.io.ByteArrayOutputStream().also { copy(input, it, max, what) }.toString(Charsets.UTF_8.name())
}
