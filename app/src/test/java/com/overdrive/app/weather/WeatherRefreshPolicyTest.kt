package com.overdrive.app.weather

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** lv2-weather: how often core asks Open-Meteo, per caller, what it sends, and how it backs off when offline. */
class WeatherRefreshPolicyTest {
    private val min = 60_000L
    private val t0 = 1_796_544_000_000L
    private val lat = 3.14
    private val lon = 101.69

    @Test
    fun onlyTheRoundedPointIsSent() {
        assertEquals(3.14, WeatherRefreshPolicy.round2(3.14159), 0.0)
        assertEquals(-0.13, WeatherRefreshPolicy.round2(-0.1263), 0.0)
        assertEquals(101.69, WeatherRefreshPolicy.round2(101.6942), 0.0)
        assertEquals("3.14,101.69", String.format(java.util.Locale.US, "%.2f,%.2f",
            WeatherRefreshPolicy.round2(3.141592), WeatherRefreshPolicy.round2(101.694178)))
    }

    @Test
    fun distancesAreKilometres() {
        // 0.05° of longitude near the equator is about 5.5 km
        assertEquals(5.55, WeatherRefreshPolicy.km(lat, lon, lat, lon + 0.05), 0.05)
        assertEquals(0.0, WeatherRefreshPolicy.km(lat, lon, lat, lon), 1e-9)
        assertTrue(WeatherRefreshPolicy.km(lat, lon, lat + 0.05, lon) > WeatherRefreshPolicy.MOVED_KM)
    }

    @Test
    fun theCardRefreshesEveryTwentyMinutesOrAfterAFiveKilometreMove() {
        val age = WeatherRefreshPolicy.WIDGET_MAX_AGE_MS
        val floor = WeatherRefreshPolicy.WIDGET_MOVED_FLOOR_MS
        fun due(after: Long, toLat: Double = lat, toLon: Double = lon) =
            WeatherRefreshPolicy.due(t0, lat, lon, toLat, toLon, t0 + after, age, floor)
        assertFalse(due(19 * min))
        assertTrue(due(20 * min))
        // moved 5.5 km: once ten minutes have passed, not before
        assertFalse(due(9 * min, toLon = lon + 0.05))
        assertTrue(due(11 * min, toLon = lon + 0.05))
        // moved 3 km: the usual twenty minutes
        assertFalse(due(15 * min, toLon = lon + 0.027))
        assertTrue(WeatherRefreshPolicy.due(0L, 0.0, 0.0, lat, lon, t0, age, floor))
    }

    /** lv2-aqi: the card's air quality, hourly while the card shows it, never while the owner hides it. */
    @Test
    fun theCardsAirQualityIsAskedForOnlyWhileItShows() {
        fun due(wanted: Boolean, airAt: Long, at: Long, toLat: Double = lat, failAt: Long = 0L, failures: Int = 0) =
            WeatherRefreshPolicy.airDue(wanted, airAt, lat, lon, toLat, lon, at, failAt, failures)
        // shown: none yet is due, then hourly
        assertTrue(due(true, 0L, t0))
        assertFalse(due(true, t0, t0 + 59 * min))
        assertTrue(due(true, t0, t0 + 60 * min))
        // or 5 km away, ten minutes on
        assertFalse(due(true, t0, t0 + 9 * min, toLat = lat + 0.1))
        assertTrue(due(true, t0, t0 + 10 * min, toLat = lat + 0.1))
        // hidden: never, however old or far (no hourly call)
        assertFalse(due(false, 0L, t0))
        assertFalse(due(false, t0, t0 + 5 * 60 * min))
        assertFalse(due(false, t0, t0 + 10 * min, toLat = lat + 0.1))
        // shown again: due at once when it is old, not before
        assertTrue(due(true, t0, t0 + 5 * 60 * min))
        assertFalse(due(true, t0, t0 + 30 * min))
        // and failures still back off
        assertFalse(due(true, 0L, t0 + min, failAt = t0, failures = 1))
        assertTrue(due(true, 0L, t0 + 2 * min, failAt = t0, failures = 1))
    }

    @Test
    fun theAutomationsKeepTheirTenMinuteCache() {
        val age = WeatherRefreshPolicy.AUTOMATION_MAX_AGE_MS
        assertFalse(WeatherRefreshPolicy.due(t0, lat, lon, lat + 1.0, lon, t0 + 9 * min, age, age))
        assertTrue(WeatherRefreshPolicy.due(t0, lat, lon, lat, lon, t0 + 10 * min, age, age))
    }

    @Test
    fun aClockThatWentBackMakesItDue() {
        assertTrue(WeatherRefreshPolicy.due(t0, lat, lon, lat, lon, t0 - 1, WeatherRefreshPolicy.WIDGET_MAX_AGE_MS,
            WeatherRefreshPolicy.WIDGET_MOVED_FLOOR_MS))
    }

    @Test
    fun failuresBackOffToTwentyMinutes() {
        assertEquals(0L, WeatherRefreshPolicy.backoffMs(0))
        assertEquals(2 * min, WeatherRefreshPolicy.backoffMs(1))
        assertEquals(4 * min, WeatherRefreshPolicy.backoffMs(2))
        assertEquals(8 * min, WeatherRefreshPolicy.backoffMs(3))
        assertEquals(16 * min, WeatherRefreshPolicy.backoffMs(4))
        assertEquals(20 * min, WeatherRefreshPolicy.backoffMs(5))
        assertEquals(20 * min, WeatherRefreshPolicy.backoffMs(30))
        assertTrue(WeatherRefreshPolicy.backedOff(t0 + min, t0, 1))
        assertFalse(WeatherRefreshPolicy.backedOff(t0 + 3 * min, t0, 1))
        assertTrue(WeatherRefreshPolicy.backedOff(t0 + 15 * min, t0, 4))
        assertFalse(WeatherRefreshPolicy.backedOff(t0 + min, t0, 0))
        // the clock went back: try again
        assertFalse(WeatherRefreshPolicy.backedOff(t0 - min, t0, 3))
    }

    @Test
    fun assistantForecastHonorsFailureBackoffEvenWithNoCacheOrAfterMoving() {
        fun due(fetchedAt: Long, after: Long, toLat: Double = lat, failures: Int = 1) =
            WeatherRefreshPolicy.forecastDue(fetchedAt, lat, lon, toLat, lon, t0 + after,
                WeatherRefreshPolicy.ASSISTANT_MAX_AGE_MS, WeatherRefreshPolicy.ASSISTANT_MOVED_FLOOR_MS,
                t0, failures)

        assertFalse(due(0L, min))
        assertTrue(due(0L, 2 * min))
        assertFalse(due(t0 - 20 * min, min))
        assertTrue(due(t0 - 20 * min, 2 * min))
        assertFalse(due(t0 - min, min, toLat = lat + 0.1))
        assertTrue(due(t0 - min, 2 * min, toLat = lat + 0.1))
        assertFalse(due(t0 - min, 2 * min)) // still fresh
        assertTrue(due(0L, 0L, failures = 0))
    }

    @Test
    fun noLocationIsNotAPlace() {
        assertFalse(WeatherRefreshPolicy.usable(0.0, 0.0))
        assertFalse(WeatherRefreshPolicy.usable(Double.NaN, 1.0))
        assertFalse(WeatherRefreshPolicy.usable(91.0, 1.0))
        assertFalse(WeatherRefreshPolicy.usable(1.0, -181.0))
        assertTrue(WeatherRefreshPolicy.usable(lat, lon))
        assertTrue(WeatherRefreshPolicy.usable(0.0, 12.5))
    }
}
