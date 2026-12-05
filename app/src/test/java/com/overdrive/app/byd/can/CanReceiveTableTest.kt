package com.overdrive.app.byd.can

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CanReceiveTableTest {
    @get:Rule val folder = TemporaryFolder()

    private val bsd = CanKey(0x418, 0)
    private val sign = CanKey(0x2b4, 0)
    private val limit = CanKey(0x237, 0)

    @Test
    fun recordsUseTheDriveModeLayoutWithABigEndianIdAndSelector() {
        assertArrayEquals(byteArrayOf(0, 0, 4, 0x18, 0, 0, 1, 1), CanReceiveTable.record(bsd, CanReceiveTable.ADD))
        assertArrayEquals(byteArrayOf(0, 0, 2, 0x95.toByte(), 3, 0, 1, 2),
            CanReceiveTable.record(CanKey(0x295, 3), CanReceiveTable.REMOVE))
    }

    @Test
    fun entriesLeftByAPreviousRunAreRemovedBeforeAnyAdd() {
        val writer = FakeWriter()
        val markers = FakeMarkers(bsd, sign)
        val table = CanReceiveTable(writer, markers) {}
        assertTrue(table.needsCleanup())

        table.own(setOf(bsd, limit), 0)

        assertEquals(listOf("-418/0", "-2b4/0", "+418/0", "+237/0"), writer.log)
        assertEquals(setOf(bsd, limit), markers.keys)
        assertEquals(setOf(bsd, limit), table.ownedKeys())
    }

    @Test
    fun onlyMarkedEntriesAreEverRemoved() {
        val writer = FakeWriter()
        val markers = FakeMarkers()
        val table = CanReceiveTable(writer, markers) {}
        table.own(setOf(bsd, sign), 0)
        table.own(setOf(bsd), 10)
        assertTrue(table.releaseAll())

        assertEquals(listOf("+418/0", "+2b4/0", "-2b4/0", "-418/0"), writer.log)
        assertTrue(markers.keys.isEmpty())
        assertFalse(table.needsCleanup())
        assertTrue(table.releaseAll())
        assertEquals(4, writer.log.size)
    }

    @Test
    fun theDriveModeAndKeyFobEntriesAreNeverWritten() {
        val writer = FakeWriter()
        val table = CanReceiveTable(writer, FakeMarkers(CanKey(0x342, 0), CanKey(0x180, 0))) {}
        for (reserved in listOf(CanKey(0x342, 0), CanKey(0x180, 0))) {
            try {
                table.own(setOf(reserved), 0)
                fail("$reserved must be refused")
            } catch (expected: IllegalArgumentException) {
            }
        }
        assertTrue(table.releaseAll())
        assertTrue(writer.log.isEmpty())
    }

    @Test
    fun aRefusedAddKeepsItsMarkerAndRetriesWithBackoff() {
        val writer = FakeWriter()
        val markers = FakeMarkers()
        val logs = ArrayList<String>()
        val table = CanReceiveTable(writer, markers) { logs += it }
        writer.refuse += "+418/0"

        table.own(setOf(bsd), 0)
        assertEquals(setOf(bsd), markers.keys)
        for (now in longArrayOf(1_999, 2_000, 6_999, 7_000, 21_999, 22_000, 81_999, 82_000, 141_999, 142_000)) {
            table.watchdog(now)
        }
        assertEquals(6, writer.log.count { it == "+418/0" })
        assertEquals(1, logs.count { it.startsWith("Table refused") })

        writer.refuse.clear()
        table.watchdog(202_000)
        assertEquals(7, writer.log.count { it == "+418/0" })
        assertEquals(1, logs.count { it.startsWith("Table accepted") })
        table.watchdog(300_000)
        assertEquals(7, writer.log.count { it == "+418/0" })
    }

    @Test
    fun aFailedRemovalKeepsTheMarkerUntilARetrySucceeds() {
        val writer = FakeWriter()
        val markers = FakeMarkers()
        val logs = ArrayList<String>()
        val table = CanReceiveTable(writer, markers) { logs += it }
        table.own(setOf(bsd), 0)
        writer.refuse += "-418/0"

        assertFalse(table.releaseAll())
        assertFalse(table.reclaim())
        assertEquals(setOf(bsd), markers.keys)
        assertTrue(table.needsCleanup())
        assertEquals(1, logs.count { it.contains("not removed yet") })

        writer.refuse.clear()
        assertTrue(table.reclaim())
        assertTrue(markers.keys.isEmpty())
        assertFalse(table.needsCleanup())
    }

    @Test
    fun anUnwritableMarkerBlocksTheAddUntilItCanBeWritten() {
        val writer = FakeWriter()
        val markers = FakeMarkers()
        val table = CanReceiveTable(writer, markers) {}
        markers.unwritable += sign
        table.own(setOf(sign), 0)
        assertTrue(writer.log.isEmpty())
        assertTrue(table.ownedKeys().isEmpty())

        markers.unwritable.clear()
        table.own(setOf(sign), 1)
        assertEquals(listOf("+2b4/0"), writer.log)
    }

    @Test
    fun theWatchdogReAddsAfterThreePeriodsAndAtLeastTwoSecondsThenBacksOff() {
        val writer = FakeWriter()
        val logs = ArrayList<String>()
        val table = CanReceiveTable(writer, FakeMarkers()) { logs += it }
        table.own(setOf(bsd), 0)
        for (t in 0L..1_000L step 100) table.onFrame(bsd, t)

        table.watchdog(3_000)
        assertEquals(1, writer.log.count { it == "+418/0" })
        table.watchdog(3_001)
        assertEquals(2, writer.log.count { it == "+418/0" })
        for (now in longArrayOf(5_000, 5_001, 10_000, 10_001, 25_000, 25_001, 85_000, 85_001, 145_000, 145_001)) {
            table.watchdog(now)
        }
        assertEquals(7, writer.log.count { it == "+418/0" })
        assertEquals(1, table.stalls)
        assertEquals(6, table.reAdds)
        assertEquals(1, logs.count { it.startsWith("No frames") })

        table.onFrame(bsd, 150_000)
        table.watchdog(150_050)
        table.watchdog(150_100)
        assertEquals(1, logs.count { it.startsWith("Frames resumed") })
        assertEquals(7, writer.log.count { it == "+418/0" })
    }

    @Test
    fun silenceIsMeasuredAgainAfterTheListenerWasReplaced() {
        val writer = FakeWriter()
        val logs = ArrayList<String>()
        val table = CanReceiveTable(writer, FakeMarkers()) { logs += it }
        table.own(setOf(bsd), 0)
        for (t in 0L..1_000L step 100) table.onFrame(bsd, t)
        table.watchdog(3_001)
        assertEquals(2, writer.log.size)
        table.restartWatch(10_000)
        table.watchdog(12_000)
        assertEquals(2, writer.log.size)
        assertTrue(logs.none { it.startsWith("Frames resumed") })
        table.watchdog(12_001)
        assertEquals(3, writer.log.size)
        assertEquals(2, logs.count { it.startsWith("No frames") })
    }

    @Test
    fun aSlowIdArrivesOnChangeAndIsNeverTimerWatched() {
        val writer = FakeWriter()
        val table = CanReceiveTable(writer, FakeMarkers()) {}
        table.own(setOf(sign), 0)
        for (t in 0L..4_000L step 1_000) table.onFrame(sign, t)
        assertEquals(CanReceiveTable.Delivery.ON_CHANGE, table.delivery(sign))
        for (t in 5_000L..120_000L step 1_000) table.watchdog(t)
        assertEquals(1, writer.log.size)
    }

    @Test
    fun deliveryIsDecidedOnceFromTheFirstThreeSecondsAndLoggedOnce() {
        val writer = FakeWriter()
        val logs = ArrayList<String>()
        val table = CanReceiveTable(writer, FakeMarkers()) { logs += it }
        table.own(setOf(bsd, sign), 0)
        for (t in 0L..2_950L step 50) table.onFrame(bsd, t)
        table.onFrame(sign, 0)
        table.onFrame(sign, 1_400)
        table.onFrame(sign, 2_900)
        table.onFrame(limit, 0)
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, table.delivery(bsd))
        table.onFrame(bsd, 3_000)
        assertEquals(CanReceiveTable.Delivery.PERIODIC, table.delivery(bsd))
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, table.delivery(sign))
        table.watchdog(3_000)
        assertEquals(CanReceiveTable.Delivery.ON_CHANGE, table.delivery(sign))
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, table.delivery(limit))
        for (t in 3_050L..4_000L step 50) table.onFrame(bsd, t)
        table.watchdog(4_000)
        assertEquals(listOf("418/0 arrives every 50 ms", "2b4/0 arrives only on change"), logs)
        assertEquals(4_000, table.lastFrameMs(bsd))
        assertEquals(-1, table.lastFrameMs(limit))

        table.clearFlows()
        assertEquals(CanReceiveTable.Delivery.UNKNOWN, table.delivery(bsd))
    }

    @Test
    fun aStalledStreamIsStillPeriodicAndASlowBurstIsNot() {
        val table = CanReceiveTable(FakeWriter(), FakeMarkers()) {}
        table.own(setOf(bsd, sign), 0)
        for (t in 0L..1_000L step 100) table.onFrame(bsd, t)
        for (t in longArrayOf(0, 100, 200, 300, 400, 500, 600, 1_700)) table.onFrame(sign, t)
        table.watchdog(3_000)
        assertEquals(CanReceiveTable.Delivery.PERIODIC, table.delivery(bsd))
        assertEquals(CanReceiveTable.Delivery.ON_CHANGE, table.delivery(sign))
    }

    @Test
    fun theFirstGapAfterAnAddIsIgnored() {
        val logs = ArrayList<String>()
        val table = CanReceiveTable(FakeWriter(), FakeMarkers()) { logs += it }
        table.own(setOf(bsd), 0)
        table.onFrame(bsd, 0)
        for (t in 900L..3_000L step 300) table.onFrame(bsd, t)
        assertEquals(CanReceiveTable.Delivery.PERIODIC, table.delivery(bsd))
        assertEquals(listOf("418/0 arrives every 300 ms"), logs)
    }

    @Test
    fun aSteadyStreamLaterInTheIgnitionPromotesAnOnChangeIdOnce() {
        val logs = ArrayList<String>()
        val table = CanReceiveTable(FakeWriter(), FakeMarkers()) { logs += it }
        table.own(setOf(bsd), 0)
        table.onFrame(bsd, 0)
        table.onFrame(bsd, 1_500)
        table.watchdog(3_000)
        assertEquals(CanReceiveTable.Delivery.ON_CHANGE, table.delivery(bsd))
        // A 5.9 s burst of changes is not enough; a 6 s steady run is.
        for (t in 10_000L..15_900L step 100) table.onFrame(bsd, t)
        assertEquals(CanReceiveTable.Delivery.ON_CHANGE, table.delivery(bsd))
        for (t in 16_000L..20_000L step 100) table.onFrame(bsd, t)
        assertEquals(CanReceiveTable.Delivery.PERIODIC, table.delivery(bsd))
        table.watchdog(20_000)
        assertEquals(listOf("418/0 arrives only on change", "418/0 now arrives every 100 ms"), logs)
    }

    @Test
    fun anEventReAddSendsTheAddForAnOwnedEntryOnly() {
        val writer = FakeWriter()
        val table = CanReceiveTable(writer, FakeMarkers()) {}
        table.own(setOf(bsd), 0)
        assertTrue(table.reAdd(bsd))
        assertFalse(table.reAdd(sign))
        assertEquals(listOf("+418/0", "+418/0"), writer.log)
        assertEquals(1, table.reAdds)
    }

    @Test
    fun anIdThatNeverDeliveredIsNotReAdded() {
        val writer = FakeWriter()
        val table = CanReceiveTable(writer, FakeMarkers()) {}
        table.own(setOf(bsd), 1_000)
        table.onFrame(bsd, 500)
        for (now in 1_000L..120_000L step 1_000) table.watchdog(now)
        assertEquals(listOf("+418/0"), writer.log)
    }

    @Test
    fun framesOfEntriesOwnedByOthersCountOnlyForTheRate() {
        val writer = FakeWriter()
        val table = CanReceiveTable(writer, FakeMarkers()) {}
        table.own(setOf(bsd), 0)
        assertTrue(table.isOwned(bsd))
        assertFalse(table.isOwned(sign))
        assertFalse(table.onFrame(sign, 0))
        for (t in 0L..1_000L step 100) assertTrue(table.onFrame(bsd, t))
        for (t in 0L..1_000L step 100) table.onFrame(sign, t)
        table.watchdog(60_000)
        assertEquals(listOf("+418/0", "+418/0"), writer.log)
        assertEquals(setOf(bsd, sign), table.drainRates(2_000).keys)
        table.own(emptySet(), 3_000)
        assertFalse(table.isOwned(bsd))
        assertFalse(table.onFrame(bsd, 3_000))
    }

    @Test
    fun ratesArePerKeyAndResetOnEachDrain() {
        val table = CanReceiveTable(FakeWriter(), FakeMarkers()) {}
        for (i in 0 until 20) table.onFrame(bsd, 1_000L + i * 50)
        for (i in 0 until 5) table.onFrame(sign, 1_000L + i * 200)
        val rates = table.drainRates(2_000)
        assertEquals(20f, rates.getValue(bsd), 0.01f)
        assertEquals(5f, rates.getValue(sign), 0.01f)
        assertEquals(listOf(sign, bsd), rates.keys.toList())
        assertEquals(0f, table.drainRates(3_000).getValue(bsd), 0f)
    }

    @Test
    fun aRequeryRemovesAndAddsTheEntryKeepingItsMarkerAndARefusedAddIsRetried() {
        val writer = FakeWriter()
        val markers = FakeMarkers()
        val table = CanReceiveTable(writer, markers) {}
        table.own(setOf(bsd, sign), 0)
        writer.log.clear()

        assertTrue(table.requery(sign))
        assertEquals(listOf("-2b4/0", "+2b4/0"), writer.log)
        assertEquals(setOf(bsd, sign), markers.keys)
        assertEquals(setOf(bsd, sign), table.ownedKeys())
        // Not owned: nothing is written.
        assertFalse(table.requery(limit))
        assertEquals(2, writer.log.size)

        // The add is refused after the removal: the entry is not accepted, and the next watchdog pass adds it again.
        writer.refuse += "+2b4/0"
        assertFalse(table.requery(sign))
        assertEquals(listOf("-2b4/0", "+2b4/0", "-2b4/0", "+2b4/0"), writer.log)
        writer.refuse.clear()
        table.watchdog(10)
        assertEquals("+2b4/0", writer.log.last())
        assertEquals(5, writer.log.size)
        table.watchdog(20)
        assertEquals(5, writer.log.size)
    }

    @Test
    fun scratchMarkersAreNamedByIdAndSelector() {
        val dir = folder.root
        val markers = ScratchMarkers { dir.path }
        assertEquals("overdrive_can_table_418_00.pending", ScratchMarkers.name(bsd))
        assertEquals("overdrive_can_table_295_03.pending", ScratchMarkers.name(CanKey(0x295, 3)))
        assertTrue(markers.create(bsd))
        assertFalse(markers.create(bsd))
        assertTrue(markers.create(CanKey(0x295, 3)))
        File(dir, "overdrive_drive_mode_table.pending").createNewFile()
        File(dir, "overdrive_can_table_zz_00.pending").createNewFile()
        assertEquals(setOf(bsd, CanKey(0x295, 3)), markers.list())
        assertTrue(markers.exists(bsd))
        assertTrue(markers.delete(bsd))
        assertTrue(markers.delete(bsd))
        assertFalse(markers.exists(bsd))
        assertEquals(setOf(CanKey(0x295, 3)), markers.list())
        assertEquals(emptySet<CanKey>(), ScratchMarkers { File(dir, "missing").path }.list())
    }

    private class FakeWriter : CanReceiveTable.Writer {
        val log = ArrayList<String>()
        val refuse = HashSet<String>()

        override fun send(record: ByteArray): Boolean {
            val id = ((record[0].toInt() and 0xff) shl 24) or ((record[1].toInt() and 0xff) shl 16) or
                ((record[2].toInt() and 0xff) shl 8) or (record[3].toInt() and 0xff)
            val op = if (record[7].toInt() == CanReceiveTable.ADD) "+" else "-"
            val entry = op + CanKey(id, record[4].toInt() and 0xff)
            log += entry
            return entry !in refuse
        }
    }

    private class FakeMarkers(vararg initial: CanKey) : CanReceiveTable.Markers {
        val keys = linkedSetOf(*initial)
        val unwritable = HashSet<CanKey>()
        override fun list() = keys.toSet()
        override fun exists(key: CanKey) = key in keys
        override fun create(key: CanKey) = key !in unwritable && keys.add(key)
        override fun delete(key: CanKey): Boolean {
            keys.remove(key)
            return true
        }
    }
}
