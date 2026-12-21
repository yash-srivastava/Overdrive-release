package com.overdrive.app.server

import com.overdrive.app.updater.UpdateNotice
import com.overdrive.rails.widgets.WidgetsState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * updnotice: every install's progress reaches the launcher's update notice (the app's, Telegram's and the launcher's
 * own through the IPC handler; the web's through its own writer), and the launcher's install is the app button's
 * INSTALL_UPDATE itself.
 */
class UpdateNoticeWiringTest {
    @Before
    fun clock() = UpdateNotice.setClockForTest { 1_000L }

    @After
    fun systemClock() = UpdateNotice.setClockForTest(null)

    @Test
    fun theAppsInstallProgressReachesTheNotice() {
        SurveillanceIpcServer.writeInstallProgress("downloading", 42, "Downloading update… 42%", null)
        val p = UpdateNotice.lastProgress()!!
        assertEquals(WidgetsState.UPDATE_DOWNLOADING, p.phase)
        assertEquals(42, p.percent)
        assertEquals("Downloading update… 42%", p.message)
    }

    @Test
    fun theWebsInstallProgressReachesTheNotice() {
        UpdateApiHandler.writeProgress("error", -1, "Update failed", "Download failed: HTTP 404")
        val p = UpdateNotice.lastProgress()!!
        assertEquals(WidgetsState.UPDATE_FAILED, p.phase)
        assertEquals("Download failed: HTTP 404", p.message)
    }

    @Test
    fun theLauncherInstallIsTheAppButtonsInstall() {
        // no daemon context on the JVM: INSTALL_UPDATE refuses at its first check, and so does the launcher's install
        val reply = SurveillanceIpcServer.installUpdate()
        assertFalse(reply.optBoolean("success", true))
        assertTrue(reply.optString("error").isNotEmpty())
    }
}
