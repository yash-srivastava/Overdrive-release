package com.overdrive.app.byd

import android.content.Context
import com.overdrive.app.byd.can.CanKey
import com.overdrive.app.byd.can.OtaFrameBus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** The drive-mode monitor's real SDK connection, over a bus whose SDK listener is faked. */
class DriveModeReportBusTest {
    @get:Rule val folder = TemporaryFolder()

    private val sdk = FakeSdk()
    private val bus = OtaFrameBus(sdk)
    private val table = TableDevice()
    private var now = 0L
    private val marker get() = File(folder.root, "overdrive_drive_mode_table.pending")

    private fun monitor() = DriveModeReportMonitor(
        DriveModeReportMonitor.SdkConnection(null, bus, { table }, marker), { now })

    @Test
    fun theTableEntryAndMarkerAreUnchangedAndFramesArriveOverTheBus() {
        val monitor = monitor()
        monitor.setAccOn(true)
        assertEquals(1, sdk.registrations)
        assertEquals(listOf(1), table.types)
        assertArrayEquals(byteArrayOf(0, 0, 3, 0x42, 0, 0, 1, 1), table.entries.single())
        assertTrue(marker.exists())

        sdk.deliver(modeFrame(0x342, 0x20))
        sdk.deliver(modeFrame(0x418, 0x10))
        assertEquals(3, monitor.currentMode())

        monitor.setAccOn(false)
        assertArrayEquals(byteArrayOf(0, 0, 3, 0x42, 0, 0, 1, 2), table.entries.last())
        assertFalse(marker.exists())
        assertEquals(1, sdk.unregistrations)
    }

    @Test
    fun anErrorDuringRegistrationFailsTheSubscriptionAndRetriesAfterTenSeconds() {
        sdk.errorDuringRegistration = true
        val monitor = monitor()
        monitor.setAccOn(true)
        assertEquals(-1, monitor.currentMode())
        assertEquals(1, sdk.unregistrations)
        assertEquals(2, table.entries.size)
        assertFalse(marker.exists())

        sdk.errorDuringRegistration = false
        now = 9_999
        monitor.setAccOn(true)
        assertEquals(1, sdk.registrations)
        now = 10_000
        monitor.setAccOn(true)
        assertEquals(2, sdk.registrations)
        sdk.deliver(modeFrame(0x342, 0x10))
        assertEquals(2, monitor.currentMode())
    }

    @Test
    fun aReportDuringRegistrationReachesTheNewSubscription() {
        sdk.frameDuringRegistration = modeFrame(0x342, 0x30)
        val monitor = monitor()
        monitor.setAccOn(true)
        assertEquals(1, monitor.currentMode())
    }

    @Test
    fun anotherClientKeepsTheSharedListenerAcrossDriveModeSessions() {
        val received = ArrayList<ByteArray>()
        val other = bus.attach(null, listOf(CanKey(0x418, 0)), object : OtaFrameBus.Client {
            override fun onFrame(frame: ByteArray) { received += frame }
            override fun onError() {}
        })
        val monitor = monitor()
        monitor.setAccOn(true)
        monitor.setAccOn(false)
        assertEquals(1, sdk.registrations)
        assertEquals(0, sdk.unregistrations)
        sdk.deliver(modeFrame(0x418, 0x01))
        assertEquals(1, received.size)
        other.close()
        assertEquals(1, sdk.unregistrations)
    }

    @Test
    fun aRefusedListenerAddsNoEntryAndLeavesNothingAttached() {
        sdk.refuse = true
        val monitor = monitor()
        monitor.setAccOn(true)
        assertTrue(table.entries.isEmpty())
        assertFalse(marker.exists())
        sdk.refuse = false
        now = 10_000
        monitor.setAccOn(true)
        assertEquals(1, sdk.registrations)
        assertEquals(1, table.entries.size)
    }

    class TableDevice {
        val types = ArrayList<Int>()
        val entries = ArrayList<ByteArray>()

        fun sendRegisterTable(type: Int, entry: ByteArray): Int {
            types += type
            entries += entry.copyOf()
            return 0
        }
    }

    class Value(@JvmField val bufferDataValue: ByteArray)

    private class FakeSdk : OtaFrameBus.Sdk {
        var registrations = 0
        var unregistrations = 0
        var refuse = false
        var errorDuringRegistration = false
        var frameDuringRegistration: ByteArray? = null
        private var sink: ((String, Array<out Any?>?) -> Unit)? = null

        override fun register(context: Context?, sink: (String, Array<out Any?>?) -> Unit): OtaFrameBus.Registration {
            if (refuse) throw IOException("dynamic report listener unavailable")
            this.sink = sink
            registrations++
            frameDuringRegistration?.let { deliver(it) }
            if (errorDuringRegistration) sink("onError", arrayOf(1, "dead"))
            return OtaFrameBus.Registration { unregistrations++ }
        }

        fun deliver(frame: ByteArray) = sink!!("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame)))
    }

    private fun modeFrame(id: Int, modeByte: Int): ByteArray {
        val frame = ByteArray(14)
        frame[2] = (id ushr 8).toByte()
        frame[3] = id.toByte()
        frame[8] = modeByte.toByte()
        return frame
    }
}
