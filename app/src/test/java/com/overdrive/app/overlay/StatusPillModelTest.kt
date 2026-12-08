package com.overdrive.app.overlay

import com.overdrive.app.overlay.StatusPillModel.ClipIcon
import com.overdrive.app.overlay.StatusPillModel.RecLabel
import com.overdrive.app.overlay.StatusPillModel.Tone
import com.overdrive.rails.bar.HomeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The status pill's segments, over other apps and as the OverDrive home's chips: the same rules for both, so the
 * recording and microphone states read the same wherever they show.
 */
class StatusPillModelTest {
    private fun input(block: StatusPillModel.Input.() -> Unit = {}) = StatusPillModel.Input().apply {
        accOn = true
        daemonReachable = true
        gear = "D"
        block()
    }

    private fun model(block: StatusPillModel.Input.() -> Unit = {}) = StatusPillModel.of(input(block))

    private val labels = StatusPillModel.Labels("OFF", "REC", "PROX", "MIC", "CLIP", "TRIP")

    @Test
    fun recordingOffStillShowsTheAnchor() {
        val m = model { mode = "NONE" }
        assertTrue(m.recShown)
        assertEquals(RecLabel.OFF, m.recLabel)
        assertEquals(Tone.OFF, m.recTone)
        assertFalse(m.recIconActive)
        // no mode set: no microphone, even with audio on
        assertFalse(model { mode = "NONE"; audioEnabled = true }.micShown)
    }

    @Test
    fun recordingIsGreen() {
        val m = model { mode = "CONTINUOUS"; isRecording = true }
        assertEquals(Tone.LIVE, m.recTone)
        assertEquals(RecLabel.REC, m.recLabel)
        assertTrue(m.recIconActive)
    }

    @Test
    fun theDeferredRecordWindowIsGreenButAWedgedEncoderIsRed() {
        assertEquals(Tone.LIVE, model { mode = "CONTINUOUS"; modeActive = true; pipelineRunning = true }.recTone)
        assertEquals(Tone.FAULT, model { mode = "CONTINUOUS"; modeActive = true; pipelineRunning = true; wedged = true }.recTone)
        // a muxer open over a dead writer is not recording either
        assertEquals(Tone.FAULT, model { mode = "CONTINUOUS"; isRecording = true; wedged = true }.recTone)
    }

    @Test
    fun proximityArmedIsAmberAndRecordingIsGreen() {
        val armed = model { mode = "PROXIMITY_GUARD" }
        assertEquals(RecLabel.PROX, armed.recLabel)
        assertEquals(Tone.ARMED, armed.recTone)
        val live = model { mode = "PROXIMITY_GUARD"; isRecording = true }
        assertEquals(RecLabel.PROX, live.recLabel)
        assertEquals(Tone.LIVE, live.recTone)
        // the deferred window is not proximity's: armed stays amber
        assertEquals(Tone.ARMED, model { mode = "PROXIMITY_GUARD"; modeActive = true; pipelineRunning = true }.recTone)
    }

    @Test
    fun driveModeParkedOrReversingIsStandby() {
        assertEquals(Tone.OFF, model { mode = "DRIVE_MODE"; gear = "P" }.recTone)
        assertEquals(Tone.OFF, model { mode = "DRIVE_MODE"; gear = "R" }.recTone)
        assertEquals(Tone.FAULT, model { mode = "DRIVE_MODE"; gear = "D" }.recTone)
        assertEquals(RecLabel.REC, model { mode = "DRIVE_MODE"; gear = "P" }.recLabel)
    }

    @Test
    fun theRecordingRuleFollowsTheGear() {
        assertFalse(StatusPillModel.shouldRecord(false, "CONTINUOUS", "D"))
        assertTrue(StatusPillModel.shouldRecord(true, "CONTINUOUS", "P"))
        assertTrue(StatusPillModel.shouldRecord(true, "DRIVE_MODE", "N"))
        assertFalse(StatusPillModel.shouldRecord(true, "DRIVE_MODE", "R"))
        assertFalse(StatusPillModel.shouldRecord(true, "PROXIMITY_GUARD", "P"))
        assertTrue(StatusPillModel.shouldRecord(true, "PROXIMITY_GUARD", "R"))
        assertFalse(StatusPillModel.shouldRecord(true, "NONE", "D"))
    }

    @Test
    fun theMicrophoneIsGreenOnlyWhileItsAudioIsSaved() {
        val saved = model { mode = "CONTINUOUS"; audioEnabled = true; capturing = true; isRecording = true }
        assertTrue(saved.micShown)
        assertEquals(Tone.LIVE, saved.micTone)
        assertTrue(saved.micIconActive)
        // listening but no clip being written: amber, never a reassuring green
        assertEquals(Tone.ARMED, model { mode = "CONTINUOUS"; audioEnabled = true; capturing = true }.micTone)
        assertEquals(Tone.ARMED, model { mode = "CONTINUOUS"; audioEnabled = true; capturing = true; isRecording = true; wedged = true }.micTone)
        assertEquals(Tone.FAULT, model { mode = "CONTINUOUS"; audioEnabled = true; audioFailedRecently = true }.micTone)
        assertFalse(model { mode = "CONTINUOUS"; audioEnabled = false }.micShown)
    }

    @Test
    fun theCameraSwitchHidesRecordingMicrophoneAndClip() {
        val m = model {
            mode = "CONTINUOUS"; isRecording = true; audioEnabled = true; replayConfigured = true
            tripEnabled = true; tripActive = true; cameraVisible = false
        }
        assertFalse(m.recShown)
        assertFalse(m.micShown)
        assertFalse(m.clipShown)
        assertTrue(m.tripShown)
        // an open action bar keeps the anchor only while the camera segment is on
        assertFalse(model { cameraVisible = false; actionBarOpen = true }.recShown)
    }

    @Test
    fun theClipShowsItsState() {
        assertFalse(model { replayConfigured = false; replay = "saved" }.clipShown)
        assertFalse(model { replayConfigured = true; replayVisible = false }.clipShown)
        val saved = model { replayConfigured = true; replay = "saved" }
        assertTrue(saved.clipShown)
        assertEquals(Tone.SAVED, saved.clipTone)
        assertEquals(ClipIcon.SAVED, saved.clipIcon)
        assertEquals(Tone.LIVE, model { replayConfigured = true; replay = "recording" }.clipTone)
        assertEquals(Tone.FAULT, model { replayConfigured = true; replay = "failed" }.clipTone)
        assertEquals(Tone.OFF, model { replayConfigured = true; replay = "idle" }.clipTone)
    }

    @Test
    fun theTripIsGreenWhileATripRuns() {
        assertEquals(Tone.LIVE, model { tripEnabled = true; tripActive = true }.tripTone)
        assertEquals(Tone.FAULT, model { tripEnabled = true; tripActive = false }.tripTone)
        assertFalse(model { tripEnabled = true; tripVisible = false }.tripShown)
        assertFalse(model { tripEnabled = false }.tripShown)
    }

    @Test
    fun theHomesChipsAreTheShownSegmentsInThePillsOrder() {
        val m = model {
            mode = "PROXIMITY_GUARD"; isRecording = true; audioEnabled = true; capturing = true
            replayConfigured = true; replay = "saved"; tripEnabled = true; tripActive = false
        }
        val chips = m.homeStatus(labels)
        assertEquals(4, chips.size())
        assertEquals(HomeStatus.KIND_REC, chips.kind(0))
        assertEquals("PROX", chips.label(0))
        assertEquals(HomeStatus.TONE_LIVE, chips.tone(0))
        assertEquals(HomeStatus.KIND_MIC, chips.kind(1))
        assertEquals(HomeStatus.TONE_LIVE, chips.tone(1))
        assertEquals(HomeStatus.KIND_CLIP, chips.kind(2))
        assertEquals(HomeStatus.TONE_SAVED, chips.tone(2))
        assertEquals(HomeStatus.KIND_TRIP, chips.kind(3))
        assertEquals(HomeStatus.TONE_FAULT, chips.tone(3))
        assertEquals("TRIP", chips.label(3))
    }

    @Test
    fun theHomeGetsTheOffAnchorAndNothingElseWhenOnlyItShows() {
        val chips = model { mode = "NONE" }.homeStatus(labels)
        assertEquals(1, chips.size())
        assertEquals("OFF", chips.label(0))
        assertEquals(HomeStatus.TONE_OFF, chips.tone(0))
        val none = model { cameraVisible = false }.homeStatus(labels)
        assertTrue(none.isEmpty)
        assertFalse(model { cameraVisible = false }.anyShown())
    }

    @Test
    fun theHomeKeepsItsRecordingChipsWithTheFloatingCameraSwitchOff() {
        // the camera switch is the floating pill's, over other apps: the home's REC chip (its recording panel's way in)
        // stays, and the microphone and clip with it by their own rules
        val off = input {
            mode = "CONTINUOUS"; isRecording = true; audioEnabled = true; capturing = true
            replayConfigured = true; replay = "recording"; tripEnabled = true; tripActive = true; cameraVisible = false
        }
        assertFalse(StatusPillModel.of(off).recShown)
        val home = StatusPillModel.home(off)
        assertTrue(home.recShown)
        assertTrue(home.micShown)
        assertTrue(home.clipShown)
        val chips = home.homeStatus(labels)
        assertEquals(4, chips.size())
        assertEquals(HomeStatus.KIND_REC, chips.kind(0))
        assertEquals(HomeStatus.TONE_LIVE, chips.tone(0))
        // the floating pill's input is left as it was
        assertFalse(off.cameraVisible)
        // with nothing set the home still has the OFF anchor
        assertEquals("OFF", StatusPillModel.home(input { mode = "NONE"; cameraVisible = false }).homeStatus(labels).label(0))
    }

    @Test
    fun theHomeStillFollowsTheClipAndTripSwitches() {
        val home = StatusPillModel.home(input {
            mode = "CONTINUOUS"; isRecording = true; replayConfigured = true; tripEnabled = true; tripActive = true
            cameraVisible = false; replayVisible = false; tripVisible = false
        })
        assertTrue(home.recShown)
        assertFalse(home.clipShown)
        assertFalse(home.tripShown)
        assertEquals(1, home.homeStatus(labels).size())
    }

    @Test
    fun aCopyHasEveryField() {
        val a = input {
            cameraVisible = false; tripVisible = false; replayVisible = false; actionBarOpen = true; mode = "DRIVE_MODE"
            isRecording = true; modeActive = true; pipelineRunning = true; wedged = true; gear = "R"
            audioEnabled = true; capturing = true; audioFailedRecently = true; replayConfigured = true; replay = "saved"
            tripEnabled = true; tripActive = true
        }
        val b = a.copy()
        for (f in StatusPillModel.Input::class.java.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            assertEquals(f.name, f.get(a), f.get(b))
        }
    }
}
