package com.overdrive.app.launcher.adb

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds adbd's wireless-debugging port on this device without mDNS. Linux gives adbd any free port of its usual range, so
 * each one is tried for being taken (under a second for all here), and the few that are get asked for ADB's TLS answer.
 */
internal object AdbTlsPortScan {
    private const val RANGE_SETTING = "/proc/sys/net/ipv4/ip_local_port_range"
    private val USUAL_PORTS = 32_768..60_999
    private const val ASK_TIMEOUT_MS = 500

    /** The range as Linux states it, "32768 60999" unless the head unit's maker chose another. */
    internal fun portRange(setting: String?): IntRange {
        val ends = setting.orEmpty().trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        return if (ends.size == 2 && ends[0] >= 1_024 && ends[0] < ends[1] && ends[1] <= 65_535) ends[0]..ends[1] else USUAL_PORTS
    }

    private fun portsHere(): IntRange = portRange(try { File(RANGE_SETTING).readText() } catch (_: Exception) { null })

    fun find(
        cancelled: AtomicBoolean,
        ports: IntRange = portsHere(),
        taken: (Int) -> Boolean = ::isTaken,
        speaksAdbTls: (Int) -> Boolean = ::answersWithTls,
    ): Int? = ports.firstOrNull { !cancelled.get() && taken(it) && speaksAdbTls(it) }

    /** A port something listens on can't be bound. Trying to connect instead costs sixty times as much. */
    private fun isTaken(port: Int): Boolean {
        val socket = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
        return try {
            Os.bind(socket, DiLink5AdbRecoveryDiscovery.LOOPBACK, port)
            false
        } catch (_: ErrnoException) {
            true
        } finally {
            Os.close(socket)
        }
    }

    /** adbd's wireless port answers a connect request by asking for TLS; its classic port and other servers don't. */
    internal fun answersWithTls(port: Int): Boolean = try {
        Socket().use {
            it.connect(InetSocketAddress(DiLink5AdbRecoveryDiscovery.LOOPBACK, port), ASK_TIMEOUT_MS)
            it.soTimeout = ASK_TIMEOUT_MS
            AdbWireProtocol.writePacket(it.getOutputStream(), AdbTlsTransport.connectRequest())
            AdbWireProtocol.readPacket(it.getInputStream()).command == AdbWireProtocol.STLS
        }
    } catch (_: Exception) {
        false
    }
}
