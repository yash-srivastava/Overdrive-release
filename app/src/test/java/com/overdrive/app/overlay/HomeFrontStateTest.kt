package com.overdrive.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the main app's floating windows take from OverDrive's home: only while it is in front, and only what it said. */
class HomeFrontStateTest {

    @Test
    fun awayTheAppsOwnLookAndNoLift() {
        val s = HomeFront.State.AWAY
        assertFalse(s.front)
        assertNull(s.night)
        assertEquals(0, s.bottomPx)
        assertFalse(s.showsStatus)
        assertTrue(s.night(true))
        assertFalse(s.night(false))
    }

    @Test
    fun aHomeThatLeftKeepsNothingItSaid() {
        val s = HomeFront.State(false, true, 120, true)
        assertNull(s.night)
        assertEquals(0, s.bottomPx)
        assertFalse(s.showsStatus)
        assertEquals(HomeFront.State.AWAY, s)
    }

    @Test
    fun inFrontItsLookWinsOverTheApps() {
        val dark = HomeFront.State(true, true, 0, true)
        assertTrue(dark.night(false))
        val light = HomeFront.State(true, false, 0, true)
        assertFalse(light.night(true))
        assertTrue(light.showsStatus)
    }

    @Test
    fun anOlderHomeKeepsTheAppsLookAndTheFloatingPill() {
        // it says nothing of its look nor of the chips
        val s = HomeFront.State(true, null, 0, false)
        assertTrue(s.night(true))
        assertFalse(s.night(false))
        assertFalse(s.showsStatus)
    }

    @Test
    fun theLiftIsTheHomesBarClampedToTheScreen() {
        assertEquals(106, HomeFront.State(true, true, 106, true).bottomPx)
        assertEquals(0, HomeFront.State(true, true, -5, true).bottomPx)
        assertEquals(600, HomeFront.State(true, true, 5000, true).bottomPx)
    }
}
