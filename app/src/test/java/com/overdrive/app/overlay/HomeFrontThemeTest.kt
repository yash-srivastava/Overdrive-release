package com.overdrive.app.overlay

import com.overdrive.app.overlay.glass.GlassTheme
import com.overdrive.app.overlay.glass.GlassThemeSpec
import com.overdrive.rails.bar.BarContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OverDrive Launcher's theme on its home-front broadcast: what the extras say (none from an older launcher), kept only
 * while the launcher's process lives, and taken by the floating glass widgets only while their theme is "auto".
 */
class HomeFrontThemeTest {
    private val launcher = Any()
    private val other = Any()

    private class MapExtras(private val m: Map<String, Any>) : HomeFront.Extras {
        override fun has(key: String) = m.containsKey(key)
        override fun string(key: String) = m[key] as? String
        override fun integer(key: String) = m[key] as? Int ?: 0
        override fun bool(key: String) = m[key] as? Boolean ?: false
    }

    private fun said(vararg extras: Pair<String, Any>) = HomeFront.ThemeState.parse(MapExtras(mapOf(*extras)))

    private val coral = 0xFFFF8A6B.toInt()

    private fun full(night: Boolean = true, look: String = BarContract.THEME_LOOK_GLASS, accent: Int = coral) = said(
        BarContract.EXTRA_HOME_FRONT to false, BarContract.EXTRA_HOME_NIGHT to night,
        BarContract.EXTRA_THEME_LOOK to look, BarContract.EXTRA_THEME_ACCENT to accent,
        BarContract.EXTRA_THEME_STYLE to BarContract.THEME_STYLE_LENS, BarContract.EXTRA_THEME_TRANSPARENCY to 80,
        BarContract.EXTRA_THEME_BLUR to 12,
    )

    @Test
    fun theExtrasSayTheLaunchersTheme() {
        val t = full()
        assertNotNull(t)
        t!!
        assertTrue(t.night)
        assertEquals(GlassThemeSpec.Look.GLASS, t.spec.look)
        assertEquals(coral, t.spec.accent)
        assertEquals(GlassThemeSpec.Style.LENS, t.spec.style)
        assertEquals(80, t.spec.transparency)
        assertEquals(12, t.spec.blur)
        assertEquals(GlassThemeSpec.Look.GLASS_DAY, full(night = false, look = BarContract.THEME_LOOK_GLASS_DAY)!!.spec.look)
        assertEquals(GlassThemeSpec.Look.CLEAR, full(look = BarContract.THEME_LOOK_CLEAR)!!.spec.look)
        // the same words are the same theme
        assertEquals(full(), full())
    }

    @Test
    fun anOlderLauncherSaysNoTheme() {
        // today's extras alone: no theme, the widgets keep their own
        assertNull(said(BarContract.EXTRA_HOME_FRONT to true, BarContract.EXTRA_HOME_NIGHT to true,
            BarContract.EXTRA_HOME_TOP to 84, BarContract.EXTRA_HOME_BOTTOM to 0, BarContract.EXTRA_HOME_SHOWS_STATUS to true))
        assertNull(said())
        // a look this app doesn't know, or a theme without its night
        assertNull(said(BarContract.EXTRA_HOME_NIGHT to true, BarContract.EXTRA_THEME_LOOK to "aurora"))
        assertNull(said(BarContract.EXTRA_THEME_LOOK to BarContract.THEME_LOOK_GLASS, BarContract.EXTRA_THEME_ACCENT to coral))
        // the look and the night alone: the look's own accent, Frosted, today's transparency, no blur
        val bare = said(BarContract.EXTRA_HOME_NIGHT to false, BarContract.EXTRA_THEME_LOOK to BarContract.THEME_LOOK_CLEAR)!!
        assertEquals(GlassTheme.referenceAccent(GlassThemeSpec.Look.CLEAR), bare.spec.accent)
        assertEquals(GlassThemeSpec.Style.FROSTED, bare.spec.style)
        assertEquals(GlassThemeSpec.TRANSPARENCY, bare.spec.transparency)
        assertEquals(0, bare.spec.blur)
    }

    @Test
    fun outOfRangeNumbersAreClamped() {
        val t = said(BarContract.EXTRA_HOME_NIGHT to true, BarContract.EXTRA_THEME_LOOK to BarContract.THEME_LOOK_GLASS,
            BarContract.EXTRA_THEME_TRANSPARENCY to -20, BarContract.EXTRA_THEME_BLUR to 400)!!
        assertEquals(0, t.spec.transparency)
        assertEquals(GlassThemeSpec.BLUR_MAX, t.spec.blur)
    }

    @Test
    fun theThemeLivesWithTheLaunchersProcess() {
        val s = HomeFront.ThemeState()
        assertNull(s.theme())
        assertTrue(s.take(full(), launcher))
        assertEquals(full(), s.theme())
        // the same again changes nothing
        assertFalse(s.take(full(), launcher))
        // another process's death says nothing of this one
        assertFalse(s.died(other))
        assertNotNull(s.theme())
        // the launcher's process died: back to no theme, once
        assertTrue(s.died(launcher))
        assertNull(s.theme())
        assertFalse(s.died(launcher))
    }

    @Test
    fun aThemeWithNothingToWatchItByIsNotTaken() {
        val s = HomeFront.ThemeState()
        assertFalse(s.take(full(), null))
        assertNull(s.theme())
    }

    @Test
    fun aBroadcastWithoutAThemeTakesItAway() {
        val s = HomeFront.ThemeState()
        s.take(full(), launcher)
        assertTrue(s.take(null, launcher))
        assertNull(s.theme())
        assertFalse(s.died(launcher))
    }

    @Test
    fun onlyAutoWidgetsFollowTheLauncher() {
        val t = full()!!
        val followed = GlassAppNight.theme("auto", t) { false }
        assertSame(GlassTheme.of(true, t.spec), followed)
        assertEquals(t.spec, followed.spec)
        assertTrue(followed.night)
        // a fixed pick keeps the reference look, launcher or not (its night is the pick's)
        assertSame(GlassTheme.DAY, GlassAppNight.theme("day", t) { false })
        assertSame(GlassTheme.NIGHT, GlassAppNight.theme("night", t) { true })
        // no launcher theme: the app's own, exactly as before
        assertSame(GlassTheme.NIGHT, GlassAppNight.theme("auto", null) { true })
        assertSame(GlassTheme.DAY, GlassAppNight.theme("auto", null) { false })
    }

    @Test
    fun theLaunchersDeathTakesTheWidgetsBackToTheirOwnTheme() {
        val s = HomeFront.ThemeState()
        s.take(full(night = false, look = BarContract.THEME_LOOK_GLASS_DAY), launcher)
        val before = GlassAppNight.theme("auto", s.theme()) { true }
        assertNotNull(before.spec)
        assertFalse(before.night) // Glass Day, though the app's own theme is night
        s.died(launcher)
        assertSame(GlassTheme.NIGHT, GlassAppNight.theme("auto", s.theme()) { true })
    }

    @Test
    fun theClusterFollowsTheLaunchersNightWhileItsProcessLives() {
        val c = HomeFront.ClusterNight()
        assertNull(c.night())
        assertTrue(c.take(true, launcher))
        assertEquals(true, c.night())
        assertFalse(c.take(true, launcher)) // the same night again: nothing to tell
        assertTrue(c.take(false, launcher))
        assertEquals(false, c.night())
        // another process's death says nothing of this one's
        assertFalse(c.died(other))
        assertEquals(false, c.night())
        assertTrue(c.died(launcher))
        assertNull(c.night())
        assertFalse(c.died(launcher))
    }

    @Test
    fun theSettingOffOrAnOlderLauncherLeavesTheClusterItsOwn() {
        val c = HomeFront.ClusterNight()
        c.take(true, launcher)
        // the setting switched off: the broadcast leaves the extra out
        assertTrue(c.take(null, launcher))
        assertNull(c.night())
        assertNull(c.alive())
        assertFalse(c.died(launcher))
        // nothing to watch the process by: nothing is taken
        assertFalse(c.take(true, null))
        assertNull(c.night())
    }
}
