package com.overdrive.app.ui.daemon

import com.overdrive.app.launcher.AdbDaemonLauncher
import com.overdrive.app.ui.model.DaemonStatus
import com.overdrive.app.ui.model.DaemonType

/**
 * Controller for AccSentryDaemon - handles ACC monitoring and screen control.
 * 
 * This daemon MUST run as UID 2000 (shell) for screen control to work.
 * It's separate from SentryDaemon (UID 1000) which handles system whitelisting.
 */
class AccSentryDaemonController(
    private val adbLauncher: AdbDaemonLauncher
) : DaemonController {
    
    override val type = DaemonType.ACC_SENTRY_DAEMON
    
    companion object {
        private const val PROCESS_NAME = "acc_sentry_daemon"
    }
    
    override fun start(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STARTING, "Launching AccSentryDaemon (UID 2000)...")
        
        adbLauncher.launchAccSentryDaemon(
            onSuccess = {
                callback.onStatusChanged(DaemonStatus.RUNNING, "Running as UID 2000")
            },
            onError = { error ->
                callback.onError(error)
            }
        )
    }
    
    override fun stop(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STOPPING, "Stopping...")

        adbLauncher.executeShellScript(
            buildStopScript(disableRestart = true),
            callback.stopCallback("Stopped", reportFailureAsStopped = true)
        )
    }

    // Stop disables the watchdog before killing; cleanup leaves restart policy alone.
    // Remove the lock only after the process has settled.
    private fun buildStopScript(disableRestart: Boolean): String =
        (if (disableRestart) {
            "echo \"disabled by ui at \$(date)\" > /data/local/tmp/acc_sentry_daemon.disabled\n" +
                "chmod 666 /data/local/tmp/acc_sentry_daemon.disabled 2>/dev/null\n"
        } else "") +
            "rm -f /data/local/tmp/start_acc_sentry.sh 2>/dev/null\n" +
            com.overdrive.app.launcher.DaemonLauncher.psAwkKillLine("acc_sentry") +
            "sleep 1\n" +
            "rm -f /data/local/tmp/acc_sentry_daemon.lock 2>/dev/null\n" +
            "rm -rf /data/local/tmp/acc_sentry_watchdog.lock 2>/dev/null\n" +
            "echo done\n"

    override fun isRunning(callback: (Boolean) -> Unit) {
        adbLauncher.executeShellCommand(
            "ps -A | grep $PROCESS_NAME | grep -v grep",
            runningProbeCallback(callback)
        )
    }
    
    override fun cleanup() {
        adbLauncher.executeShellScript(
            buildStopScript(disableRestart = false),
            CleanupLaunchCallback
        )
    }
}
