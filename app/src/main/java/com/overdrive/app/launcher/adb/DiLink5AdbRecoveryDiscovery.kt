package com.overdrive.app.launcher.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Resolves one on-device TLS ADB endpoint and rejects unidentified network state. */
class DiLink5AdbRecoveryDiscovery(private val context: Context) {
    data class NetworkIdentity(val id: String, val bssid: String? = null)

    data class Endpoint(val address: InetAddress, val port: Int, val networkId: String)

    sealed class Result {
        data class Found(val endpoint: Endpoint) : Result()
        data object NoValidatedWifi : Result()
        data object NoListener : Result()
        data object Cancelled : Result()
    }

    fun currentNetwork(): NetworkIdentity? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return null
        val addresses = manager.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }?.toSet().orEmpty()
        if (addresses.isEmpty()) return null

        val transportWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            capabilities.transportInfo as? WifiInfo
        } else {
            null
        }
        @Suppress("DEPRECATION")
        val legacyWifi = try {
            context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo
        } catch (_: Throwable) {
            null
        }
        val wifi = listOfNotNull(transportWifi, legacyWifi).firstOrNull { stableNetworkId(it.ssid, it.bssid) != null }
        val id = stableNetworkId(wifi?.ssid, wifi?.bssid) ?: ephemeralNetworkId(
            network.networkHandle,
            manager.getLinkProperties(network)?.interfaceName,
            addresses,
        )
        return NetworkIdentity(id, wifi?.bssid)
    }

    /**
     * adbd's wireless-debugging port, from its property when this process may read it, else ([includeProperty]
     * off) by trying the ports. Android's mDNS service is no substitute: it stops the daemon adbd registered
     * with once nobody asks, and the registration goes with it.
     */
    fun discover(timeoutMs: Long, cancelled: AtomicBoolean, includeProperty: Boolean = true): Result {
        if (cancelled.get()) return Result.Cancelled
        val network = currentNetwork() ?: return Result.NoValidatedWifi
        if (includeProperty) {
            return propertyPort()?.let { Result.Found(Endpoint(AdbTlsTransport.LOOPBACK, it, network.id)) }
                ?: Result.NoListener
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Result.NoListener
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        while (!cancelled.get()) {
            findTlsPort(KERNEL_PORTS, cancelled, deadline)?.let {
                return Result.Found(Endpoint(AdbTlsTransport.LOOPBACK, it, network.id))
            }
            // adbd opens the port a moment after the setting is written.
            val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMs <= 0) return Result.NoListener
            Thread.sleep(minOf(RESCAN_PAUSE_MS, leftMs))
        }
        return Result.Cancelled
    }

    private fun propertyPort(): Int? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val value = clazz.getMethod("get", String::class.java)
            .invoke(null, TLS_PORT_PROPERTY) as? String
        value?.toIntOrNull()?.takeIf { it in 1..65535 }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TLS_PORT_PROPERTY = "service.adb.tls.port"
        /** Linux's default ip_local_port_range: adbd takes whatever port the kernel hands it. */
        private val KERNEL_PORTS = 32_768..60_999
        private const val SCAN_THREADS = 4
        private const val RESCAN_PAUSE_MS = 1_500L

        /** The port in [ports] where this device's adbd asks for TLS, or null. A closed local port answers at once. */
        internal fun findTlsPort(ports: IntRange, cancelled: AtomicBoolean, deadlineNanos: Long): Int? {
            val found = AtomicReference<Int?>()
            val workers = List(SCAN_THREADS) { offset ->
                Thread({
                    var port = ports.first + offset
                    while (port <= ports.last && found.get() == null && !cancelled.get() &&
                        System.nanoTime() < deadlineNanos
                    ) {
                        if (AdbTlsTransport.isAdbTlsPort(port)) found.compareAndSet(null, port)
                        port += SCAN_THREADS
                    }
                }, "AdbPortScan").apply { isDaemon = true; start() }
            }
            workers.forEach { it.join() }
            return found.get()
        }

        @JvmStatic
        fun stableNetworkId(ssid: String?, bssid: String?): String? {
            val normalizedSsid = ssid?.trim()?.removeSurrounding("\"")
            val normalizedBssid = bssid?.trim()?.lowercase()
            if (normalizedSsid.isNullOrBlank() || normalizedSsid == "<unknown ssid>" ||
                normalizedBssid.isNullOrBlank() || normalizedBssid == "02:00:00:00:00:00") return null
            return MessageDigest.getInstance("SHA-256")
                .digest("$normalizedSsid\u0000$normalizedBssid".toByteArray(Charsets.UTF_8))
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        @JvmStatic
        fun ephemeralNetworkId(
            networkHandle: Long,
            interfaceName: String?,
            addresses: Set<InetAddress>,
        ): String {
            val addressKey = addresses.mapNotNull { it.hostAddress }.sorted().joinToString(",")
            val seed = "boot:$networkHandle\u0000${interfaceName.orEmpty()}\u0000$addressKey"
            return "ephemeral:" + MessageDigest.getInstance("SHA-256")
                .digest(seed.toByteArray(Charsets.UTF_8))
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }
    }
}
