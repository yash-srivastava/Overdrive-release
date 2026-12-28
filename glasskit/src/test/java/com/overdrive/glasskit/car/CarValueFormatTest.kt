package com.overdrive.glasskit.car

import com.overdrive.glasskit.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Car value tile's reading as shown: units the car shows, decimals, the dash, the words, its range's fill. */
class CarValueFormatTest {
    private val names: Map<Int, String> = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    private val words = CarValueFormat.Words { names[it] ?: "?" }
    private val metric = CarValueFormat.Units()
    private val imperial = CarValueFormat.Units(miles = true, fahrenheit = true, tyre = "psi", currency = "$")

    private fun sig(key: String) = CarSignals.of(key)!!

    @Test
    fun unknownIsADashThatKeepsItsUnit() {
        val f = CarValueFormat.format(sig("soc"), null, metric, words)
        assertEquals(CarValueFormat.DASH, f.text)
        assertEquals("%", f.unit)
        assertFalse(f.known)
        assertTrue(f.fraction.isNaN())
        // a reading of the wrong kind is no reading either
        assertFalse(CarValueFormat.format(sig("soc"), "lots", metric, words).known)
        assertFalse(CarValueFormat.format(sig("soc"), Double.NaN, metric, words).known)
    }

    @Test
    fun theSetTemperatureIsTheCarsOwnDial() {
        // climate-parity: whole degrees, LO and HI at the ends (no unit after them), whatever decimals the tile asks for
        val s = sig("ac_setpoint")
        fun shown(c: Double, u: CarValueFormat.Units = metric, decimals: Int = -1) = CarValueFormat.format(s, c, u, words, decimals)
        assertEquals("22", shown(22.0).text)
        assertEquals("°C", shown(22.0).unit)
        assertEquals("22", shown(22.0, decimals = 2).text)
        assertEquals("LO", shown(17.0).text)
        assertEquals("", shown(17.0).unit)
        assertEquals("HI", shown(33.0).text)
        assertEquals("", shown(33.0).unit)
        assertEquals(0f, shown(17.0).fraction, 0f)
        assertEquals(1f, shown(33.0).fraction, 0f)
        // a Fahrenheit car's own figures (core carries them as °C to the nearest half)
        assertEquals("72", shown(22.0, imperial).text)
        assertEquals("°F", shown(22.0, imperial).unit)
        assertEquals("LO", shown(18.0, imperial).text)
        assertEquals("HI", shown(33.0, imperial).text)
        // unknown: the dash, as every reading
        assertEquals(CarValueFormat.DASH, CarValueFormat.format(s, null, metric, words).text)
    }

    @Test
    fun numbersFollowTheCarsUnits() {
        assertEquals("100", CarValueFormat.format(sig("speed"), 100.0, metric, words).text)
        assertEquals("km/h", CarValueFormat.format(sig("speed"), 100.0, metric, words).unit)
        val mph = CarValueFormat.format(sig("speed"), 100.0, imperial, words)
        assertEquals("62", mph.text)
        assertEquals("mph", mph.unit)
        assertEquals("72", CarValueFormat.format(sig("cabin_temp"), 22.2, imperial, words).text)
        assertEquals("°F", CarValueFormat.format(sig("cabin_temp"), 22.2, imperial, words).unit)
        assertEquals("22.0", CarValueFormat.format(sig("cabin_temp"), 22.0, metric, words).text)
        assertEquals("249", CarValueFormat.format(sig("ev_range_km"), 400.0, imperial, words).text)
        assertEquals("mi", CarValueFormat.format(sig("ev_range_km"), 400.0, imperial, words).unit)
        // tyres in the home's unit; the lowest tyre's kPa too
        assertEquals("36.0", CarValueFormat.format(sig("tyre_fl"), 2.48, imperial, words).text)
        assertEquals("2.48", CarValueFormat.format(sig("tyre_fl"), 2.48, metric, words).text)
        assertEquals("bar", CarValueFormat.format(sig("tyre_lowest"), 240.0, metric, words).unit)
        assertEquals("2.40", CarValueFormat.format(sig("tyre_lowest"), 240.0, metric, words).text)
        val kpa = CarValueFormat.Units(tyre = "kpa")
        assertEquals("240", CarValueFormat.format(sig("tyre_lowest"), 240.0, kpa, words).text)
        assertEquals("kPa", CarValueFormat.format(sig("tyre_lowest"), 240.0, kpa, words).unit)
    }

    @Test
    fun ownersDecimalsWin() {
        assertEquals("13.24", CarValueFormat.format(sig("aux_12v_v"), 13.237, metric, words, decimals = 2).text)
        assertEquals("13", CarValueFormat.format(sig("aux_12v_v"), 13.237, metric, words, decimals = 0).text)
        assertEquals("13.2", CarValueFormat.format(sig("aux_12v_v"), 13.237, metric, words).text)
        // no "-0", the language's separator
        assertEquals("0", CarValueFormat.format(sig("power"), -0.2, metric, words, decimals = 0).text)
        assertEquals("1,5", CarValueFormat.format(sig("power"), 1.5, metric, words, decimals = 1, separator = ',').text)
    }

    @Test
    fun aCostCarriesItsCurrencyFirst() {
        val f = CarValueFormat.format(sig("trip_cost"), 1.849, imperial, words)
        assertEquals("1.85", f.text)
        assertEquals("$", f.unit)
        assertTrue(f.unitFirst)
    }

    @Test
    fun aRangesFillIsWhereTheReadingSits() {
        assertEquals(.5f, CarValueFormat.format(sig("soc"), 50.0, metric, words).fraction, 1e-4f)
        assertEquals(1f, CarValueFormat.format(sig("soc"), 140.0, metric, words).fraction, 0f)
        assertEquals(0f, CarValueFormat.format(sig("soc"), -3.0, metric, words).fraction, 0f)
    }

    @Test
    fun yesNoEnumAndTextSayTheirWords() {
        val door = CarValueFormat.format(sig("door_driver"), true, metric, words)
        assertEquals("cv_w_open", door.text)
        assertEquals(true, door.on)
        assertEquals("cv_w_closed", CarValueFormat.format(sig("door_driver"), false, metric, words).text)
        assertNull(CarValueFormat.format(sig("door_driver"), null, metric, words).on)
        assertEquals("cv_w_sport", CarValueFormat.format(sig("drive_mode"), "sport", metric, words).text)
        assertEquals(CarValueFormat.DASH, CarValueFormat.format(sig("drive_mode"), "warp", metric, words).text)
        assertEquals("cv_w_pothole", CarValueFormat.format(sig("hazard_type"), 1.0, metric, words).text)
        assertEquals("Home", CarValueFormat.format(sig("location_zone"), " Home ", metric, words).text)
        assertFalse(CarValueFormat.format(sig("location_zone"), "", metric, words).known)
    }

    @Test
    fun stylesFollowTheReadingsType() {
        assertEquals(CarValueFormat.STYLE_NUMBER, CarValueFormat.styleOf(sig("soc"), null))
        assertEquals(CarValueFormat.STYLE_GAUGE, CarValueFormat.styleOf(sig("soc"), "gauge"))
        assertEquals(CarValueFormat.STYLE_ONOFF, CarValueFormat.styleOf(sig("door_driver"), null))
        // a style the reading can't take falls back to its default
        assertEquals(CarValueFormat.STYLE_ONOFF, CarValueFormat.styleOf(sig("door_driver"), "gauge"))
        assertEquals(CarValueFormat.STYLE_TEXT, CarValueFormat.styleOf(sig("location_zone"), "bar"))
        for (s in CarSignals.ALL) assertTrue(s.key, CarValueFormat.styles(s).isNotEmpty())
    }
}

/** Car values: a tile's own range, warning bounds and unit. */
class CarValueFormatTileTest {
    private val words = CarValueFormat.Words { "w$it" }
    private val metric = CarValueFormat.Units()

    @Test
    fun aTilesOwnRangeAndWarningBounds() {
        val soc = CarSignals.of("soc")!!
        val plain = CarValueFormat.format(soc, 25.0, metric, words)
        org.junit.Assert.assertEquals(.25f, plain.fraction, 1e-4f)
        org.junit.Assert.assertFalse(plain.warn)
        val own = CarValueFormat.format(soc, 25.0, metric, words, range = CarValueFormat.Bounds(20.0, 30.0, warnBelow = 30.0))
        org.junit.Assert.assertEquals(.5f, own.fraction, 1e-4f)
        org.junit.Assert.assertTrue(own.warn)
        // a range upside down is no range of its own
        val upside = CarValueFormat.format(soc, 25.0, metric, words, range = CarValueFormat.Bounds(30.0, 20.0))
        org.junit.Assert.assertEquals(.25f, upside.fraction, 1e-4f)
        org.junit.Assert.assertTrue(CarValueFormat.Bounds(warnAbove = 90.0).warns(91.0))
        org.junit.Assert.assertFalse(CarValueFormat.Bounds(warnAbove = 90.0).warns(90.0))
    }

    @Test
    fun aTileMayPickItsOwnUnit() {
        val speed = CarSignals.of("speed")!!
        org.junit.Assert.assertEquals(listOf("kmh", "mph"), CarValueFormat.unitChoices(speed))
        val mph = CarValueFormat.unitsFor(speed, metric, "mph")
        org.junit.Assert.assertEquals("mph", CarValueFormat.format(speed, 100.0, mph, words).unit)
        // another kind's word is ignored
        org.junit.Assert.assertEquals(metric, CarValueFormat.unitsFor(speed, metric, "psi"))
        val tyre = CarSignals.of("tyre_fl")!!
        org.junit.Assert.assertEquals("psi", CarValueFormat.format(tyre, 2.4, CarValueFormat.unitsFor(tyre, metric, "psi"), words).unit)
        // typed bounds go back to the catalog's unit
        val f = CarValueFormat.unitsFor(CarSignals.of("cabin_temp")!!, metric, "f")
        org.junit.Assert.assertEquals(20.0, CarValueFormat.toCatalog(CarSignals.of("cabin_temp")!!, f, 68.0), 1e-6)
        org.junit.Assert.assertEquals(68.0, CarValueFormat.toShown(CarSignals.of("cabin_temp")!!, f, 20.0), 1e-6)
        org.junit.Assert.assertEquals(emptyList<String>(), CarValueFormat.unitChoices(CarSignals.of("soc")!!))
        org.junit.Assert.assertEquals("°F", CarValueFormat.unitSymbol("f"))
    }
}
