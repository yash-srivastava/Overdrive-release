package com.overdrive.app.rails.widgets

import com.overdrive.app.updater.UpdateNotice
import com.overdrive.rails.CommandResult
import com.overdrive.rails.widgets.WidgetsContract
import com.overdrive.rails.widgets.WidgetsState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * updnotice: the widgets extension's update section and its install. The section carries core's offer and, with it,
 * the install's progress; the install is the main app's Update button's, only for the version offered and only while
 * parked, confirmed once under way and saying why when it can't start.
 */
class UpdateControlsTest {
    /** A daemon: its offer, its install's progress, where the car is, and what its INSTALL_UPDATE replies. */
    private class FakeCore : UpdateControls.Core {
        var offerNow: UpdateNotice.Offer? = null
        var progressNow: UpdateNotice.Progress? = null
        var parkedNow = true
        var reply: JSONObject = JSONObject().put("success", true).put("status", "scheduled")
        var throwOnInstall: Exception? = null
        var installs = 0
        val failures = ArrayList<String>()
        /** What core was asked, in order: "queued", "install". */
        val calls = ArrayList<String>()

        override fun offer() = offerNow
        override fun progress() = progressNow
        override fun parked() = parkedNow
        override fun install(): JSONObject {
            installs++
            calls += "install"
            throwOnInstall?.let { throw it }
            return reply
        }
        override fun failed(reason: String) {
            failures += reason
        }
        override fun queued() {
            calls += "queued"
        }
    }

    private fun offered(v: String = "73.1") = UpdateNotice.Offer(v, arrayOf("Talk to OverDrive", "Faster cameras"))

    private fun filled(core: FakeCore) = WidgetsState().also { UpdateControls.fill(core, it) }

    @Test
    fun noOfferSendsAnEmptySection() {
        val s = filled(FakeCore())
        assertNull(s.updateVersion)
        assertEquals(0, s.updateLineCount)
        assertEquals(WidgetsState.UPDATE_IDLE, s.updatePhase)
        // what the section held before (the offer went: the update landed) goes with it
        val stale = WidgetsState().apply { updateVersion = "73.1"; updatePhase = WidgetsState.UPDATE_DOWNLOADING }
        UpdateControls.fill(FakeCore(), stale)
        assertNull(stale.updateVersion)
        assertEquals(WidgetsState.UPDATE_IDLE, stale.updatePhase)
    }

    @Test
    fun anOfferAndItsProgressFillTheSection() {
        val core = FakeCore().apply {
            offerNow = offered()
            progressNow = UpdateNotice.Progress(WidgetsState.UPDATE_DOWNLOADING, 42, "Downloading update… 42%", 0L)
        }
        val s = filled(core)
        assertEquals("73.1", s.updateVersion)
        assertEquals(core.offerNow!!.notesHash, s.updateNotes)
        assertEquals(2, s.updateLineCount)
        assertEquals("Talk to OverDrive", s.updateLines[0])
        assertEquals("Faster cameras", s.updateLines[1])
        assertEquals(WidgetsState.UPDATE_DOWNLOADING, s.updatePhase)
        assertEquals(42, s.updatePercent)
        assertEquals("Downloading update… 42%", s.updateMessage)
    }

    @Test
    fun aPercentOnlyCountsWhileDownloading() {
        val core = FakeCore().apply {
            offerNow = offered()
            progressNow = UpdateNotice.Progress(WidgetsState.UPDATE_VERIFYING, 100, "Verifying…", 0L)
        }
        val s = filled(core)
        assertEquals(WidgetsState.UPDATE_VERIFYING, s.updatePhase)
        assertEquals(WidgetsState.UNKNOWN, s.updatePercent)
    }

    @Test
    fun progressWithoutAnOfferIsNotSent() {
        val core = FakeCore().apply {
            progressNow = UpdateNotice.Progress(WidgetsState.UPDATE_DOWNLOADING, 42, "Downloading update… 42%", 0L)
        }
        val s = filled(core)
        assertNull(s.updateVersion)
        assertEquals(WidgetsState.UPDATE_IDLE, s.updatePhase)
        assertNull(s.updateMessage)
    }

    @Test
    fun onlyTheOfferedVersionInstalls() {
        val core = FakeCore().apply { offerNow = offered() }
        val o = UpdateControls.run(core, "73.2")
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_INVALID, o.reason)
        assertEquals(0, core.installs)
        val none = FakeCore()
        assertEquals(CommandResult.REASON_INVALID, UpdateControls.run(none, "73.1").reason)
        assertEquals(0, none.installs)
    }

    @Test
    fun noInstallUnlessParked() {
        val core = FakeCore().apply { offerNow = offered(); parkedNow = false }
        val o = UpdateControls.run(core, "73.1")
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_BLOCKED, o.reason)
        assertEquals(0, core.installs)
    }

    @Test
    fun aScheduledInstallConfirms() {
        val core = FakeCore().apply { offerNow = offered() }
        val o = UpdateControls.run(core, "73.1")
        assertEquals(CommandResult.PHASE_CONFIRMED, o.phase)
        assertEquals(CommandResult.REASON_OK, o.reason)
        assertEquals(1, core.installs)
        assertTrue(core.failures.isEmpty())
    }

    @Test
    fun aStartSaysQueuedAtOnceOverAnOldFailure() {
        // Try again after a failure: the sheet shows the new attempt, not the old words, while core checks again
        val core = FakeCore().apply {
            offerNow = offered()
            progressNow = UpdateNotice.Progress(WidgetsState.UPDATE_FAILED, -1, "No network", 0L)
        }
        UpdateControls.run(core, "73.1")
        assertEquals(listOf("queued", "install"), core.calls)
        val fresh = FakeCore().apply { offerNow = offered() }
        UpdateControls.run(fresh, "73.1")
        assertEquals(listOf("queued", "install"), fresh.calls)
    }

    @Test
    fun anInstallUnderWayKeepsItsProgress() {
        val core = FakeCore().apply {
            offerNow = offered()
            progressNow = UpdateNotice.Progress(WidgetsState.UPDATE_DOWNLOADING, 40, "Downloading update… 40%", 0L)
            reply = JSONObject().put("success", false).put("error", "An update is already in progress")
                .put("code", "update_in_progress")
        }
        UpdateControls.run(core, "73.1")
        assertEquals(listOf("install"), core.calls)
    }

    @Test
    fun anInstallAlreadyRunningIsJoined() {
        val core = FakeCore().apply {
            offerNow = offered()
            reply = JSONObject().put("success", false).put("error", "An update is already in progress")
                .put("code", "update_in_progress")
        }
        assertEquals(CommandResult.PHASE_CONFIRMED, UpdateControls.run(core, "73.1").phase)
        assertTrue(core.failures.isEmpty())
    }

    @Test
    fun aStartFailureSaysWhyInTheSection() {
        val core = FakeCore().apply {
            offerNow = offered()
            reply = JSONObject().put("success", false).put("error", "No update available")
        }
        val o = UpdateControls.run(core, "73.1")
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_FAILED, o.reason)
        assertEquals(listOf("No update available"), core.failures)
    }

    @Test
    fun anInstallThatThrowsFails() {
        val core = FakeCore().apply { offerNow = offered(); throwOnInstall = IllegalStateException("boom") }
        val o = UpdateControls.run(core, "73.1")
        assertEquals(CommandResult.PHASE_REVERTED, o.phase)
        assertEquals(CommandResult.REASON_FAILED, o.reason)
        assertEquals(listOf("boom"), core.failures)
    }

    @Test
    fun onlyAVersionIsAValidUpdateAction() {
        assertTrue(UpdateControls.handles(WidgetsContract.ACTION_UPDATE))
        assertFalse(UpdateControls.handles(WidgetsContract.ACTION_RECORDING_MODE))
        assertTrue(UpdateControls.valid(WidgetsContract.ACTION_UPDATE, 0, "73.1"))
        for (t in listOf(null, "", "x", "v73.1")) assertFalse("$t", UpdateControls.valid(WidgetsContract.ACTION_UPDATE, 0, t))
        assertFalse(UpdateControls.valid(WidgetsContract.ACTION_RECORDING_MODE, 0, "73.1"))
    }
}
