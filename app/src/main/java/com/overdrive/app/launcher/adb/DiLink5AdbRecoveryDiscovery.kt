package com.overdrive.app.launcher.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Resolves one on-device TLS ADB endpoint and rejects unidentified network state. */
class DiLink5AdbRecoveryDiscovery(private val context: Context) {
    data class NetworkIdentity(val id: String, val bssid: String? = null)

    /** [published]: named by adbd itself, not found by looking for it. */
    data class Endpoint(
        val address: InetAddress,
        val port: Int,
        val networkId: String,
        val published: Boolean = false,
    )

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
     * adbd's wireless-debugging port, from its property when this process may read it, else ([includeProperty] off) by
     * looking for it, up to [timeoutMs]. Android's mDNS service is no substitute: it stops the daemon that adbd announced
     * itself to once nobody asks, and the announcement goes with it. adbd listens on every network of the head unit, so
     * loopback always reaches it.
     */
    fun discover(timeoutMs: Long, cancelled: AtomicBoolean, includeProperty: Boolean = true): Result {
        if (cancelled.get()) return Result.Cancelled
        val network = currentNetwork() ?: return Result.NoValidatedWifi
        if (includeProperty) {
            return propertyPort()?.let { Result.Found(Endpoint(LOOPBACK, it, network.id, published = true)) }
                ?: Result.NoListener
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !wirelessDebuggingOn()) return Result.NoListener
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        while (!cancelled.get()) {
            AdbTlsPortScan.find(cancelled)?.let { return Result.Found(Endpoint(LOOPBACK, it, network.id)) }
            // adbd opens the port a moment after the setting is written.
            val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMs <= 0) return Result.NoListener
            Thread.sleep(minOf(SEARCH_PAUSE_MS, leftMs))
        }
        return Result.Cancelled
    }

    private fun wirelessDebuggingOn(): Boolean =
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1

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
        private const val SEARCH_PAUSE_MS = 1_500L
        internal val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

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
