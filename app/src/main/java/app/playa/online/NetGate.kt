package app.playa.online

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

class OfflineException : IOException("Playa is in offline mode.")

/**
 * The single door to the network. Every HTTP client in the app (NewPipe extractor, artwork,
 * downloads, MusicBrainz) is built from [client], so the offline-only switch blocks all of them.
 * libVLC gets streams through StreamRelay, which fetches them with [client], so it is covered too.
 */
object NetGate {
    @Volatile var offline = false

    fun check() { if (offline) throw OfflineException() }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> check(); chain.proceed(chain.request()) })
        .dns(QuickDns)
        // A page of covers comes from a few servers: enough at once to fill a screen together.
        .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 10 })
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
}
