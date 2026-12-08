package com.overdrive.app.rails.widgets

import com.overdrive.rails.CommandResult
import com.overdrive.rails.widgets.WidgetsContract
import com.overdrive.rails.widgets.WidgetsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The widgets extension's dashcam recording: the state the OverDrive home's recording controls show (by the floating
 * pill's own rules, so the panel and the chip read the same) and the two actions, dispatched to the pill's own paths
 * and confirmed only by what core reads back.
 */
class RecordingControlsTest {
    /** A daemon: its recording manager, pipeline and Settings → Status overlay, and what was asked of it. */
    private class FakeCore : RecordingControls.Core {
        var available = true
        var current = "NONE"
        var recording = false
        var active = false
        var running = false
        var stuck = false
        var acc = true
        var gearNow = "D"
        val overlays = HashMap<String, Boolean>()
        var saves = true
        /** The mode core takes, when it doesn't take what it's asked (null: it takes it). */
        var takes: String? = null
        val modeCalls = ArrayList<String>()
        val overlayCalls = ArrayList<Pair<String, Boolean>>()

        override fun recordingAvailable() = available
        override fun mode() = current
        override fun isRecording() = recording
        override fun modeActive() = active
        override fun pipelineRunning() = running
        override fun wedged() = stuck
        override fun accOn() = acc
        override fun gear() = gearNow
        override fun setMode(mode: String) {
            modeCalls += mode
            current = takes ?: mode
        }
        override fun overlay(key: String) = overlays[key] ?: true
        override fun setOverlay(key: String, on: Boolean): Boolean {
            overlayCalls += key to on
            if (saves) overlays[key] = on
            return saves
        }
    }

    private fun status(mode: String, rec: Boolean = false, active: Boolean = false, running: Boolean = false,
                       wedged: Boolean = false, acc: Boolean = true, gear: String = "D") =
        RecordingControls.status(mode, rec, active, running, wedged, acc, gear)

    @Test
    fun theStatusFollowsThePillsRules() {
        assertEquals(WidgetsState.REC_OFF, status("NONE"))
        assertEquals(WidgetsState.REC_OFF, status("UNKNOWN"))
        assertEquals(WidgetsState.REC_RECORDING, status("CONTINUOUS", rec = true))
        // the deferred-record window is recording; a wedged encoder is not
        assertEquals(WidgetsState.REC_RECORDING, status("CONTINUOUS", active = true, running = true))
        assertEquals(WidgetsState.REC_FAULT, status("CONTINUOUS", active = true, running = true, wedged = true))
        assertEquals(WidgetsState.REC_FAULT, status("CONTINUOUS"))
        // Proximity Guard waits for the radar, and records when it fires
        assertEquals(WidgetsState.REC_ARMED, status("PROXIMITY_GUARD", gear = "P"))
        assertEquals(WidgetsState.REC_RECORDING, status("PROXIMITY_GUARD", rec = true))
        // Drive mode is standby in P and in R (#1802), and a fault in D when nothing is written
        assertEquals(WidgetsState.REC_STANDBY, status("DRIVE_MODE", gear = "P"))
        assertEquals(WidgetsState.REC_STANDBY, status("DRIVE_MODE", gear = "R"))
        assertEquals(WidgetsState.REC_FAULT, status("DRIVE_MODE", gear = "D"))
        assertEquals(WidgetsState.REC_RECORDING, status("DRIVE_MODE", rec = true, gear = "N"))
    }

    @Test
    fun withTheCarOffASetModeWaits() {
        // a Sentry recording while parked is not the dashcam mode's
        assertEquals(WidgetsState.REC_STANDBY, status("CONTINUOUS", rec = true, acc = false))
        assertEquals(WidgetsState.REC_STANDBY, status("PROXIMITY_GUARD", acc = false, gear = "P"))
        assertEquals(WidgetsState.REC_OFF, status("NONE", acc = false))
    }

    @Test
    fun theSectionIsWhatCoreReports() {
        val core = FakeCore().apply { current = "CONTINUOUS"; recording = true; overlays["cameraVisible"] = false }
        val s = WidgetsState()
        RecordingControls.fill(core, s)
        assertEquals("CONTINUOUS", s.recMode)
        assertEquals(WidgetsState.REC_RECORDING, s.recStatus)
        assertEquals(WidgetsState.NO, s.overlayCamera)
        // never set: the pill's default, shown
        assertEquals(WidgetsState.YES, s.overlayReplay)
        assertEquals(WidgetsState.YES, s.overlayTrip)
    }

    @Test
    fun withoutARecordingManagerTheModeIsUnknown() {
        val s = WidgetsState()
        RecordingControls.fill(FakeCore().apply { available = false; current = "CONTINUOUS" }, s)
        assertNull(s.recMode)
        assertEquals(WidgetsState.UNKNOWN, s.recStatus)
        assertEquals(WidgetsState.YES, s.overlayCamera)
    }

    @Test
    fun onlyCoresModesAndSwitchesAreTaken() {
        val mode = WidgetsContract.ACTION_RECORDING_MODE
        val overlay = WidgetsContract.ACTION_STATUS_OVERLAY
        assertTrue(RecordingControls.handles(mode))
        assertTrue(RecordingControls.handles(overlay))
        assertFalse(RecordingControls.handles(WidgetsContract.ACTION_SENTRY))
        assertTrue(RecordingControls.valid(mode, 0, "PROXIMITY_GUARD"))
        assertTrue(RecordingControls.valid(mode, 0, "NONE"))
        assertFalse(RecordingControls.valid(mode, 0, "SENTRY"))
        assertFalse(RecordingControls.valid(mode, 0, null))
        assertTrue(RecordingControls.valid(overlay, 0, "cameraVisible"))
        assertTrue(RecordingControls.valid(overlay, 1, "tripVisible"))
        assertFalse(RecordingControls.valid(overlay, 2, "cameraVisible"))
        assertFalse(RecordingControls.valid(overlay, 1, "iconOpacity"))
        assertFalse(RecordingControls.valid(WidgetsContract.ACTION_SENTRY, 1, null))
    }

    @Test
    fun aModeGoesThePillsWayAndIsConfirmedByCoresReadBack() {
        val core = FakeCore().apply { current = "NONE" }
        val o = RecordingControls.run(core, WidgetsContract.ACTION_RECORDING_MODE, 0, "DRIVE_MODE")
        assertEquals(listOf("DRIVE_MODE"), core.modeCalls)
        assertEquals(CommandResult.PHASE_CONFIRMED, o.phase)
        assertEquals(CommandResult.REASON_OK, o.reason)
        assertTrue(core.overlayCalls.isEmpty())
        // stopping is a mode too
        assertEquals(CommandResult.PHASE_CONFIRMED, RecordingControls.run(core, WidgetsContract.ACTION_RECORDING_MODE, 0, "NONE").phase)
        assertEquals("NONE", core.current)
    }

    @Test
    fun aModeCoreDidNotTakeIsReverted() {
        val core = FakeCore().apply { current = "CONTINUOUS"; takes = "CONTINUOUS" }
        val o = RecordingControls.run(core, WidgetsContract.ACTION_RECORDING_MODE, 0, "PROXIMITY_GUARD")
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_FAILED, o.reason)
        val none = FakeCore().apply { available = false }
        val u = RecordingControls.run(none, WidgetsContract.ACTION_RECORDING_MODE, 0, "CONTINUOUS")
        assertEquals(CommandResult.PHASE_REVERTED, u.phase)
        assertEquals(CommandResult.REASON_UNSUPPORTED, u.reason)
        assertTrue(none.modeCalls.isEmpty())
    }

    @Test
    fun anOverlaySwitchIsSavedAndReadBack() {
        val core = FakeCore()
        val off = RecordingControls.run(core, WidgetsContract.ACTION_STATUS_OVERLAY, 0, "cameraVisible")
        assertEquals(listOf("cameraVisible" to false), core.overlayCalls)
        assertEquals(CommandResult.PHASE_CONFIRMED, off.phase)
        assertFalse(core.overlay("cameraVisible"))
        assertTrue(core.modeCalls.isEmpty())
        val on = RecordingControls.run(core, WidgetsContract.ACTION_STATUS_OVERLAY, 1, "cameraVisible")
        assertEquals(CommandResult.PHASE_CONFIRMED, on.phase)
        assertTrue(core.overlay("cameraVisible"))
    }

    @Test
    fun anOverlaySwitchThatWasNotSavedIsReverted() {
        val core = FakeCore().apply { saves = false }
        val o = RecordingControls.run(core, WidgetsContract.ACTION_STATUS_OVERLAY, 0, "cameraVisible")
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_FAILED, o.reason)
        assertTrue(core.overlay("cameraVisible"))
    }
}
