package com.overdrive.app.rails.widgets

import com.overdrive.app.byd.RadioControl
import com.overdrive.rails.CommandResult
import com.overdrive.rails.widgets.WidgetsContract
import com.overdrive.rails.widgets.WidgetsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

/**
 * lv2-conn: the widgets extension's radios for the home's Connections dropdown: what ACTION_RADIO takes, a switch that
 * is confirmed only by the radio reading back as asked, and the section that names the joined Wi-Fi network only while
 * a dropdown asks, from reads made off the widgets worker.
 */
class RadioControlsTest {
    /** The daemon's radios on a clock of its own: [reads] are what the radio reads, one per poll, the last one kept. */
    private class FakeCore(private val accepts: Boolean = true, vararg reads: Int) : RadioControls.Core {
        val sets = ArrayList<Pair<RadioControl.Radio, Boolean>>()
        private val queue = ArrayDeque(reads.toList())
        var clock = 1_000L
        var polls = 0

        override fun set(radio: RadioControl.Radio, on: Boolean): Boolean {
            sets += radio to on
            return accepts
        }
        override fun state(radio: RadioControl.Radio): Int {
            polls++
            return if (queue.size > 1) queue.removeFirst() else queue.firstOrNull() ?: WidgetsState.UNKNOWN
        }
        override fun nowMs() = clock
        override fun pause(ms: Long) { clock += ms }
    }

    private fun run(core: RadioControls.Core, radio: String, on: Boolean) =
        RadioControls.run(core, WidgetsContract.ACTION_RADIO, if (on) 1 else 0, radio)

    @Test
    fun onlyTheThreeRadiosOnOrOffAreTaken() {
        for (r in listOf(WidgetsContract.RADIO_WIFI, WidgetsContract.RADIO_BLUETOOTH, WidgetsContract.RADIO_DATA)) {
            assertTrue(RadioControls.valid(WidgetsContract.ACTION_RADIO, 0, r))
            assertTrue(RadioControls.valid(WidgetsContract.ACTION_RADIO, 1, r))
            assertFalse(RadioControls.valid(WidgetsContract.ACTION_RADIO, 2, r))
            assertFalse(RadioControls.valid(WidgetsContract.ACTION_RECORDING_MODE, 1, r))
        }
        for (bad in listOf(null, "", "WIFI", "bt", "mobile_data", "hotspot", "wifi ")) {
            assertFalse(bad.toString(), RadioControls.valid(WidgetsContract.ACTION_RADIO, 1, bad))
        }
        assertTrue(RadioControls.handles(WidgetsContract.ACTION_RADIO))
        assertFalse(RadioControls.handles(WidgetsContract.ACTION_STATUS_OVERLAY))
        assertEquals(RadioControl.Radio.WIFI, RadioControls.radio(WidgetsContract.RADIO_WIFI))
        assertEquals(RadioControl.Radio.BLUETOOTH, RadioControls.radio(WidgetsContract.RADIO_BLUETOOTH))
        assertEquals(RadioControl.Radio.DATA, RadioControls.radio(WidgetsContract.RADIO_DATA))
        assertNull(RadioControls.radio("hotspot"))
    }

    @Test
    fun theContractNamesTheRadiosAndTheirBits() {
        assertEquals(WidgetsContract.RADIO_BIT_WIFI, WidgetsContract.radioBit(WidgetsContract.RADIO_WIFI))
        assertEquals(WidgetsContract.RADIO_BIT_BLUETOOTH, WidgetsContract.radioBit(WidgetsContract.RADIO_BLUETOOTH))
        assertEquals(WidgetsContract.RADIO_BIT_DATA, WidgetsContract.radioBit(WidgetsContract.RADIO_DATA))
        assertEquals(0, WidgetsContract.radioBit("hotspot"))
        assertEquals(0, WidgetsContract.radioBit(null))
        assertEquals("radio", WidgetsContract.actionName(WidgetsContract.ACTION_RADIO))
        // this core switches all three
        assertEquals(WidgetsContract.RADIO_BIT_WIFI or WidgetsContract.RADIO_BIT_BLUETOOTH or WidgetsContract.RADIO_BIT_DATA,
            RadioControls.RADIOS)
    }

    @Test
    fun aSwitchIsConfirmedOnceTheRadioReadsBack() {
        // Wi-Fi off: it still reads on for two polls, then off
        val core = FakeCore(true, WidgetsState.YES, WidgetsState.YES, WidgetsState.NO)
        val o = run(core, WidgetsContract.RADIO_WIFI, false)
        assertEquals(CommandResult.PHASE_CONFIRMED, o.phase)
        assertEquals(CommandResult.REASON_OK, o.reason)
        assertEquals(listOf(RadioControl.Radio.WIFI to false), core.sets)
        assertEquals(3, core.polls)
    }

    @Test
    fun aRadioAlreadyAsAskedIsStillSwitchedSoItsKeepAliveFollows() {
        // the owner's "off" must reach the keep-alive even when the radio already reads off
        val core = FakeCore(true, WidgetsState.NO)
        val o = run(core, WidgetsContract.RADIO_DATA, false)
        assertEquals(CommandResult.PHASE_CONFIRMED, o.phase)
        assertEquals(listOf(RadioControl.Radio.DATA to false), core.sets)
    }

    @Test
    fun aRefusedSwitchIsRevertedWithoutWaiting() {
        val core = FakeCore(false, WidgetsState.NO)
        val o = run(core, WidgetsContract.RADIO_BLUETOOTH, true)
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_FAILED, o.reason)
        assertEquals(0, core.polls)
    }

    @Test
    fun aRadioThatNeverReadsAsAskedTimesOut() {
        // Bluetooth asked on, and the app process never says it is (no adapter, or no fresh reading): turning is unknown
        val core = FakeCore(true, WidgetsState.NO, WidgetsState.UNKNOWN)
        val started = core.clock
        val o = run(core, WidgetsContract.RADIO_BLUETOOTH, true)
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_TIMEOUT, o.reason)
        assertTrue(core.clock - started >= RadioControls.CONFIRM_MS)
        assertTrue(core.clock - started < RadioControls.CONFIRM_MS + RadioControls.POLL_MS * 2)
    }

    @Test
    fun anInvalidRadioIsNeitherSwitchedNorRead() {
        val core = FakeCore(true, WidgetsState.YES)
        val o = run(core, "hotspot", true)
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_INVALID, o.reason)
        assertTrue(core.sets.isEmpty())
    }

    @Test
    fun theRadiosReadTheirSettledStatesOnly() {
        // WifiManager.WIFI_STATE_*: 0 disabling, 1 disabled, 2 enabling, 3 enabled, 4 unknown
        assertEquals(WidgetsState.NO, RadioControls.wifiState(1))
        assertEquals(WidgetsState.YES, RadioControls.wifiState(3))
        for (s in intArrayOf(0, 2, 4, -1)) assertEquals(WidgetsState.UNKNOWN, RadioControls.wifiState(s))
        // BluetoothAdapter.STATE_*: 10 off, 11 turning on, 12 on, 13 turning off; -1 no fresh reading
        assertEquals(WidgetsState.NO, RadioControls.bluetooth(10))
        assertEquals(WidgetsState.YES, RadioControls.bluetooth(12))
        for (s in intArrayOf(11, 13, -1)) assertEquals(WidgetsState.UNKNOWN, RadioControls.bluetooth(s))
        assertEquals(WidgetsState.YES, RadioControls.dataState("1\n"))
        assertEquals(WidgetsState.NO, RadioControls.dataState(" 0"))
        for (s in listOf("null", "", null, "2")) assertEquals(WidgetsState.UNKNOWN, RadioControls.dataState(s))
    }

    @Test
    fun theNetworkIsNamedOnlyOnWifiAndNeverByThePlaceholder() {
        val n = RadioControls.net("wifi", "Home 5G", 72)
        assertEquals("Home 5G", n.ssid)
        assertEquals(72, n.signalPct)
        // the monitor's placeholder for a name it couldn't read is no name
        assertNull(RadioControls.net("wifi", com.overdrive.app.monitor.NetworkMonitor.SSID_UNKNOWN_PLACEHOLDER, 40).ssid)
        assertNull(RadioControls.net("wifi", "", 40).ssid)
        assertEquals(WidgetsState.UNKNOWN, RadioControls.net("wifi", "Home", -1).signalPct)
        assertEquals(WidgetsState.UNKNOWN, RadioControls.net("wifi", "Home", 101).signalPct)
        // on the SIM there is no Wi-Fi network to name
        val cell = RadioControls.net("cellular", "Home", 60)
        assertNull(cell.ssid)
        assertEquals(WidgetsState.UNKNOWN, cell.signalPct)
    }

    /** Runs what it is given when [drain] says so, as the network read's own thread would later. */
    private class LaterExecutor : Executor {
        val queue = ArrayList<Runnable>()
        override fun execute(r: Runnable) { queue += r }
        fun drain() { val q = ArrayList(queue); queue.clear(); q.forEach { it.run() } }
    }

    @Test
    fun theNetworkIsReadOnlyWhileADropdownAsksAndOffTheWorker() {
        var reads = 0
        var changes = 0
        val io = LaterExecutor()
        val feed = RadioControls.Feed({ reads++; RadioControls.Net("Garage", 55) }, io) { changes++ }
        val s = WidgetsState()
        // closed: the radios, and nothing read
        feed.fill(s, false, 10_000L)
        assertEquals(RadioControls.RADIOS, s.connRadios)
        assertNull(s.wifiSsid)
        assertEquals(WidgetsState.UNKNOWN, s.wifiSignalPct)
        assertTrue(io.queue.isEmpty())
        // opened: a read starts, on its own thread; the worker shows nothing until it lands
        feed.fill(s, true, 11_000L)
        assertEquals(1, io.queue.size)
        assertNull(s.wifiSsid)
        io.drain()
        assertEquals(1, reads)
        assertEquals(1, changes)
        feed.fill(s, true, 11_500L)
        assertEquals("Garage", s.wifiSsid)
        assertEquals(55, s.wifiSignalPct)
        // within the read period, no new read
        assertTrue(io.queue.isEmpty())
        feed.fill(s, true, 11_000L + RadioControls.NET_MS)
        assertEquals(1, io.queue.size)
        io.drain()
        // the same name and signal again: nothing to announce
        assertEquals(1, changes)
        // closed again: the name goes at once
        feed.fill(s, false, 20_000L)
        assertNull(s.wifiSsid)
        assertEquals(WidgetsState.UNKNOWN, s.wifiSignalPct)
    }

    @Test
    fun aReadStillRunningWhenTheDropdownClosesIsDropped() {
        val io = LaterExecutor()
        val feed = RadioControls.Feed({ RadioControls.Net("Office", 80) }, io, null)
        val s = WidgetsState()
        feed.fill(s, true, 1_000L)
        feed.fill(s, false, 1_200L) // closed before the read landed
        io.drain()
        feed.fill(s, false, 1_400L)
        assertNull(s.wifiSsid)
        // opened again: no stale name from the dropped read, a fresh one is asked for
        feed.fill(s, true, 1_600L)
        assertNull(s.wifiSsid)
        assertEquals(1, io.queue.size)
    }

    @Test
    fun aFailedReadKeepsTheFeedGoing() {
        val io = LaterExecutor()
        var fail = true
        val feed = RadioControls.Feed({ if (fail) throw IllegalStateException("no shell") else RadioControls.Net("Home", 30) }, io, null)
        val s = WidgetsState()
        feed.fill(s, true, 1_000L)
        io.drain()
        feed.fill(s, true, 1_000L + RadioControls.NET_MS)
        assertNull(s.wifiSsid)
        fail = false
        io.drain()
        feed.fill(s, true, 1_100L + RadioControls.NET_MS)
        assertEquals("Home", s.wifiSsid)
    }
}
