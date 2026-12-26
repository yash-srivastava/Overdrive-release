package com.overdrive.app.launcher.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class DiLink5AdbRecoveryDiscoveryTest {
    @Test(timeout = 20_000) fun theScanKeepsOnlyThePortThatAsksForTls() {
        val stls = AdbWireProtocol.Packet(AdbWireProtocol.STLS, AdbWireProtocol.STLS_VERSION, 0, ByteArray(0))
        val echo = ServerSocket(0, 50, AdbTlsTransport.LOOPBACK)
        val adbd = ServerSocket(0, 50, AdbTlsTransport.LOOPBACK)
        val answers = mapOf<ServerSocket, (AdbWireProtocol.Packet) -> AdbWireProtocol.Packet>(
            echo to { it }, adbd to { stls },
        )
        for ((server, answer) in answers) thread(isDaemon = true) {
            while (true) try {
                server.accept().use {
                    AdbWireProtocol.writePacket(it.getOutputStream(), answer(AdbWireProtocol.readPacket(it.getInputStream())))
                }
            } catch (_: Exception) {
                if (server.isClosed) return@thread
            }
        }
        val ports = minOf(echo.localPort, adbd.localPort)..maxOf(echo.localPort, adbd.localPort)
        val deadline = System.nanoTime() + 15_000_000_000L
        assertEquals(adbd.localPort, DiLink5AdbRecoveryDiscovery.findTlsPort(ports, AtomicBoolean(false), deadline))
        adbd.close()
        assertNull(DiLink5AdbRecoveryDiscovery.findTlsPort(ports, AtomicBoolean(false), deadline))
        echo.close()
    }

    @Test fun unidentifiedNetworksFailClosedAndStableIdentitySurvivesInstances() {
        assertTrue(DiLink5AdbRecoveryDiscovery.stableNetworkId("<unknown ssid>", "aa:bb:cc:dd:ee:ff") == null)
        assertTrue(DiLink5AdbRecoveryDiscovery.stableNetworkId("car", "02:00:00:00:00:00") == null)
        val first = DiLink5AdbRecoveryDiscovery.stableNetworkId("\"car\"", "AA:BB:CC:DD:EE:FF")
        val second = DiLink5AdbRecoveryDiscovery.stableNetworkId("car", "aa:bb:cc:dd:ee:ff")
        assertTrue(first == second && first?.length == 64)
    }

    @Test fun redactedAndroidElevenWifiGetsABootScopedFallbackIdentity() {
        val addresses = setOf(InetAddress.getByName("192.0.2.20"))
        val first = DiLink5AdbRecoveryDiscovery.ephemeralNetworkId(17L, "wlan0", addresses)
        val second = DiLink5AdbRecoveryDiscovery.ephemeralNetworkId(17L, "wlan0", addresses)
        val other = DiLink5AdbRecoveryDiscovery.ephemeralNetworkId(18L, "wlan0", addresses)
        assertTrue(first.startsWith("ephemeral:"))
        assertTrue(first == second)
        assertFalse(first == other)
    }
}
