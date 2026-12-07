package com.overdrive.app.automation.condition

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** lv2-daynight: night between sunset and sunrise, also when the sunset falls after local midnight. */
class SunTimesNightTest {
    @Test
    fun anOrdinaryDay() {
        val st = SolarCalculator.SunTimes(6 * 60, 18 * 60, false, false)
        assertTrue(st.isNightAt(5 * 60 + 59))
        assertFalse(st.isNightAt(6 * 60))
        assertFalse(st.isNightAt(12 * 60))
        assertTrue(st.isNightAt(18 * 60))
        assertTrue(st.isNightAt(23 * 60))
    }

    @Test
    fun aSunsetAfterMidnightIsNotNightAllDay() {
        // Reykjavik in late June: up at 02:55, down at 00:03 the next morning
        val st = SolarCalculator.SunTimes(2 * 60 + 55, 3, false, false)
        assertFalse(st.isNightAt(1)) // still before the sunset just after midnight
        assertTrue(st.isNightAt(3))
        assertTrue(st.isNightAt(2 * 60))
        assertFalse(st.isNightAt(2 * 60 + 55))
        assertFalse(st.isNightAt(12 * 60))
        assertFalse(st.isNightAt(23 * 60 + 59))
    }

    @Test
    fun polarDayAndNight() {
        assertFalse(SolarCalculator.SunTimes(0, 1439, true, false).isNightAt(0))
        assertTrue(SolarCalculator.SunTimes(0, 1439, false, true).isNightAt(12 * 60))
    }

    @Test
    fun kolkataInDecember() {
        val st = SolarCalculator.compute(LocalDate.of(2026, 12, 7), 22.53, 88.37, ZoneId.of("Asia/Kolkata"))!!
        assertTrue(st.isNightAt(1 * 60 + 36))
        assertFalse(st.isNightAt(12 * 60))
        assertTrue(st.isNightAt(19 * 60))
    }
}
