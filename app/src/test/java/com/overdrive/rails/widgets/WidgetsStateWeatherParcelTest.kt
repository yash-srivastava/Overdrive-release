package com.overdrive.rails.widgets

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * lv2-weather: the weather section on the wire, between cores and launchers of different ages (a byte-exact Parcel
 * stand-in in the unit tests' android.os): new to new, an older core (no section), an older launcher (skips it by its
 * size, as a reader skips any section it doesn't know), a shorter or longer section, and counts a section can't hold.
 */
class WidgetsStateWeatherParcelTest {
    private fun sample(): WidgetsState = WidgetsState().apply {
        calibratedKm = 412; distanceUnit = WidgetsState.UNIT_KM; temperatureUnit = WidgetsState.UNIT_C
        weatherStatus = WidgetsState.WEATHER_READY
        weatherAtMs = 1_796_544_300_000L
        weatherTempC = 27.3f; weatherFeelsC = 34.3f; weatherWindKmh = 2f; weatherPrecipMm = 0.5f; weatherUv = 4.8f
        weatherCode = 80; weatherIsDay = WidgetsState.YES; weatherWindDeg = 0; weatherHumidityPct = 92
        weatherCloudPct = 100; weatherVisibilityM = 3440; weatherUtcOffsetMin = 480
        weatherDayCount = 2
        for (d in 0 until 2) {
            weatherDayAtMs[d] = 1_796_486_400_000L + d * 86_400_000L
            weatherHighC[d] = 32.4f + d; weatherLowC[d] = 25f - d; weatherUvMax[d] = 8.3f
            weatherSunriseMs[d] = 1_796_511_940_000L + d * 86_400_000L; weatherSunsetMs[d] = 1_796_554_962_000L + d * 86_400_000L
            weatherDayCode[d] = 95 - d * 15; weatherDayPrecipPct[d] = 98 + d
        }
        weatherHourCount = WidgetsState.WEATHER_HOURS_MAX
        for (i in 0 until WidgetsState.WEATHER_HOURS_MAX) {
            weatherHourAtMs[i] = 1_796_544_000_000L + i * 3_600_000L
            weatherHourTempC[i] = 27f - i * 0.25f
            weatherHourCode[i] = if (i % 2 == 0) 80 else 3
            weatherHourPrecipPct[i] = 96 - i * 3
            weatherHourIsDay[i] = if (i < 4) WidgetsState.YES else WidgetsState.NO
        }
        airAtMs = 1_796_544_100_000L; airPm25 = 19.4f; airUsAqi = 73; airEuAqi = 105
        weatherPlace = "Kuala Lumpur"
    }

    private fun roundTrip(s: WidgetsState): WidgetsState {
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return WidgetsState.CREATOR.createFromParcel(q)
    }

    @Test
    fun aNewCoreAndANewLauncherAgreeOnEveryWeatherField() {
        val a = sample().apply { changed = WidgetsState.SECTIONS_ALL }
        val b = roundTrip(a)
        assertEquals(WidgetsState.SECTIONS_ALL, b.changed)
        assertEquals(0, b.differingSections(a))
        assertEquals("Kuala Lumpur", b.weatherPlace)
        assertEquals(WidgetsState.WEATHER_HOURS_MAX, b.weatherHourCount)
        assertEquals(a.weatherHourAtMs[23], b.weatherHourAtMs[23])
        assertEquals(a.weatherSunsetMs[1], b.weatherSunsetMs[1])
        assertEquals(73, b.airUsAqi)
    }

    @Test
    fun anOlderCoreSendsNoWeatherAndTheCardStaysUnknown() {
        // a core of contract 1 writes its seven sections and nothing more
        val old = sample().apply { changed = (1 shl 7) - 1 }
        val b = roundTrip(old)
        assertEquals((1 shl 7) - 1, b.changed)
        assertEquals(412, b.calibratedKm)
        assertEquals(WidgetsState.UNKNOWN, b.weatherStatus)
        assertEquals(0L, b.weatherAtMs)
        assertEquals(0, b.weatherHourCount)
        // the launcher merges only what came: its cached weather is left alone
        val merged = sample()
        merged.copyFrom(b, b.changed)
        assertEquals(WidgetsState.WEATHER_READY, merged.weatherStatus)
    }

    @Test
    fun aReaderSkipsASectionItDoesNotKnowBySize() {
        // as a launcher of contract 1 skips the weather (bit 7), any reader skips a later writer's bit 20
        // (bit 9 is the Widget Builder readings since contract 5: a section of its own is one no reader knows yet)
        val s = sample().apply { changed = WidgetsState.SECTION_RANGE or WidgetsState.SECTION_WEATHER }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        val end = p.dataSize()
        p.setDataPosition(end)
        p.writeInt(12); p.writeInt(7); p.writeLong(99L) // a section from the future: its size, then its fields
        p.setDataPosition(16)
        p.writeInt(WidgetsState.SECTION_RANGE or WidgetsState.SECTION_WEATHER or (1 shl 20))
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsState.SECTION_RANGE or WidgetsState.SECTION_WEATHER, b.changed)
        assertEquals(412, b.calibratedKm)
        assertEquals(80, b.weatherCode)
        assertEquals("Kuala Lumpur", b.weatherPlace)
        assertEquals(p.dataSize(), p.dataPosition())
    }

    @Test
    fun aShorterWeatherSectionLeavesTheRestUnknown() {
        val p = Parcel.obtain()
        p.writeLong(5L); p.writeLong(6L); p.writeInt(WidgetsState.SECTION_WEATHER)
        p.writeInt(16)
        p.writeInt(WidgetsState.WEATHER_READY); p.writeLong(1_796_544_300_000L); p.writeFloat(21.5f)
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsState.SECTION_WEATHER, b.changed)
        assertEquals(WidgetsState.WEATHER_READY, b.weatherStatus)
        assertEquals(21.5f, b.weatherTempC, 0f)
        assertTrue(b.weatherFeelsC.isNaN())
        assertEquals(WidgetsState.UNKNOWN, b.weatherCode)
        assertEquals(0, b.weatherDayCount)
        assertEquals(0, b.weatherHourCount)
        assertEquals(0L, b.airAtMs)
        assertNull(b.weatherPlace)
    }

    @Test
    fun aLongerWeatherSectionIsReadAndItsNewFieldsSkipped() {
        val s = sample().apply { changed = WidgetsState.SECTION_WEATHER }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        // a later writer appended two fields to the weather section, then sent a section of its own
        val size = p.run { setDataPosition(20); readInt() }
        p.setDataPosition(p.dataSize())
        p.writeInt(42); p.writeFloat(1.5f)
        p.writeInt(8); p.writeLong(3L)
        p.setDataPosition(20); p.writeInt(size + 8)
        // (bit 8 is the recording section since contract 4: a section of its own is one no reader knows yet)
        p.setDataPosition(16); p.writeInt(WidgetsState.SECTION_WEATHER or (1 shl 20))
        p.setDataPosition(0)
        val b = WidgetsState.CREATOR.createFromParcel(p)
        assertEquals(WidgetsState.SECTION_WEATHER, b.changed)
        assertEquals(0, b.differingSections(s.apply { reset(WidgetsState.SECTIONS_ALL and WidgetsState.SECTION_WEATHER.inv()) }))
        assertEquals("Kuala Lumpur", b.weatherPlace)
    }

    /** A weather section whose fixed head is followed by [tail]. */
    private fun section(tail: Parcel.() -> Unit): WidgetsState {
        val p = Parcel.obtain()
        p.writeLong(1L); p.writeLong(2L); p.writeInt(WidgetsState.SECTION_WEATHER)
        val start = p.dataPosition()
        p.writeInt(0)
        p.writeInt(WidgetsState.WEATHER_READY); p.writeLong(9L)
        for (i in 0 until 5) p.writeFloat(1f)
        for (i in 0 until 7) p.writeInt(0)
        p.tail()
        val end = p.dataPosition()
        p.setDataPosition(start); p.writeInt(end - start - 4)
        p.setDataPosition(0)
        return WidgetsState.CREATOR.createFromParcel(p)
    }

    @Test
    fun countsASectionCannotHoldAreBoundedByItsBytes() {
        // a million days and nothing after them: none read, and the hours' count lies past the end
        val a = section { writeInt(1_000_000) }
        assertEquals(WidgetsState.WEATHER_READY, a.weatherStatus)
        assertEquals(0, a.weatherDayCount)
        assertEquals(0, a.weatherHourCount)
        // five hours said, two sent: the two are kept
        val b = section {
            writeInt(0)
            writeInt(5)
            for (i in 0 until 2) { writeLong(100L + i); writeFloat(10f + i); writeInt(61); writeInt(40); writeInt(WidgetsState.YES) }
        }
        assertEquals(2, b.weatherHourCount)
        assertEquals(101L, b.weatherHourAtMs[1])
        assertEquals(11f, b.weatherHourTempC[1], 0f)
        // more hours than the state holds: the first WEATHER_HOURS_MAX kept, the rest read past
        val c = section {
            writeInt(0)
            writeInt(30)
            for (i in 0 until 30) { writeLong(i.toLong()); writeFloat(0f); writeInt(0); writeInt(0); writeInt(0) }
            writeLong(77L) // the air's time, after them
        }
        assertEquals(WidgetsState.WEATHER_HOURS_MAX, c.weatherHourCount)
        assertEquals(77L, c.airAtMs)
    }

    @Test
    fun theLaunchersDiskCacheKeepsTheWeather() {
        // WidgetsLink saves every section in one parcel and reads it back at a cold start
        val a = sample().apply { changed = WidgetsState.SECTIONS_ALL }
        val b = roundTrip(a)
        val merged = WidgetsState()
        merged.copyFrom(b, WidgetsState.SECTIONS_ALL)
        assertEquals(0, merged.differingSections(a))
    }

    @Test
    fun resetCopyAndDifferCoverTheSection() {
        val a = sample()
        val b = WidgetsState()
        assertEquals(WidgetsState.UNKNOWN, b.weatherStatus)
        assertTrue(b.differingSections(a) and WidgetsState.SECTION_WEATHER != 0)
        b.copyFrom(a, WidgetsState.SECTION_WEATHER)
        assertEquals(0, b.differingSections(a) and WidgetsState.SECTION_WEATHER)
        b.weatherHourTempC[23] = 0f
        assertEquals(WidgetsState.SECTION_WEATHER, b.differingSections(a) and WidgetsState.SECTION_WEATHER)
        b.reset(WidgetsState.SECTION_WEATHER)
        assertEquals(0, b.weatherHourCount)
        assertTrue(b.weatherTempC.isNaN())
        assertNull(b.weatherPlace)
    }
}
