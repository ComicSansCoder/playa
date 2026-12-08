package app.playa.online

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * Once a day, asks GitHub for NewPipeExtractor's newest release. The extractor is built into
 * Playa, so it can't update itself: this only says when a rebuild with a newer one is due
 * (YouTube changes its pages often, and an old extractor stops working).
 */
class ExtractorCheck(ctx: Context, private val scope: CoroutineScope) {
    private val file = File(ctx.filesDir, "extractor.json")
    private val _newer = MutableStateFlow(load())
    /** The newer release's tag ("v0.28.0"), or null if Playa's is current (or unknown). */
    val newer: StateFlow<String?> = _newer

    private fun load(): String? = runCatching { JSONObject(file.readText()).optString("latest") }.getOrNull()?.takeIf { isNewer(it, Online.EXTRACTOR) }

    fun check(force: Boolean = false) {
        if (NetGate.offline) return
        val last = runCatching { JSONObject(file.readText()).optLong("checked") }.getOrDefault(0L)
        if (!force && System.currentTimeMillis() - last < 20L * 3600_000) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val req = okhttp3.Request.Builder().url("https://api.github.com/repos/TeamNewPipe/NewPipeExtractor/releases/latest")
                    .header("User-Agent", "Playa").header("Accept", "application/vnd.github+json").build()
                val tag = NetGate.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) error("GitHub said ${r.code}")
                    JSONObject(app.playa.data.Limits.text(r.body.byteStream(), 1L shl 20, "GitHub's answer")).getString("tag_name")
                }
                file.writeText(JSONObject().put("checked", System.currentTimeMillis()).put("latest", tag).toString())
                _newer.value = tag.takeIf { isNewer(it, Online.EXTRACTOR) }
            }.onFailure { android.util.Log.w("Playa", "extractor check failed: $it") }
        }
    }

    companion object {
        /** "v0.28.0" > "v0.27.1"; anything unreadable is not newer. */
        fun isNewer(a: String, b: String): Boolean {
            fun parts(s: String): List<Int>? = s.trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: return null }
            val x = parts(a) ?: return false; val y = parts(b) ?: return false
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = (x.getOrElse(i) { 0 }) - (y.getOrElse(i) { 0 })
                if (d != 0) return d > 0
            }
            return false
        }
    }
}
