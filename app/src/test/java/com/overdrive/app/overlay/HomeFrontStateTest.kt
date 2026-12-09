package com.overdrive.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the main app's floating windows take from OverDrive's home: only while it is in front, and only what it said; and
 * the look it said last, kept away from the front for what the home shows outside its window.
 */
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
        val s = HomeFront.State(false, true, 120, 120, true)
        assertNull(s.night)
        assertEquals(0, s.topPx)
        assertEquals(0, s.bottomPx)
        assertFalse(s.showsStatus)
        assertEquals(HomeFront.State.AWAY, s)
    }

    @Test
    fun inFrontItsLookWinsOverTheApps() {
        val dark = HomeFront.State(true, true, 0, 0, true)
        assertTrue(dark.night(false))
        val light = HomeFront.State(true, false, 0, 0, true)
        assertFalse(light.night(true))
        assertTrue(light.showsStatus)
    }

    @Test
    fun anOlderHomeKeepsTheAppsLookAndTheFloatingPill() {
        // it says nothing of its look nor of the chips
        val s = HomeFront.State(true, null, 0, 0, false)
        assertTrue(s.night(true))
        assertFalse(s.night(false))
        assertFalse(s.showsStatus)
    }

    @Test
    fun theHomesLookIsKeptWhetherInFrontOrAway() {
        // what a map in a pane or a layout slot keeps to: the look as the home said it last, in front or not
        val l = HomeFront.LastLook()
        assertNull(l.night())
        assertTrue(l.take(true))
        assertEquals(true, l.night())
        // the same look again (the home left the front, saying it) changes nothing
        assertFalse(l.take(true))
        // it turned to day while away
        assertTrue(l.take(false))
        assertEquals(false, l.night())
        // an older home says nothing of its look: what was said stays
        assertFalse(l.take(null))
        assertEquals(false, l.night())
        // its process died: nothing is known any more, and once only
        assertTrue(l.forget())
        assertNull(l.night())
        assertFalse(l.forget())
    }

    @Test
    fun theLiftsAreTheHomesStripAndBarClampedToTheScreen() {
        val s = HomeFront.State(true, true, 120, 106, true)
        assertEquals(120, s.topPx)
        assertEquals(106, s.bottomPx)
        assertEquals(0, HomeFront.State(true, true, -1, -5, true).bottomPx)
        assertEquals(0, HomeFront.State(true, true, -1, -5, true).topPx)
        assertEquals(600, HomeFront.State(true, true, 0, 5000, true).bottomPx)
        assertEquals(400, HomeFront.State(true, true, 5000, 0, true).topPx)
    }
}
