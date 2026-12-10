package com.overdrive.app.rails.widgets

import com.overdrive.app.geo.PlaceResult
import com.overdrive.app.weather.WeatherForecast
import com.overdrive.app.weather.WeatherTemperature
import com.overdrive.rails.widgets.WidgetsState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** lv2-weather: core's forecast into the widgets extension's weather section. */
class WidgetsWeatherTest {
    private fun kl(): WeatherForecast = WeatherForecast.parse(
        JSONObject(javaClass.getResourceAsStream("/weather/forecast-kl.json")!!.bufferedReader().use { it.readText() }),
        3.14, 101.69, 1_796_544_300_000L)!!

    @Test
    fun nowTodayAndTheHoursFromNowFillTheSection() {
        val f = kl()
        val out = WidgetsState()
        val now = 1_796_544_000_000L + 20 * 60_000L
        WidgetsSources.weatherFill(out, f, now)
        assertEquals(f.fetchedAtMs, out.weatherAtMs)
        assertEquals(27.3f, out.weatherTempC, 1e-4f)
        assertEquals(80, out.weatherCode)
        assertEquals(WidgetsState.YES, out.weatherIsDay)
        assertEquals(0, out.weatherWindDeg)
        assertEquals(92, out.weatherHumidityPct)
        assertEquals(4.8f, out.weatherUv, 1e-4f)
        assertEquals(100, out.weatherCloudPct)
        assertEquals(3440, out.weatherVisibilityM)
        assertEquals(480, out.weatherUtcOffsetMin)
        assertEquals(2, out.weatherDayCount)
        assertEquals(f.dayStartMs[0], out.weatherDayAtMs[0])
        assertEquals(32.4f, out.weatherHighC[0], 1e-4f)
        assertEquals(f.sunsetMs[1], out.weatherSunsetMs[1])
        // the hour holding now first, then as many as the section takes
        assertEquals(WidgetsState.WEATHER_HOURS_MAX, out.weatherHourCount)
        assertEquals(f.hourAtMs[16], out.weatherHourAtMs[0])
        assertEquals(f.hourCode[17], out.weatherHourCode[1])
        assertEquals(98, out.weatherHourPrecipPct[1])
        assertEquals(WidgetsState.NO, out.weatherHourIsDay[4])
    }

    @Test
    fun laterTheDaysAndHoursMoveOn() {
        val f = kl()
        val out = WidgetsState()
        // tomorrow, 02:00 local: today is the second day; 22 hours of the series are left
        val now = f.dayStartMs[1] + 2 * 3_600_000L + 60_000L
        WidgetsSources.weatherFill(out, f, now)
        assertEquals(1, out.weatherDayCount)
        assertEquals(f.dayStartMs[1], out.weatherDayAtMs[0])
        assertEquals(22, out.weatherHourCount)
        assertEquals(f.hourAtMs[26], out.weatherHourAtMs[0])
        // past the series: no hours, never stale ones
        val late = WidgetsState()
        WidgetsSources.weatherFill(late, f, f.hourAtMs[47] + 3_600_000L)
        assertEquals(0, late.weatherHourCount)
    }

    @Test
    fun unknownsStayUnknown() {
        val o = JSONObject("""{"utc_offset_seconds":0,"hourly":{"time":[1796544000],"weather_code":[null]}}""")
        val f = WeatherForecast.parse(o, 1.0, 1.0, 1_796_544_000_000L)!!
        val out = WidgetsState()
        WidgetsSources.weatherFill(out, f, 1_796_544_000_000L)
        assertTrue(out.weatherTempC.isNaN())
        assertEquals(WidgetsState.UNKNOWN, out.weatherCode)
        assertEquals(WidgetsState.UNKNOWN, out.weatherIsDay)
        assertEquals(WidgetsState.UNKNOWN, out.weatherHumidityPct)
        assertEquals(0, out.weatherDayCount)
        assertEquals(1, out.weatherHourCount)
        assertEquals(WidgetsState.UNKNOWN, out.weatherHourCode[0])
    }

    @Test
    fun theStatusSaysWhyThereIsNone() {
        assertEquals(WidgetsState.WEATHER_READY, WidgetsSources.weatherStatus(WeatherTemperature.STATUS_READY))
        assertEquals(WidgetsState.WEATHER_NO_LOCATION, WidgetsSources.weatherStatus(WeatherTemperature.STATUS_NO_LOCATION))
        assertEquals(WidgetsState.WEATHER_LOADING, WidgetsSources.weatherStatus(WeatherTemperature.STATUS_LOADING))
        assertEquals(WidgetsState.WEATHER_UNAVAILABLE, WidgetsSources.weatherStatus(WeatherTemperature.STATUS_UNAVAILABLE))
        assertEquals(WidgetsState.UNKNOWN, WidgetsSources.weatherStatus(99))
    }

    @Test
    fun thePlaceIsTheOwnersZoneOrTheTown() {
        fun place(name: String, district: String, city: String, source: PlaceResult.Source) =
            PlaceResult(name, district, city, "Malaysia", "MY", "en", source, 1L)
        assertEquals("Home", WidgetsSources.placeLabel(place("Home", "", "", PlaceResult.Source.SAFEZONE)))
        assertEquals("Kuala Lumpur", WidgetsSources.placeLabel(place("Bangsar, Kuala Lumpur", "Bangsar", "Kuala Lumpur", PlaceResult.Source.NOMINATIM)))
        assertEquals("Bangsar", WidgetsSources.placeLabel(place("Bangsar", "Bangsar", "", PlaceResult.Source.CACHE)))
        assertNull(WidgetsSources.placeLabel(place(" ", "", "", PlaceResult.Source.CACHE)))
        assertNull(WidgetsSources.placeLabel(null))
        assertEquals(48, WidgetsSources.placeLabel(place("x".repeat(80), "", "", PlaceResult.Source.CACHE))!!.length)
    }
}
