package com.overdrive.app.weather

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * lv2-weather: Open-Meteo replies as core asks for them (fixtures fetched for public city centres: Kuala Lumpur in
 * showers, London's local ISO times, Tromsø in polar night, Sydney, Denver), the cache's own JSON, and the air.
 */
class WeatherForecastTest {
    private fun fixture(name: String): JSONObject =
        JSONObject(javaClass.getResourceAsStream("/weather/$name")!!.bufferedReader().use { it.readText() })

    private fun parse(name: String, at: Long = 1_796_544_300_000L) =
        WeatherForecast.parse(fixture(name), 3.14, 101.69, at)!!

    @Test
    fun theCurrentConditionsAndBothSeriesParse() {
        val f = parse("forecast-kl.json")
        assertEquals(28_800, f.utcOffsetSec)
        assertEquals(27.3, f.tempC, 1e-9)
        assertEquals(34.3, f.feelsC, 1e-9)
        assertEquals(80, f.code)
        assertEquals(1, f.isDay)
        assertEquals(92, f.humidityPct)
        // 360° is north, as 0°
        assertEquals(0, f.windDeg)
        assertEquals(4.75, f.uv, 1e-9)
        assertEquals(0.52, f.precipMm, 1e-9)
        assertEquals(3440.0, f.visibilityM, 1e-9)
        assertEquals(1_796_544_000_000L, f.currentAtMs)
        assertEquals(48, f.hourAtMs.size)
        assertEquals(1_796_486_400_000L, f.hourAtMs[0])
        assertEquals(2, f.dayStartMs.size)
        assertEquals(1_796_486_400_000L, f.dayStartMs[0])
        assertEquals(32.4f, f.dayHighC[0], 1e-6f)
        assertEquals(25.0f, f.dayLowC[0], 1e-6f)
        assertEquals(1_796_511_940_000L, f.sunriseMs[0])
        assertEquals(1_796_554_962_000L, f.sunsetMs[0])
        assertEquals(95, f.dayCode[0])
        assertEquals(98, f.dayPrecipPct[0])
        assertEquals(8.25f, f.dayUvMax[0], 1e-6f)
    }

    @Test
    fun theHoursAheadAreReadFromTheOneHoldingNow() {
        val f = parse("forecast-kl.json")
        val now = 1_796_544_000_000L + 5 * 60_000L
        assertEquals(16, f.hourIndexAt(now))
        assertEquals(0, f.dayIndexAt(now))
        assertEquals(83, f.meanPrecip(now, 6))
        val slots = f.precipSlots(now, 6)
        assertEquals(6, slots.size)
        // the place's local hours (UTC+8)
        assertArrayEquals(intArrayOf(16, 96), slots[0])
        assertArrayEquals(intArrayOf(21, 58), slots[5])
        assertEquals("2026-12-06", f.localDate(0))
        assertEquals("2026-12-07", f.localDate(1))
        // past the series: nothing, never a guess
        assertEquals(-1, f.hourIndexAt(f.hourAtMs[47] + 3_600_000L))
        assertEquals(-1, f.meanPrecip(f.hourAtMs[47] + 3_600_000L, 6))
        assertEquals(0, f.precipSlots(f.hourAtMs[47] + 3_600_000L, 6).size)
    }

    @Test
    fun localIsoTimesReadAsTheSameInstants() {
        val f = parse("forecast-london-iso.json")
        assertEquals(0, f.utcOffsetSec)
        assertEquals(1_796_544_000_000L, f.hourAtMs[8])
        assertEquals(8.9, f.tempC, 1e-9)
        assertEquals(1_796_515_200_000L, f.dayStartMs[0])
        assertEquals(1_796_543_400_000L, f.sunriseMs[0])
        assertEquals("2026-12-06", f.localDate(0))
    }

    @Test
    fun aPolarNightHasNoSunriseAndAMissingUvStaysUnknown() {
        val f = parse("forecast-tromso.json")
        assertEquals(0L, f.sunriseMs[0])
        assertEquals(0L, f.sunsetMs[0])
        assertEquals(0L, f.sunriseMs[1])
        assertTrue(f.uv.isNaN())
        assertEquals(63, f.code)
        assertEquals(0, f.isDay)
        assertEquals(3_600, f.utcOffsetSec)
    }

    @Test
    fun otherHemispheresAndAnOmittedFieldParse() {
        val s = parse("forecast-sydney.json")
        assertEquals(39_600, s.utcOffsetSec)
        assertEquals(0, s.code)
        assertEquals(1_796_475_600_000L, s.dayStartMs[0])
        // that reply was asked without the UV index
        assertTrue(s.uv.isNaN())
        val d = parse("forecast-denver.json")
        assertEquals(-25_200, d.utcOffsetSec)
        assertEquals(0.1, d.tempC, 1e-9)
        assertEquals(75, d.dayCode[0])
    }

    @Test
    fun anErrorOrAnEmptyReplyIsNoForecast() {
        assertNull(WeatherForecast.parse(fixture("error-400.json"), 1.0, 1.0, 1L))
        assertNull(WeatherForecast.parse(JSONObject(), 1.0, 1.0, 1L))
        assertNull(WeatherForecast.parse(null, 1.0, 1.0, 1L))
        // a reply with the hours alone still forecasts
        val hoursOnly = JSONObject("""{"utc_offset_seconds":0,"hourly":{"time":[1796544000],"temperature_2m":[null],"weather_code":[61]}}""")
        val f = WeatherForecast.parse(hoursOnly, 1.0, 1.0, 1L)!!
        assertTrue(f.tempC.isNaN())
        assertTrue(f.hourTempC[0].isNaN())
        assertEquals(61, f.hourCode[0])
        assertEquals(WeatherForecast.NONE, f.hourPrecipPct[0])
    }

    @Test
    fun outOfRangeValuesAreUnknownNotClamped() {
        val o = JSONObject("""{"current":{"time":1,"temperature_2m":999,"weather_code":150,"relative_humidity_2m":-4,"wind_direction_10m":400,"is_day":3},
            "hourly":{"time":[1796544000],"temperature_2m":[12.5]}}""")
        val f = WeatherForecast.parse(o, 1.0, 1.0, 1L)!!
        assertTrue(f.tempC.isNaN())
        assertEquals(WeatherForecast.NONE, f.code)
        assertEquals(WeatherForecast.NONE, f.humidityPct)
        assertEquals(WeatherForecast.NONE, f.windDeg)
        assertEquals(WeatherForecast.NONE, f.isDay)
    }

    @Test
    fun theDiskCacheKeepsEveryField() {
        val f = parse("forecast-kl.json")
        val g = WeatherForecast.fromJson(JSONObject(f.toJson().toString()))!!
        assertEquals(f.lat, g.lat, 0.0)
        assertEquals(f.fetchedAtMs, g.fetchedAtMs)
        assertEquals(f.utcOffsetSec, g.utcOffsetSec)
        assertEquals(f.tempC, g.tempC, 1e-9)
        assertEquals(f.code, g.code)
        assertEquals(f.windDeg, g.windDeg)
        assertArrayEquals(f.hourAtMs, g.hourAtMs)
        assertArrayEquals(f.hourTempC, g.hourTempC, 1e-6f)
        assertArrayEquals(f.hourCode, g.hourCode)
        assertArrayEquals(f.hourPrecipPct, g.hourPrecipPct)
        assertArrayEquals(f.hourIsDay, g.hourIsDay)
        assertArrayEquals(f.sunriseMs, g.sunriseMs)
        assertArrayEquals(f.dayHighC, g.dayHighC, 1e-6f)
        // NaN survives as unknown
        val t = WeatherForecast.fromJson(JSONObject(parse("forecast-tromso.json").toJson().toString()))!!
        assertTrue(t.uv.isNaN())
        assertNull(WeatherForecast.fromJson(JSONObject("{}")))
        assertNull(WeatherForecast.fromJson(null))
    }

    @Test
    fun localHoursFollowThePlacesClockChange() {
        // Lisbon goes from UTC+0 to UTC+1 at 01:00 UTC on 28 March 2027; the reply's offset is the one at fetch time
        val o = JSONObject("""{"utc_offset_seconds":0,"timezone":"Europe/Lisbon",
            "hourly":{"time":[1806192000,1806199200],"temperature_2m":[11.0,12.0],"precipitation_probability":[10,20]}}""")
        val f = WeatherForecast.parse(o, 38.72, -9.14, 1_806_192_000_000L)!!
        assertEquals("Europe/Lisbon", f.zone)
        assertEquals(0, f.localHour(1_806_192_000_000L))
        assertEquals(3, f.localHour(1_806_199_200_000L))
        // the cache keeps the zone
        assertEquals("Europe/Lisbon", WeatherForecast.fromJson(JSONObject(f.toJson().toString()))!!.zone)
        // without one, the offset at fetch time
        val g = WeatherForecast.parse(JSONObject("""{"utc_offset_seconds":3600,"hourly":{"time":[1806192000],"temperature_2m":[1.0]}}"""), 1.0, 1.0, 1L)!!
        assertNull(g.zone)
        assertEquals(1, g.localHour(1_806_192_000_000L))
    }

    @Test
    fun theAirReplyParses() {
        val a = WeatherAir.parse(fixture("air-kl.json"), 3.14, 101.69, 5L)!!
        assertEquals(19.4, a.pm25, 1e-9)
        assertEquals(73, a.usAqi)
        assertEquals(105, a.euAqi)
        val b = WeatherAir.fromJson(JSONObject(a.toJson().toString()))!!
        assertEquals(a.usAqi, b.usAqi)
        assertEquals(a.fetchedAtMs, b.fetchedAtMs)
        assertNull(WeatherAir.parse(fixture("error-400.json"), 1.0, 1.0, 1L))
        assertNull(WeatherAir.parse(JSONObject("""{"current":{"time":1}}"""), 1.0, 1.0, 1L))
    }
}
