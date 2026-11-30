package com.overdrive.app.ui.daemon

import com.overdrive.app.launcher.AdbDaemonLauncher
import com.overdrive.app.ui.model.DaemonStatus
import com.overdrive.app.ui.model.DaemonType

/**
 * Controller for TelegramBotDaemon - handles Telegram bot polling and notifications.
 */
class TelegramDaemonController(
    private val adbLauncher: AdbDaemonLauncher
) : DaemonController {
    
    override val type = DaemonType.TELEGRAM_DAEMON
    
    companion object {
        private const val PROCESS_NAME = "telegram_bot_daemon"
    }
    
    override fun start(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STARTING, "Launching TelegramBotDaemon...")
        
        adbLauncher.launchTelegramDaemon(callback.startCallback(message = { "Running" }, reportProgress = false))
    }
    
    override fun stop(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STOPPING, "Stopping...")
        
        adbLauncher.stopTelegramDaemon(callback.stopCallback("Stopped", reportFailureAsStopped = false))
    }
    
    override fun isRunning(callback: (Boolean) -> Unit) {
        adbLauncher.isDaemonRunning(PROCESS_NAME, callback)
    }
    
    override fun cleanup() {
        adbLauncher.stopTelegramDaemon(CleanupLaunchCallback)
    }
}
