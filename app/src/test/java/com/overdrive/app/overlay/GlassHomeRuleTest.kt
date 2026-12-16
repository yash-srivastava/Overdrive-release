package com.overdrive.app.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1592: glass widgets must not cover the launcher's own panels before home is confirmed. */
class GlassHomeRuleTest {
    private val pkgs = setOf("com.byd.launcher")
    private val homes = setOf("com.byd.launcher.Launcher")

    private fun home(pkg: String?, cls: String?, seen: Boolean, daemon: Boolean, acts: Set<String> = homes) =
        GlassHomeRule.accessibilityHome(pkg, cls, pkgs, acts, seen, daemon)

    @Test
    fun beforeConfirmationUnknownAndNonHomeWindowsHide() {
        assertFalse(home(null, null, seen = false, daemon = false))
        assertFalse(home("com.byd.launcher", null, seen = false, daemon = false))
        assertFalse(home("com.byd.launcher", "com.byd.launcher.AllAppsActivity", seen = false, daemon = false))
        assertFalse(home("com.byd.launcher", "com.byd.launcher.Launcher", seen = false, daemon = false,
            acts = emptySet()))
    }

    @Test
    fun theHomeActivityShowsAtOnce() {
        assertTrue(home("com.byd.launcher", "com.byd.launcher.Launcher", seen = false, daemon = false))
    }

    @Test
    fun otherAppsAlwaysHide() {
        assertFalse(home("com.byd.media", "com.byd.media.Main", seen = true, daemon = true))
    }

    @Test
    fun afterHomeWasSeenLauncherPanelsHideAndUnknownShows() {
        assertFalse(home("com.byd.launcher", "com.byd.launcher.AllAppsActivity", seen = true, daemon = false))
        assertTrue(home(null, null, seen = true, daemon = false))
    }

    @Test
    fun aLauncherWhoseClassNeverMatchesShowsOnceTheDaemonHasAnswered() {
        assertTrue(home("com.byd.launcher", "com.byd.launcher.Trampoline", seen = false, daemon = true))
        assertTrue(home(null, null, seen = false, daemon = true))
    }

    @Test
    fun overDrivesOwnHomeKeepsTheWidgetsOffInEitherMode() {
        // Home Screen mode over its home, and Over every app: its own cards show the same data
        assertTrue(GlassHomeRule.awayFromScreen(homeHidden = false, ourHomeInFront = true))
        assertTrue(GlassHomeRule.awayFromScreen(homeHidden = true, ourHomeInFront = true))
        // another launcher's home in Home Screen mode, and any app in Over every app: unchanged
        assertFalse(GlassHomeRule.awayFromScreen(homeHidden = false, ourHomeInFront = false))
        // any app in Home Screen mode
        assertTrue(GlassHomeRule.awayFromScreen(homeHidden = true, ourHomeInFront = false))
    }
}
