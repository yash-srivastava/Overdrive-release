package com.overdrive.app.ui.daemon

import com.overdrive.app.launcher.AdbDaemonLauncher
import com.overdrive.app.ui.model.DaemonStatus

/**
 * Callback interface for daemon operations.
 */
interface DaemonCallback {
    /**
     * Called when daemon status changes.
     */
    fun onStatusChanged(status: DaemonStatus, message: String)
    
    /**
     * Called when an error occurs.
     */
    fun onError(error: String)
}

/** Adapt the common ADB launch lifecycle to the UI callback. */
internal fun DaemonCallback.startCallback(
    message: () -> String,
    reportProgress: Boolean = true,
): AdbDaemonLauncher.LaunchCallback = object : AdbDaemonLauncher.LaunchCallback {
    override fun onLog(message: String) {
        if (reportProgress) this@startCallback.onStatusChanged(DaemonStatus.STARTING, message)
    }

    override fun onLaunched() = this@startCallback.onStatusChanged(DaemonStatus.RUNNING, message())
    override fun onError(error: String) = this@startCallback.onError(error)
}

/** Some older stop paths report completion even when the shell returns an error. */
internal fun DaemonCallback.stopCallback(
    message: String,
    reportFailureAsStopped: Boolean,
): AdbDaemonLauncher.LaunchCallback = object : AdbDaemonLauncher.LaunchCallback {
    override fun onLog(message: String) {}
    override fun onLaunched() = this@stopCallback.onStatusChanged(DaemonStatus.STOPPED, message)
    override fun onError(error: String) {
        if (reportFailureAsStopped) onLaunched() else this@stopCallback.onError(error)
    }
}

/** A shell probe reports whether its output is non-empty. */
internal fun runningProbeCallback(callback: (Boolean) -> Unit): AdbDaemonLauncher.LaunchCallback =
    object : AdbDaemonLauncher.LaunchCallback {
        override fun onLog(message: String) = callback(message.trim().isNotEmpty())
        override fun onLaunched() {}
        override fun onError(error: String) = callback(false)
    }

/** Full cleanup has no UI callback and deliberately ignores launcher results. */
internal object CleanupLaunchCallback : AdbDaemonLauncher.LaunchCallback {
    override fun onLog(message: String) {}
    override fun onLaunched() {}
    override fun onError(error: String) {}
}
