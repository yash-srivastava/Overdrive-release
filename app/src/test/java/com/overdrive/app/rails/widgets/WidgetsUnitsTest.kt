package com.overdrive.app.rails.widgets

import com.overdrive.app.byd.BydVehicleData
import com.overdrive.rails.widgets.WidgetsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** lv2-units: the units core sends the launcher with the widgets extension's range. */
class WidgetsUnitsTest {
    private val none = BydVehicleData.UNAVAILABLE

    @Test
    fun aSetpointSaysTheCarsUnitOnItsOwn() {
        assertEquals("C", WidgetsSources.temperatureUnit(1, 22, none))
        assertEquals("F", WidgetsSources.temperatureUnit(0, 72, none))
        assertEquals("F", WidgetsSources.temperatureUnit(none, none, 70))
        // the dial reads 64..91 only in Fahrenheit, whatever the getter says
        assertEquals("F", WidgetsSources.temperatureUnit(1, 80, none))
        // a dormant getter reads 0 too: a Celsius dial wins
        assertEquals("C", WidgetsSources.temperatureUnit(0, 22, none))
    }

    @Test
    fun theGetterAloneCountsOnlyForCelsius() {
        assertEquals("C", WidgetsSources.temperatureUnit(1, none, none))
        assertNull(WidgetsSources.temperatureUnit(0, none, none))
        assertNull(WidgetsSources.temperatureUnit(none, none, none))
        // a setpoint outside both dials (no reading) is no witness
        assertNull(WidgetsSources.temperatureUnit(0, 40, 0))
    }

    @Test
    fun theUnitsTravelInTheRangeSection() {
        val a = WidgetsState()
        assertNull(a.distanceUnit)
        assertNull(a.temperatureUnit)
        val b = WidgetsState()
        b.distanceUnit = WidgetsState.UNIT_MI
        assertEquals(WidgetsState.SECTION_RANGE, b.differingSections(a))
        b.distanceUnit = null
        b.temperatureUnit = WidgetsState.UNIT_F
        assertEquals(WidgetsState.SECTION_RANGE, b.differingSections(a))
        b.distanceUnit = WidgetsState.UNIT_MI
        a.copyFrom(b, WidgetsState.SECTION_RANGE)
        assertEquals(WidgetsState.UNIT_MI, a.distanceUnit)
        assertEquals(WidgetsState.UNIT_F, a.temperatureUnit)
        assertEquals(0, b.differingSections(a))
        a.reset(WidgetsState.SECTION_RANGE)
        assertNull(a.distanceUnit)
        assertNull(a.temperatureUnit)
    }
}
