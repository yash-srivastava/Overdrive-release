package com.overdrive.app.rails.host

import com.overdrive.app.byd.BydVehicleData
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * The launcher's bar shows seat ventilation keys only once the car reported a ventilation level. A DiLink 3/4 collector
 * writes 0 for a level it couldn't read, so on a car without ventilated seats (which answers 65535) the rails said
 * "off" and the bar would have offered the keys. A 0 now reaches the rails only from a complete seat read.
 */
class SeatVentReadingTest {
    private val unknown = VehicleSnapshot.UNKNOWN
    private val na = BydVehicleData.UNAVAILABLE

    private fun vent(cool: IntArray?, di5: Boolean, atMs: Long): IntArray {
        val out = IntArray(2)
        DaemonVehicleSource.seatVent(out, cool, di5, atMs)
        return out
    }

    @Test
    fun aLegacyZeroCountsOnlyFromACompleteSeatRead() {
        // All four seat levels answered: off is off.
        assertArrayEquals(intArrayOf(0, 0), vent(intArrayOf(0, 0), di5 = false, atMs = 1_700_000_000_000L))
        assertArrayEquals(intArrayOf(0, 2), vent(intArrayOf(0, 2), di5 = false, atMs = 1_700_000_000_000L))
        // Not all of them answered (a car without ventilated seats, or one asleep): the collector's 0 is no reading.
        assertArrayEquals(intArrayOf(unknown, unknown), vent(intArrayOf(0, 0), di5 = false, atMs = 0L))
        // A level above off always is one (a seat event, or a read that answered).
        assertArrayEquals(intArrayOf(1, unknown), vent(intArrayOf(1, 0), di5 = false, atMs = 0L))
        assertArrayEquals(intArrayOf(unknown, 3), vent(intArrayOf(0, 3), di5 = false, atMs = 0L))
    }

    @Test
    fun diLink5AndMissingLevelsAreAsBefore() {
        // DiLink 5 keeps a level it couldn't read unavailable, so its 0 is a reading.
        assertArrayEquals(intArrayOf(0, 1), vent(intArrayOf(0, 1), di5 = true, atMs = 0L))
        assertArrayEquals(intArrayOf(unknown, 0), vent(intArrayOf(na, 0), di5 = true, atMs = 0L))
        // No levels, short arrays and out-of-range values read unknown on both.
        for (di5 in listOf(false, true)) for (atMs in listOf(0L, 5L)) {
            assertArrayEquals(intArrayOf(unknown, unknown), vent(null, di5, atMs))
            assertArrayEquals(intArrayOf(if (atMs > 0L || di5) 0 else unknown, unknown), vent(intArrayOf(0), di5, atMs))
            assertArrayEquals(intArrayOf(unknown, unknown), vent(intArrayOf(4, -3), di5, atMs))
        }
    }
}
