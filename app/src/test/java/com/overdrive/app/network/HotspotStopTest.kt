package com.overdrive.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #2524: "hotspot stopped" is only said once the access point is really down. */
class HotspotStopTest {
    private var clock = 0L
    private var state = HotspotManager.AP_ENABLED
    private val calls = mutableListOf<String>()

    private fun awaitOff(timeoutMs: Long = 1_000L) = HotspotStop.awaitOff({ state }, timeoutMs, { clock }, { clock += it })

    private fun run(app: () -> Unit, shell: () -> Unit) = HotspotStop.run(
        stop = { calls += "app"; app() }, stopAsShell = { calls += "shell"; shell() }, awaitOff = { awaitOff() })

    @Test
    fun anAcceptedStopNeverAsksTheDaemon() {
        assertTrue(run(app = { state = HotspotManager.AP_DISABLED }, shell = {}))
        assertEquals(listOf("app"), calls)
    }

    @Test
    fun aSilentlyRefusedStopIsDoneByTheDaemon() {
        assertTrue(run(app = {}, shell = { state = HotspotManager.AP_DISABLED }))
        assertEquals(listOf("app", "shell"), calls)
    }

    @Test
    fun aHotspotThatStaysOnIsReportedAsStillOn() {
        assertFalse(run(app = {}, shell = {}))
        assertEquals(listOf("app", "shell"), calls)
    }

    @Test
    fun stillDisablingIsNotOffYet() {
        state = 10 // WIFI_AP_STATE_DISABLING
        assertFalse(awaitOff())
        var reads = 0
        assertTrue(HotspotStop.awaitOff({ if (++reads < 4) 10 else HotspotManager.AP_DISABLED }, 5_000L, { clock }, { clock += it }))
        assertEquals(4, reads)
        assertTrue(HotspotStop.isOff(HotspotManager.AP_FAILED))
        assertFalse(HotspotStop.isOff(HotspotManager.AP_ENABLING))
    }

    @Test
    fun aHotspotThatIsAlreadyOffAnswersAtOnce() {
        state = HotspotManager.AP_DISABLED
        assertTrue(awaitOff())
        assertEquals(0L, clock)
    }
}
