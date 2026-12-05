package com.overdrive.app.rails.bundle

import com.overdrive.app.R
import com.overdrive.rails.bundle.BundleContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The launcher's result line is a full catalog sentence: never core's English detail or a code name. */
class LauncherResultTextTest {
    private val actions = (BundleContract.ACTION_CHECK..BundleContract.ACTION_KEEP_CURRENT_HOME).toList()
    private val failures = (BundleContract.RESULT_REFUSED..BundleContract.RESULT_NEWER_INSTALLED).toList()

    @Test
    fun noFailureFallsBackToTheDetailTemplates() {
        for (recovery in listOf(false, true)) for (action in actions) for (code in failures) {
            val res = LauncherResultText.failure(action, code, recovery)
            assertFalse("$action/$code", res == R.string.settings_launcher_failed || res == R.string.settings_launcher_refused)
        }
    }

    @Test
    fun eachFailedActionSaysWhatDidNotHappen() {
        val failed = BundleContract.RESULT_FAILED
        assertEquals(R.string.settings_launcher_failed_on, LauncherResultText.failure(BundleContract.ACTION_ENABLE, failed))
        assertEquals(R.string.settings_launcher_failed_off, LauncherResultText.failure(BundleContract.ACTION_DISABLE, failed))
        assertEquals(R.string.settings_launcher_failed_default, LauncherResultText.failure(BundleContract.ACTION_MAKE_DEFAULT, failed))
        assertEquals(R.string.home_recovery_restore_failed,
            LauncherResultText.failure(BundleContract.ACTION_MAKE_DEFAULT, failed, recovery = true))
        assertEquals(R.string.settings_launcher_failed_restore, LauncherResultText.failure(BundleContract.ACTION_RESTORE_HOME, failed))
        assertEquals(R.string.settings_launcher_failed_install, LauncherResultText.failure(BundleContract.ACTION_CHECK, failed))
        assertEquals(R.string.home_recovery_failed_restart,
            LauncherResultText.failure(BundleContract.ACTION_RESTART_LAUNCHER, failed, recovery = true))
        assertEquals(R.string.home_recovery_failed_reset,
            LauncherResultText.failure(BundleContract.ACTION_RESET_LAUNCHER, failed, recovery = true))
        assertEquals(R.string.settings_launcher_failed_generic,
            LauncherResultText.failure(BundleContract.ACTION_KEEP_CURRENT_HOME, failed, recovery = true))
    }

    @Test
    fun bothScreensNameTheSameResults() {
        for (recovery in listOf(false, true)) {
            val restart = BundleContract.ACTION_RESTART_LAUNCHER
            assertEquals(R.string.settings_launcher_failed_not_installed,
                LauncherResultText.failure(restart, BundleContract.RESULT_NOT_INSTALLED, recovery))
            assertEquals(R.string.settings_launcher_newer,
                LauncherResultText.failure(BundleContract.ACTION_CHECK, BundleContract.RESULT_NEWER_INSTALLED, recovery))
            assertEquals(R.string.home_recovery_needs_core,
                LauncherResultText.failure(restart, BundleContract.RESULT_INVALID, recovery))
        }
    }
}
