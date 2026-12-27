package pg.audiobook.link

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.ConcurrentHashMap

/** Listens for [timeMs] and returns every app found with Bonjour. Only the key tells which one is the paired Mac. */
fun findMacs(context: Context, timeMs: Long = 3_000): List<MacAddress> {
    val manager = context.getSystemService(NsdManager::class.java)
    val found = ConcurrentHashMap<String, List<MacAddress>>()
    val resolvers = mutableListOf<NsdManager.ServiceInfoCallback>()
    var stopped = false
    val discovery = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) {
            val resolver = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    found[info.serviceName] = info.hostAddresses.filterNot { it.isLinkLocalAddress }.sortedBy { it.address.size }
                        .map { MacAddress(it.hostAddress.orEmpty().substringBefore('%'), info.port) }
                }

                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            synchronized(resolvers) {
                if (stopped) return
                resolvers += resolver
                // Runs on the system's own thread. It still reports after unregistering, so an executor shut down here would crash the app.
                manager.registerServiceInfoCallback(service, Runnable::run, resolver)
            }
        }

        override fun onServiceLost(service: NsdServiceInfo) = Unit
        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
    }
    manager.discoverServices("_pgaudiobook._tcp", NsdManager.PROTOCOL_DNS_SD, discovery)
    try {
        Thread.sleep(timeMs)
    } finally {
        ignoringRefused { manager.stopServiceDiscovery(discovery) }
        synchronized(resolvers) {
            stopped = true
            resolvers.forEach { ignoringRefused { manager.unregisterServiceInfoCallback(it) } }
        }
    }
    return found.values.flatten()
}

/** Stopping throws when the system refused to start the matching request. */
private fun ignoringRefused(stop: () -> Unit) {
    try {
        stop()
    } catch (_: IllegalArgumentException) {
    }
}
