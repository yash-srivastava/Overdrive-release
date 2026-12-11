package com.overdrive.app.rails.host

import com.overdrive.app.byd.BydVehicleData
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * seatcaps: core says a seat lacks heating or ventilation only when the car says so consistently: BYD's "not
 * available" answer five times in a row over a minute while the car is on (DiLink 3/4), or DiLink 5's configuration.
 * A level above off, or a configuration that has it, is YES; no answer, a single answer or one that ever said a level is
 * never NO; and the car going off starts the run again.
 */
class SeatFitmentTest {
    private val yes = VehicleSnapshot.YES
    private val no = VehicleSnapshot.NO
    private val unknown = VehicleSnapshot.UNKNOWN
    private val na = SeatFitment.NOT_AVAILABLE
    private val driver = 0
    private val passenger = 1

    /** [n] answers of [raw] for [seat]'s heating, [stepMs] apart from [from]. */
    private fun SeatFitment.answers(raw: Int, n: Int, stepMs: Long = 15_000L, from: Long = 0L, seat: Int = driver, heat: Boolean = true) {
        for (i in 0 until n) read(seat, heat, raw, from + i * stepMs)
    }

    @Test
    fun noAnswerAndAFewAreUnknown() {
        val f = SeatFitment()
        for (seat in 0..1) for (heat in listOf(true, false)) assertEquals(unknown, f.fitted(seat, heat))
        f.answers(BydVehicleData.UNAVAILABLE, 20)
        assertEquals(unknown, f.fitted(driver, true))
        // one "not available", or four over a minute, is not yet consistent
        f.answers(na, 1)
        assertEquals(unknown, f.fitted(driver, true))
        val g = SeatFitment()
        g.answers(na, 4, stepMs = 30_000L)
        assertEquals(unknown, g.fitted(driver, true))
        // five in quick succession are not a minute's worth
        val h = SeatFitment()
        h.answers(na, 5, stepMs = 1_000L)
        assertEquals(unknown, h.fitted(driver, true))
        assertTrue(h.wantsRead(driver, true))
    }

    @Test
    fun aMinuteOfNotAvailableWhileOnIsNo() {
        val f = SeatFitment()
        f.answers(na, 5) // 0 … 60 s
        assertEquals(no, f.fitted(driver, true))
        assertFalse(f.wantsRead(driver, true)) // not read again this drive
        // only that seat and function
        assertEquals(unknown, f.fitted(passenger, true))
        assertEquals(unknown, f.fitted(driver, false))
        // ventilation goes to its max level (4) before it is "not available"
        val v = SeatFitment()
        v.answers(na, 5, seat = passenger, heat = false)
        assertEquals(no, v.fitted(passenger, false))
        // a missed answer inside the run neither breaks it nor counts
        val m = SeatFitment()
        for (i in 0 until 6) {
            m.read(driver, true, na, i * 15_000L)
            m.read(driver, true, BydVehicleData.UNAVAILABLE, i * 15_000L + 7_000L)
        }
        assertEquals(no, m.fitted(driver, true))
    }

    @Test
    fun anythingElseBreaksTheRun() {
        val f = SeatFitment()
        f.answers(na, 3)
        f.read(driver, true, 0, 45_000L) // an odd answer: not the same every time
        f.answers(na, 4, from = 60_000L)
        assertEquals(unknown, f.fitted(driver, true))
        f.answers(na, 1, from = 120_000L)
        assertEquals(no, f.fitted(driver, true))
    }

    @Test
    fun aSeatThatEverAnsweredALevelIsNeverMissing() {
        val f = SeatFitment()
        f.read(driver, true, 1, 0L) // "off": the register is there
        assertEquals(unknown, f.fitted(driver, true))
        assertFalse(f.wantsRead(driver, true))
        f.answers(na, 10, from = 1_000L)
        assertEquals(unknown, f.fitted(driver, true))
        // a level above off is YES, read or reported
        f.read(passenger, true, 3, 0L)
        assertEquals(yes, f.fitted(passenger, true))
        f.level(driver, false, 2)
        assertEquals(yes, f.fitted(driver, false))
        f.level(passenger, false, 0)
        assertEquals(unknown, f.fitted(passenger, false))
        // and a seat found missing that reports a level after all has it
        val g = SeatFitment()
        g.answers(na, 5)
        assertEquals(no, g.fitted(driver, true))
        g.level(driver, true, 1)
        assertEquals(yes, g.fitted(driver, true))
    }

    @Test
    fun theCarGoingOffStartsTheRunAgain() {
        val f = SeatFitment()
        f.answers(na, 4)
        f.carOff()
        f.answers(na, 1, from = 60_000L)
        assertEquals(unknown, f.fitted(driver, true))
        f.answers(na, 5, from = 100_000L)
        assertEquals(no, f.fitted(driver, true))
        // a new drive asks again (the NO was this drive's)
        f.carOff()
        assertEquals(unknown, f.fitted(driver, true))
        assertTrue(f.wantsRead(driver, true))
        // what a seat proved stays
        f.level(passenger, true, 2)
        f.carOff()
        assertEquals(yes, f.fitted(passenger, true))
    }

    @Test
    fun diLink5sConfigurationSaysIt() {
        val f = SeatFitment()
        f.config(driver, false, 1)
        f.config(passenger, false, 0)
        assertEquals(yes, f.fitted(driver, false))
        assertEquals(no, f.fitted(passenger, false))
        f.config(passenger, false, BydVehicleData.UNAVAILABLE)
        assertEquals(unknown, f.fitted(passenger, false))
        // a reported level beats a configuration that says none
        f.config(passenger, false, 0)
        f.level(passenger, false, 1)
        assertEquals(yes, f.fitted(passenger, false))
    }
}
