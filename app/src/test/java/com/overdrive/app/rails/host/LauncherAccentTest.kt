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
