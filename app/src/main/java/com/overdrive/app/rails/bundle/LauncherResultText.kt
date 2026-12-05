package com.overdrive.app.rails.bundle

import androidx.annotation.StringRes
import com.overdrive.app.R
import com.overdrive.rails.bundle.BundleContract

/**
 * The result line of a launcher request that didn't succeed, for Settings → Home launcher and the recovery screen: one
 * full sentence per result code and action. Core's detail and [BundleContract.resultName] are English diagnostics; they
 * stay in core's journal and the logs.
 */
internal object LauncherResultText {
    /** [recovery]: the recovery screen, where ACTION_MAKE_DEFAULT is its Restore OverDrive home button. */
    @StringRes
    fun failure(action: Int, code: Int, recovery: Boolean = false): Int = when (code) {
        BundleContract.RESULT_INVALID -> R.string.home_recovery_needs_core
        BundleContract.RESULT_NO_STOCK_HOME -> R.string.settings_launcher_no_stock
        BundleContract.RESULT_FOREIGN -> R.string.settings_launcher_foreign
        BundleContract.RESULT_NEWER_INSTALLED -> R.string.settings_launcher_newer
        BundleContract.RESULT_UNAVAILABLE -> R.string.settings_launcher_failed_core
        BundleContract.RESULT_NOT_INSTALLED, BundleContract.RESULT_NO_BUNDLE -> R.string.settings_launcher_failed_not_installed
        else -> when (action) {
            BundleContract.ACTION_ENABLE -> R.string.settings_launcher_failed_on
            BundleContract.ACTION_DISABLE -> R.string.settings_launcher_failed_off
            BundleContract.ACTION_MAKE_DEFAULT ->
                if (recovery) R.string.home_recovery_restore_failed else R.string.settings_launcher_failed_default
            BundleContract.ACTION_RESTORE_HOME -> R.string.settings_launcher_failed_restore
            BundleContract.ACTION_CHECK -> R.string.settings_launcher_failed_install
            BundleContract.ACTION_RESTART_LAUNCHER -> R.string.home_recovery_failed_restart
            BundleContract.ACTION_RESET_LAUNCHER -> R.string.home_recovery_failed_reset
            else -> R.string.settings_launcher_failed_generic
        }
    }
}
