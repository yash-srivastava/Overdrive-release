package com.overdrive.app.launcher.adb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class DiLink5AdbRecoveryDiscoveryTest {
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
