package com.overdrive.app.ui.util

import com.overdrive.app.ui.util.SafeKeepClipClient.ClipState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeKeepEventStateTest {
    private fun st(state: String, progress: Int = 0, locked: Boolean = false, link: String? = null) =
        ClipState(state, progress, null, link, locked)

    private val event = listOf("event_1.mp4" to 300L, "dvr_p_1.mp4" to 100L)

    @Test
    fun theLeastAdvancedVideoWinsAndProgressCountsBothVideosBytes() {
        val c = SafeKeepClipClient.combine(event, mapOf(
            "event_1.mp4" to st("saved", 100, link = "https://x"),
            "dvr_p_1.mp4" to st("uploading", 40)))!!
        assertEquals("uploading", c.state.state)
        assertEquals(85, c.state.progress)   // (300 * 100 + 100 * 40) / 400
        assertEquals("https://x", c.state.link)
    }

    @Test
    fun lockedOnlyWhenBothArePartlyWhenOne() {
        val partly = SafeKeepClipClient.combine(event, mapOf(
            "event_1.mp4" to st("saved", locked = true), "dvr_p_1.mp4" to st("saved")))!!
        assertTrue(partly.partly)
        assertFalse(partly.state.locked)
        val both = SafeKeepClipClient.combine(event, mapOf(
            "event_1.mp4" to st("saved", locked = true), "dvr_p_1.mp4" to st("saved", locked = true)))!!
        assertTrue(both.state.locked)
        assertFalse(both.partly)
    }

    @Test
    fun aVideoOutsideTheRulesDoesNotPullASavedEventDown() {
        val c = SafeKeepClipClient.combine(event, mapOf(
            "event_1.mp4" to st("saved", 100), "dvr_p_1.mp4" to st("none")))!!
        assertEquals("saved", c.state.state)
    }

    @Test
    fun noStateForThe360VideoMeansNoPill() {
        assertNull(SafeKeepClipClient.combine(event, mapOf("dvr_p_1.mp4" to st("saved"))))
    }
}
