package com.overdrive.app.rails.host

import com.overdrive.app.byd.light.AmbientPalette
import com.overdrive.app.byd.light.LightConstants
import com.overdrive.rails.accent.AccentContract
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** lv2-ambientaccent: the action's editor offers the car's colours once read, and the launcher's answer reads plainly. */
class LauncherAccentTest {
    @After
    fun forget() = LauncherAccent.carPalette(null)

    @Test
    fun theEditorOffersTheCarsOwnColoursOnceTheRailsReadThem() {
        assertArrayEquals(LightConstants.AMBIENT_COLOURS, LauncherAccent.carColours())
        LauncherAccent.carPalette(AmbientPalette.carPalette(7, true, null))
        assertArrayEquals(AmbientPalette.DILINK5_SEVEN_COLOURS, LauncherAccent.carColours())
        LauncherAccent.carPalette(null)
        assertArrayEquals(LightConstants.AMBIENT_COLOURS, LauncherAccent.carColours())
    }

    @Test
    fun aDiLink5PaletteIsWaitedForBrieflyAndNotReadAgainOnceKnown() {
        // the vehicle page's handler reads it over the bridge in the background: look again soon (a memory read)
        assertEquals(DaemonVehicleSource.AMBIENT_PALETTE_DI5_WAIT_MS, DaemonVehicleSource.ambientPalettePeriod(false, true))
        assertTrue(DaemonVehicleSource.AMBIENT_PALETTE_DI5_WAIT_MS <= 2_000L)
        // a fact of the trim: no bridge read (and the app service it starts) every few minutes
        assertEquals(Long.MAX_VALUE, DaemonVehicleSource.ambientPalettePeriod(true, true))
        // DiLink 3/4: one SDK getter
        assertEquals(DaemonVehicleSource.AMBIENT_PALETTE_RETRY_MS, DaemonVehicleSource.ambientPalettePeriod(false, false))
        assertEquals(DaemonVehicleSource.AMBIENT_PALETTE_MS, DaemonVehicleSource.ambientPalettePeriod(true, false))
    }

    @Test
    fun theLaunchersRepliesAreSaidPlainly() {
        val set = LauncherAccent.of("coral", AccentContract.STATUS_OK, false)
        assertTrue(set.ok())
        assertEquals(LauncherAccent.Outcome.SET, set.outcome)
        assertTrue(set.message, set.message.contains("coral"))
        val back = LauncherAccent.of("ambient", AccentContract.STATUS_OK, true)
        assertTrue(back.message, back.message.contains("matches the ambient light again"))
        val refused = LauncherAccent.of("coral", AccentContract.STATUS_REFUSED, false)
        assertFalse(refused.ok())
        assertEquals(LauncherAccent.Outcome.REFUSED, refused.outcome)
        val unknown = LauncherAccent.of("#123456", AccentContract.STATUS_INVALID, false)
        assertEquals(LauncherAccent.Outcome.INVALID, unknown.outcome)
        assertTrue(unknown.message, unknown.message.contains("#123456"))
    }
}
