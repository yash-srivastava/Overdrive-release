package com.overdrive.app.navmap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The map's day or night: its own pin, else the home's look in the home's pane or a layout slot, else the app's. */
class MapDayNightTest {
    private fun shown(pin: Boolean?, home: Boolean?, app: Boolean) = MapDayNight.night(pin, shownByHome = true, homeNight = home, appNight = app)
    private fun fullScreen(pin: Boolean?, home: Boolean?, app: Boolean) = MapDayNight.night(pin, shownByHome = false, homeNight = home, appNight = app)

    @Test
    fun aPinnedMapKeepsTheOwnersChoiceWhateverTheHomeSays() {
        for (home in arrayOf(true, false, null)) for (app in booleanArrayOf(true, false)) {
            assertFalse("Light, home $home, app $app", shown(pin = false, home = home, app = app))
            assertTrue("Dark, home $home, app $app", shown(pin = true, home = home, app = app))
            assertFalse(fullScreen(pin = false, home = home, app = app))
            assertTrue(fullScreen(pin = true, home = home, app = app))
        }
    }

    @Test
    fun onAutoTheHomesPaneOrSlotFollowsTheHomeDayAndNight() {
        // a home turned to night frames a dark map even when the app (Android's night mode) says day, and back
        assertTrue(shown(pin = null, home = true, app = false))
        assertFalse(shown(pin = null, home = false, app = true))
        // the home turns: the map turns with it
        var home = false
        assertFalse(shown(null, home, app = false))
        home = true
        assertTrue(shown(null, home, app = false))
        home = false
        assertFalse(shown(null, home, app = false))
    }

    @Test
    fun onAutoWithNoWordFromTheHomeTheAppsOwnLook() {
        // an older home, or none running yet: as before
        assertTrue(shown(pin = null, home = null, app = true))
        assertFalse(shown(pin = null, home = null, app = false))
    }

    @Test
    fun fullScreenAutoStaysTheAppsOwnLook() {
        for (home in arrayOf(true, false, null)) {
            assertTrue(fullScreen(pin = null, home = home, app = true))
            assertFalse(fullScreen(pin = null, home = home, app = false))
        }
    }
}
