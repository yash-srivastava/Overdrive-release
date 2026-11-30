package com.overdrive.app.byd

import com.overdrive.app.byd.BydDataCollector.BS_AGGREGATE_KNOWN_BIT
import com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT
import com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT
import com.overdrive.app.byd.BydDataCollector.BS_LEFT_KNOWN_BIT
import com.overdrive.app.byd.BydVehicleData.UNAVAILABLE
import com.overdrive.app.byd.can.AdasCanMonitor
import com.overdrive.app.byd.can.BlindSpotLevels
import com.overdrive.app.byd.can.CanKey
import com.overdrive.app.byd.can.CanReceiveTable
import com.overdrive.app.byd.can.OtaFrameBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.function.BooleanSupplier
import java.util.function.IntSupplier
import java.util.function.LongSupplier

/** A held 0x418 warning through the monitor and both blind-spot read paths. */
class BlindSpotHeldEpisodeTest {
    private var now = 0L
    private var client: OtaFrameBus.Client? = null
    private var ticks: Runnable? = null
    private val markers = LinkedHashSet<CanKey>()

    private val monitor = AdasCanMonitor(
        reports = { _, _, attached ->
            client = attached
            AutoCloseable {}
        },
        tableFor = { _ -> CanReceiveTable({ true }, Markers(), {}) },
        enabled = BooleanSupplier { true },
        accLamp = IntSupplier { 1 },
        clock = LongSupplier { now },
        worker = object : AdasCanMonitor.Worker {
            override fun post(task: Runnable) = task.run()
            override fun startTicks(periodMs: Long, task: Runnable) { ticks = task }
            override fun stopTicks() { ticks = null }
        },
        log = {},
    )

    @Test
    fun aHeldLeftWarningIsNeverReusedForTheNextCarOnTheRight() {
        monitor.open(null)
        monitor.setAccOn(true)
        // Car A sits in the left blind spot; 0x418 reports only on change.
        client!!.onFrame(blindSpot(left = 1, right = 0))
        monitor.observeBlindSpotState(2)
        now = 3_000
        ticks!!.run()
        // Our entry is removed, so no left=0 frame ever arrives. Within the same episode the hold applies.
        now = 4_000
        monitor.observeBlindSpotState(2)
        val sameEpisode = monitor.blindSpotReading()!!
        assertEquals(BlindSpotLevels(1, 0), sameEpisode.levels)
        assertEquals(BS_LEFT_KNOWN_BIT or BS_LEFT_BIT or BS_AGGREGATE_KNOWN_BIT or BS_ANY_BIT, cluster(sameEpisode.levels, 2))

        // Car A leaves (state 1), then car B enters the right blind spot (state 2 again).
        now = 5_000
        monitor.observeBlindSpotState(1)
        now = 6_000
        monitor.observeBlindSpotState(2)
        val nextEpisode = monitor.blindSpotReading()!!
        assertTrue(nextEpisode.held)
        assertEquals(BlindSpotLevels(-1, 0), nextEpisode.levels)
        // Only the unsided warning remains: no left side, the right side unknown, no left automation bit.
        assertEquals(BS_AGGREGATE_KNOWN_BIT or BS_ANY_BIT, cluster(nextEpisode.levels, 2))
        assertEquals(BS_ANY_BIT, BydDataCollector.fillCanBlindSpotWarnings(BS_ANY_BIT, false, false, true, { 2 },
            nextEpisode.levels.left, nextEpisode.levels.right, true, null))
    }

    private fun cluster(levels: BlindSpotLevels, state: Int) = BydDataCollector.packClusterBlindSpotLevels(
        UNAVAILABLE, UNAVAILABLE, { state }, levels.left, levels.right, true, null)

    private fun blindSpot(left: Int, right: Int): ByteArray {
        val frame = ByteArray(CanKey.HEADER_BYTES + 8)
        frame[2] = 0x04
        frame[3] = 0x18
        frame[CanKey.HEADER_BYTES + 1] = (left or (right shl 2)).toByte()
        return frame
    }

    private inner class Markers : CanReceiveTable.Markers {
        override fun list() = markers.toSet()
        override fun exists(key: CanKey) = key in markers
        override fun create(key: CanKey) = markers.add(key)
        override fun delete(key: CanKey) = markers.remove(key) || true
    }
}
