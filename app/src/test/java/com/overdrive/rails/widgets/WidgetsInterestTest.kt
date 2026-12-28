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
        // 4 added the dashcam recording, which asks for no interest; 5 the Widget Builder readings, asked for by group;
        // 6 the live power while a power card shows; 7 the joined network while the Connections dropdown is open;
        // 8 the car values, asked for by key (setValueKeys), not by interest bits; 9 the audio sources while a Music card
        // shows, and afresh while the source picker is open; 10 the update offer and its install, which ask for none;
        // 11 (climate-vents) the air vents while a climate panel is open; 12 (lights) the light switches while the Lights
        // panel is
        assertEquals(12, WidgetsContract.VERSION)
        val audio = WidgetsContract.INTEREST_AUDIO or WidgetsContract.INTEREST_AUDIO_PICKER
        for (v in 3..WidgetsContract.VERSION) {
            assertEquals(weather or air, WidgetsContract.interestOf(v, weather or air))
            // the owner hides the air quality: the weather alone
            assertEquals(weather, WidgetsContract.interestOf(v, weather))
            assertEquals(charging, WidgetsContract.interestOf(v, charging))
            assertEquals(0, WidgetsContract.interestOf(v, 0))
            assertEquals(WidgetsContract.INTEREST_CONNECTIONS, WidgetsContract.interestOf(v, WidgetsContract.INTEREST_CONNECTIONS))
            assertEquals(audio, WidgetsContract.interestOf(v, audio))
            assertEquals(WidgetsContract.INTEREST_AIR_VENTS, WidgetsContract.interestOf(v, WidgetsContract.INTEREST_AIR_VENTS))
            assertEquals(WidgetsContract.INTEREST_LIGHTS, WidgetsContract.interestOf(v, WidgetsContract.INTEREST_LIGHTS))
        }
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
        val bits = intArrayOf(WidgetsContract.INTEREST_CHARGING, WidgetsContract.INTEREST_TRIP, weather, air,
            WidgetsContract.INTEREST_SIGNALS_PEDALS, WidgetsContract.INTEREST_SIGNALS_ROAD, WidgetsContract.INTEREST_SIGNALS_TERRAIN,
            WidgetsContract.INTEREST_POWER, WidgetsContract.INTEREST_CONNECTIONS, WidgetsContract.INTEREST_AUDIO,
            WidgetsContract.INTEREST_AUDIO_PICKER, WidgetsContract.INTEREST_AIR_VENTS, WidgetsContract.INTEREST_LIGHTS)
        var all = 0
        for (b in bits) {
            assertEquals(0, all and b)
            all = all or b
        }
    }
}
