package com.overdrive.app.ui.util

import com.overdrive.app.ui.util.PlayerCameraSwitch.Target
import com.overdrive.app.ui.util.PlayerCameraSwitch.target
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerCameraSwitchTest {
    @Test
    fun theOtherVideoOpensAtTheSameMoment() {
        assertEquals(Target(7_000L, 0), target(true, 12_000L, 5_000L))
        assertEquals(Target(12_000L, 0), target(false, 7_000L, 5_000L))
    }

    @Test
    fun aDashcamFrontClipThatStartsFirstKeepsItsOffset() {
        assertEquals(Target(30_000L, 0), target(true, 10_000L, -20_000L))
        assertEquals(Target(10_000L, 0), target(false, 30_000L, -20_000L))
        assertEquals(Target(0L, 0), target(false, 5_000L, -20_000L))
    }

    @Test
    fun beforeItStartsTheHintCountsTheSecondsLeft() {
        assertEquals(Target(0L, 3), target(true, 2_000L, 5_000L))
        assertEquals(Target(0L, 2), target(true, 0L, 1_600L))
    }

    @Test
    fun underASecondLeftShowsNoHint() {
        assertEquals(Target(0L, 0), target(true, 4_600L, 5_000L))
        assertEquals(Target(0L, 0), target(true, 0L, 0L))
    }
}
