package app.playa

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.io.File

/**
 * Problems, told by email: the user sees all of it before it's sent, and nothing is ever sent by
 * itself. If Playa closed by accident, where in the code that was is kept on the phone for the
 * next report. No names of songs, playlists or people are in it.
 */
object Report {
    const val TO = "pranik@duck.com"
    private fun file(ctx: Context) = File(ctx.filesDir, "last-crash.txt")
    private fun told(ctx: Context) = File(ctx.filesDir, "last-crash-told.txt")
    /** True once after each crash: time to offer a report. */
    fun fresh(ctx: Context): Boolean = file(ctx).exists() && file(ctx).renameTo(told(ctx))

    /** Notes a crash as it happens; Android then closes Playa as it would have. */
    fun watch(ctx: Context) {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { file(ctx).writeText(trace(e, t.name)) }
            before?.uncaughtException(t, e)
        }
    }

    /** What happened and where, without the messages: those can hold a file's name or a song's. */
    fun trace(e: Throwable, thread: String): String = buildString {
        append("Playa ${BuildConfig.VERSION_NAME}, thread ${thread.take(40)}\n")
        var x: Throwable? = e; var n = 0
        while (x != null && n++ < 4) {
            append(if (n == 1) "" else "Caused by: ").append(x.javaClass.name).append('\n')
            x.stackTrace.take(18).forEach { append("  at ").append(it).append('\n') }
            x = x.cause?.takeIf { it !== x }
        }
    }.take(6_000)

    /** The last crash, if there was one since the last report. */
    fun last(ctx: Context): String? = runCatching { listOf(file(ctx), told(ctx)).firstOrNull { it.exists() }?.readText()?.ifBlank { null } }.getOrNull()
    fun forget(ctx: Context) { file(ctx).delete(); told(ctx).delete() }

    fun body(crash: String?): String = "What went wrong, and what were you doing just before?\n\n\n\n—\nPlaya ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
        "Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}\n" + (crash?.let { "\nPlaya last closed by accident here:\n$it" } ?: "")

    /** Opens the phone's mail app with the report written out. False if there's none. */
    fun send(ctx: Context): Boolean {
        val subject = "Playa ${BuildConfig.VERSION_NAME}: "; val text = body(last(ctx))
        // In the address too: some mail apps read only that, some only the rest.
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$TO?subject=${Uri.encode(subject)}&body=${Uri.encode(text)}"))
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(TO)).putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }
}
