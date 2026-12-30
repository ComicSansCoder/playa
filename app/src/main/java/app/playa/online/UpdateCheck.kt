package app.playa.online

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Once a day, asks GitHub whether a newer Playa is out, and if so has the screen offer it. Nothing is
 * downloaded or installed by itself, and with Offline only on it neither asks nor offers.
 */
class UpdateCheck(dir: File, private val mine: String, private val api: String = API, private val now: () -> Long = System::currentTimeMillis) {
    private val file = File(dir, "update.json")
    private var checked = 0L; private var latest = ""; private var skipped = ""; private var quietUntil = 0L

    private val _newer = MutableStateFlow<String?>(null)
    /** The newer version ("1.9.3"), if there is one: for Settings. */
    val newer: StateFlow<String?> = _newer
    private val _offer = MutableStateFlow<String?>(null)
    /** The version to offer now; null while there's none, or it was put off or skipped. */
    val offer: StateFlow<String?> = _offer

    init {
        runCatching { JSONObject(file.readText()) }.getOrNull()?.let { o ->
            checked = o.optLong("checked"); latest = o.optString("latest"); skipped = o.optString("skipped"); quietUntil = o.optLong("quietUntil")
        }
    }

    /** Looks now if it's due, and every hour whether it is, for as long as Playa may go online. */
    fun start(scope: CoroutineScope, offline: Flow<Boolean>) = scope.launch {
        offline.collectLatest { off ->
            if (off) _offer.value = null else while (true) { checkIfDue(); delay(HOUR) }
        }
    }

    suspend fun checkIfDue() {
        // A clock that was set back doesn't stop it for good.
        if (now() - checked !in 0 until DAY) runCatching { ask() }.onSuccess { tag -> latest = tag; checked = now(); save() }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; android.util.Log.w("Playa", "update check failed: $it") }
        show()
    }

    private suspend fun ask(): String = withContext(Dispatchers.IO) {
        val req = okhttp3.Request.Builder().url(api).header("User-Agent", "Playa").header("Accept", "application/vnd.github+json").build()
        NetGate.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("GitHub said ${r.code}")
            JSONObject(app.playa.data.Limits.text(r.body.byteStream(), 1L shl 20, "GitHub's answer")).getString("tag_name")
        }
    }

    private fun show() {
        val v = latest.takeIf { ExtractorCheck.isNewer(it, mine) }?.trimStart('v', 'V')
        _newer.value = v
        _offer.value = v?.takeIf { latest != skipped && now() >= quietUntil }
    }

    /** Asks again tomorrow. */
    fun later() { quietUntil = now() + DAY; save(); show() }
    /** Doesn't offer this version again; the next one, yes. */
    fun skip() { skipped = latest; save(); show() }

    private fun save() {
        runCatching {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(JSONObject().put("checked", checked).put("latest", latest).put("skipped", skipped).put("quietUntil", quietUntil).toString())
            tmp.renameTo(file)
        }.onFailure { android.util.Log.w("Playa", "update check not saved", it) }
    }

    companion object {
        private const val HOUR = 3600_000L
        private const val DAY = 24 * HOUR
        private const val API = "https://api.github.com/repos/ComicSansCoder/playa/releases/latest"
        /** Where the newest version is downloaded; fixed here, never taken from an answer. */
        const val PAGE = "https://github.com/ComicSansCoder/playa/releases/latest"
    }
}
