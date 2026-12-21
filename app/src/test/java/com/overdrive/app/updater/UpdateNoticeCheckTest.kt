package com.overdrive.app.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * updnotice: with automatic updates off, core checks the Braveheart release for the launcher's update notice only on a
 * core that may offer one and while a launcher sees the car on and parked; with them on, the automatic path checks as
 * it always did.
 */
class UpdateNoticeCheckTest {
    @Test
    fun theNoticeChecksOnlyForALauncherParkedWithAutoInstallOff() {
        assertNull(AutoUpdateScheduler.noticeRefusal(false, true, true))
        assertEquals("automatic updates on", AutoUpdateScheduler.noticeRefusal(true, true, true))
        assertEquals("automatic updates on", AutoUpdateScheduler.noticeRefusal(true, false, false))
        assertEquals("no update notice on this core", AutoUpdateScheduler.noticeRefusal(false, false, true))
        assertEquals("no launcher sees the car on and parked", AutoUpdateScheduler.noticeRefusal(false, true, false))
    }
}
