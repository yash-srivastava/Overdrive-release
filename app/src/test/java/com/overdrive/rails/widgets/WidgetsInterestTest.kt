package com.overdrive.rails.widgets

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * lv2-aqi: what a launcher asks core for. From version 3 it says whether its weather card shows the air quality
 * ([WidgetsContract.INTEREST_AIR]); an older one can't, and its card always showed it.
 */
class WidgetsInterestTest {
    private val weather = WidgetsContract.INTEREST_WEATHER
    private val air = WidgetsContract.INTEREST_AIR
    private val charging = WidgetsContract.INTEREST_CHARGING

    @Test
    fun aCurrentLauncherIsTakenAtItsWord() {
        assertEquals(3, WidgetsContract.VERSION)
        assertEquals(weather or air, WidgetsContract.interestOf(3, weather or air))
        // the owner hides the air quality: the weather alone
        assertEquals(weather, WidgetsContract.interestOf(3, weather))
        assertEquals(charging, WidgetsContract.interestOf(3, charging))
        assertEquals(0, WidgetsContract.interestOf(3, 0))
    }

    @Test
    fun anOlderLaunchersWeatherCardKeepsItsAirQuality() {
        assertEquals(weather or air, WidgetsContract.interestOf(2, weather))
        assertEquals(weather or air or charging, WidgetsContract.interestOf(1, weather or charging))
        // no weather card in sight: nothing for the air either
        assertEquals(charging, WidgetsContract.interestOf(2, charging))
        assertEquals(0, WidgetsContract.interestOf(2, 0))
    }

    @Test
    fun theBitsAreTheirOwn() {
        val bits = intArrayOf(WidgetsContract.INTEREST_CHARGING, WidgetsContract.INTEREST_TRIP, weather, air)
        var all = 0
        for (b in bits) {
            assertEquals(0, all and b)
            all = all or b
        }
    }
}
