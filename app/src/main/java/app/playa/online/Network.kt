package app.playa.online

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Whether the phone is on an unmetered network (Wi-Fi, Ethernet), for the Wi-Fi-only setting. */
class NetworkWatch(ctx: Context) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val _unmetered = MutableStateFlow(now())
    val unmetered: StateFlow<Boolean> = _unmetered

    private fun now() = cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true

    init {
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) = QuickDns.forget()
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                _unmetered.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
            override fun onLost(n: Network) { _unmetered.value = now() }
        })
    }
}
