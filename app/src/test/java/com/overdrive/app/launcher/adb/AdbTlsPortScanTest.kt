package com.overdrive.app.launcher.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/** Finding adbd's wireless-debugging port when Android no longer announces it. */
class AdbTlsPortScanTest {
    /** A server on this machine that answers a connect request with [command], or never when null. */
    private fun server(command: Int?, block: (Int) -> Unit) {
        val listener = ServerSocket(0)
        val peer = Thread {
            try {
                while (true) listener.accept().use {
                    AdbWireProtocol.readPacket(it.getInputStream())
                    if (command == null) it.getInputStream().read()
                    else AdbWireProtocol.writePacket(
                        it.getOutputStream(),
                        AdbWireProtocol.Packet(command, AdbWireProtocol.STLS_VERSION, 0, ByteArray(0)),
                    )
                }
            } catch (_: Exception) {
            }
        }
        peer.start()
        try { block(listener.localPort) } finally { listener.close(); peer.join(2_000) }
    }

    @Test fun onlyAdbsWirelessPortAnswersWithTls() {
        server(AdbWireProtocol.STLS) { assertTrue(AdbTlsPortScan.answersWithTls(it)) }
        server(AdbWireProtocol.AUTH) { assertFalse("ADB's classic port", AdbTlsPortScan.answersWithTls(it)) }
        server(null) { assertFalse("a server that stays silent", AdbTlsPortScan.answersWithTls(it)) }
    }

    @Test fun theHeadUnitsOwnPortRangeIsSearched() {
        assertEquals(32_768..60_999, AdbTlsPortScan.portRange("32768\t60999\n"))
        assertEquals("another maker's choice", 10_000..65_535, AdbTlsPortScan.portRange("10000 65535"))
        for (unusable in listOf(null, "", "x", "40000", "60999 32768", "1 70000", "1 2 3")) {
            assertEquals("$unusable", 32_768..60_999, AdbTlsPortScan.portRange(unusable))
        }
    }

    @Test fun itIsFoundAmongOtherServersAndOnlyTakenPortsAreAsked() {
        val asked = mutableListOf<Int>()
        val taken = setOf(40_000, 41_000, 42_183)
        val found = AdbTlsPortScan.find(
            AtomicBoolean(false), 32_768..60_999, taken = { it in taken }, speaksAdbTls = { asked.add(it); it == 42_183 },
        )
        assertEquals(42_183, found)
        assertEquals(listOf(40_000, 41_000, 42_183), asked)
        assertNull(AdbTlsPortScan.find(AtomicBoolean(false), taken = { it == 40_000 }, speaksAdbTls = { false }))
    }

    @Test fun aCancelledRestoreStopsLooking() {
        val cancelled = AtomicBoolean(false)
        var tried = 0
        assertNull(AdbTlsPortScan.find(cancelled, taken = { if (++tried == 10) cancelled.set(true); false }, speaksAdbTls = { true }))
        assertEquals(10, tried)
    }
}
