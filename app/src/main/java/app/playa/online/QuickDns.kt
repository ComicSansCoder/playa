package app.playa.online

import android.net.DnsResolver
import android.os.CancellationSignal
import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Looks site names up without waiting for the slower half. Android's usual lookup asks for a
 * site's IPv4 and IPv6 addresses and waits for both; a router that never answers the IPv6 question
 * for some sites (archive.org, whose covers come from dozens of differently named servers) makes
 * each new name take many seconds. Here the IPv4 answer is enough to go on with. The questions go
 * to the same resolver as always, private DNS included. Answers are kept for ten minutes.
 */
object QuickDns : Dns {
    private class Kept(val list: List<InetAddress>, val at: Long)
    private val kept = ConcurrentHashMap<String, Kept>()
    private const val KEEP = 10 * 60_000L

    override fun lookup(hostname: String): List<InetAddress> {
        kept[hostname]?.takeIf { System.currentTimeMillis() - it.at < KEEP }?.let { return it.list }
        val found = runCatching { ask(hostname) }.getOrDefault(emptyList())
        // Nothing that way (a name in the hosts file, an odd network): Android's own way, as before.
        val list = found.ifEmpty { Dns.SYSTEM.lookup(hostname) }
        if (list.isEmpty()) throw UnknownHostException(hostname)
        kept[hostname] = Kept(list, System.currentTimeMillis())
        return list
    }

    /** Forgets every answer (the network changed, and with it perhaps the answers). */
    fun forget() = kept.clear()

    private fun ask(host: String): List<InetAddress> {
        val stop = CancellationSignal()
        fun one(type: Int) = CompletableFuture<List<InetAddress>>().also { f ->
            DnsResolver.getInstance().query(null, host, type, DnsResolver.FLAG_EMPTY, Runnable::run, stop, object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) { f.complete(answer) }
                override fun onError(error: DnsResolver.DnsException) { f.complete(emptyList()) }
            })
        }
        val v4 = one(DnsResolver.TYPE_A); val v6 = one(DnsResolver.TYPE_AAAA)
        try {
            val a = runCatching { v4.get(4, TimeUnit.SECONDS) }.getOrDefault(emptyList())
            // IPv6 too if it's as quick; if there's no IPv4 address it's the only way, so it's waited for.
            val b = runCatching { if (a.isEmpty()) v6.get(4, TimeUnit.SECONDS) else v6.get(30, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
            return (b + a).distinct()
        } finally { stop.cancel() }
    }
}
