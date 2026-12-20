package com.overdrive.app.navmap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Map tile prefetch waits while OverDrive steps back, and only its latest request runs once that is over. */
class PrefetchHoldTest {

    @Test
    fun aRequestRunsAtOnceWhileNothingHolds() {
        val h = PrefetchHold<String>()
        assertTrue(h.request("around 1"))
        assertNull(h.set(false))
    }

    @Test
    fun whileHeldTheLatestRequestWaitsAndRunsOnceOnRelease() {
        val h = PrefetchHold<String>()
        assertNull(h.set(true))
        assertFalse(h.request("around 1"))
        assertFalse(h.request("around 2"))
        assertTrue(h.held)
        assertEquals("around 2", h.set(false))
        // once only
        assertNull(h.set(false))
        assertFalse(h.held)
    }

    @Test
    fun holdingAgainKeepsWhatWaits() {
        val h = PrefetchHold<String>()
        h.set(true)
        h.request("around 1")
        assertNull(h.set(true))
        assertEquals("around 1", h.set(false))
    }
}
