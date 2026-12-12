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
    fun theAmbientClockStandsStillThroughEveryRestAndRunsWithTheUptimeOtherwise() {
        val env = GlassEnv()
        assertTrue(env.ambientMs(5_000L) == 5_000L)
        env.holdAmbient(true, 10_000L)
        assertTrue(env.ambientHeld)
        assertTrue(env.ambientMs(10_000L) == 10_000L && env.ambientMs(70_000L) == 10_000L)
        // the same rest again changes nothing
        env.holdAmbient(true, 50_000L)
        assertTrue(env.ambientMs(70_000L) == 10_000L)
        env.holdAmbient(false, 70_000L)
        assertFalse(env.ambientHeld)
        assertTrue(env.ambientMs(70_000L) == 10_000L && env.ambientMs(71_000L) == 11_000L)
        env.holdAmbient(true, 80_000L)
        env.holdAmbient(false, 100_000L)
        assertTrue(env.ambientMs(100_000L) == 20_000L)
        // a rest leaves the loops' own rules alone (a breathing pulse keeps its look, held on its frame)
        assertTrue(env.allows(GlassEnv.Loop.AMBIENT, stale = false))
        val copy = GlassEnv()
        env.holdAmbient(true, 120_000L)
        copy.copyFrom(env)
        assertTrue(copy.ambientHeld && copy.ambientMs(200_000L) == 40_000L)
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
