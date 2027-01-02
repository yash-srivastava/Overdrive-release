package com.overdrive.app.ui.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchedClipTest {
    private val id = "a".repeat(32)

    private fun clip(vararg fields: Pair<String, Any>) = RecordingsApiClient.jsonToRecording(
        JSONObject().put("filename", "event_1.mp4").put("path", "/rec/event_1.mp4").put("size", 10)
            .put("mp4Mtime", 100).apply { fields.forEach { (k, v) -> put(k, v) } })!!

    @Test
    fun onlyANewClipTheDaemonIndexesCanBeMarked() {
        assertEquals(WatchedClip(id, 10, 100), WatchedClip.fromArg(WatchedClip.toArg(clip("id" to id, "watched" to false))))
        assertNull(WatchedClip.fromArg(WatchedClip.toArg(clip("id" to id, "watched" to true))))
        assertNull(WatchedClip.fromArg(WatchedClip.toArg(clip())))
    }

    /** The first position at which the clip counts as watched, from [positions] read every 250 ms. */
    private fun watchedAt(positions: Iterable<Long>, durationMs: Long) =
        PlayedTime(250).let { played -> positions.firstOrNull { played.tick(it, durationMs) } }

    @Test
    fun threeSecondsInOneGoCount() {
        assertEquals(3_000L, watchedAt(0L..60_000L step 250, 60_000))
        assertEquals(23_000L, watchedAt(20_000L..60_000L step 250, 60_000))
        assertEquals(3_000L, watchedAt(0L..60_000L step 250, -1))
    }

    @Test
    fun seeksAndStallsAreNotPlayed() {
        assertNull(watchedAt((0L..60_000L step 5_000).flatMap { it..it + 1_000L step 250 }, 60_000))
        assertNull(watchedAt((60_000L downTo 0L step 5_000).flatMap { it..it + 1_000L step 250 }, 60_000))
        assertNull(watchedAt(List(100) { 1_000L }, 60_000))
    }

    @Test
    fun aShortClipCountsNearItsEnd() {
        assertEquals(1_500L, watchedAt(0L..2_000L step 250, 2_000))
        assertNull(watchedAt(1_000L..2_000L step 250, 2_000))
        // Its last ticks came late: the player's end is the last position.
        assertEquals(2_000L, watchedAt(listOf(200L, 600L, 1_100L, 2_000L), 2_000))
    }

    @Test
    fun aResetStartsAgain() {
        val played = PlayedTime(250)
        assertFalse((0L..2_750L step 250).any { played.tick(it, 60_000) })
        played.reset()
        assertFalse((2_750L..5_500L step 250).any { played.tick(it, 60_000) })
        assertTrue(played.tick(5_750, 60_000))
    }
}
