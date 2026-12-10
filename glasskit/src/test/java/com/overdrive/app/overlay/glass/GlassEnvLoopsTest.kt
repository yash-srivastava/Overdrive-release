package com.overdrive.app.overlay.glass

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which loops run: none of the car's while its readings aren't live, the usual rules otherwise. */
class GlassEnvLoopsTest {
    @Test
    fun nothingTheCarDrivesMovesWhileItsReadingsArentLive() {
        val env = GlassEnv()
        env.carLive = false
        for (kind in GlassEnv.Loop.values()) {
            assertFalse("$kind parked", env.allows(kind, stale = false))
            env.driving = true
            assertFalse("$kind driving", env.allows(kind, stale = false))
            env.driving = false
        }
    }

    @Test
    fun liveReadingsKeepTheUsualRules() {
        val env = GlassEnv()
        assertTrue(env.allows(GlassEnv.Loop.AMBIENT, stale = false))
        assertTrue(env.allows(GlassEnv.Loop.DRIVE, stale = false))
        assertTrue(env.allows(GlassEnv.Loop.URGENT, stale = false))
        env.driving = true
        assertFalse(env.allows(GlassEnv.Loop.AMBIENT, stale = false))
        assertTrue(env.allows(GlassEnv.Loop.DRIVE, stale = false))
        // the overlay's own stale fog stops them all, as before
        assertFalse(env.allows(GlassEnv.Loop.URGENT, stale = true))
        env.reduceMotion = true
        assertFalse(env.allows(GlassEnv.Loop.DRIVE, stale = false))
        assertTrue(env.allows(GlassEnv.Loop.URGENT, stale = false))
    }

    @Test
    fun aCopyCarriesTheLink() {
        val a = GlassEnv()
        a.carLive = false
        a.readingsAtMs = 123L
        a.readingsCaption = "As of 18:42"
        val b = GlassEnv()
        b.copyFrom(a)
        assertFalse(b.carLive)
        assertTrue(b.readingsAtMs == 123L && b.readingsCaption == "As of 18:42")
    }
}
