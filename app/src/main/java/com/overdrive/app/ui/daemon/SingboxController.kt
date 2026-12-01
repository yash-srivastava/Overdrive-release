package com.overdrive.app.ui.daemon

import android.content.Context
import com.overdrive.app.R
import com.overdrive.app.launcher.AdbDaemonLauncher
import com.overdrive.app.ui.model.DaemonStatus
import com.overdrive.app.ui.model.DaemonType
import com.overdrive.app.util.AppLocaleContext

/**
 * Controller for the Sing-box Proxy.
 */
class SingboxController(
    private val context: Context,
    private val adbLauncher: AdbDaemonLauncher
) : DaemonController {
    
    override val type = DaemonType.SINGBOX_PROXY
    
    override fun start(callback: DaemonCallback) {
        // #1700: only the official build carries a VLESS server; never route traffic otherwise.
        if (!com.overdrive.app.daemon.proxy.ProxyConfiguration.isConfigured()) {
            callback.onError(AppLocaleContext.of(context).getString(R.string.singbox_not_configured))
            return
        }
        callback.onStatusChanged(DaemonStatus.STARTING, "Starting sing-box proxy...")
        
        adbLauncher.launchProxyDaemon(callback.startCallback(message = {
            AppLocaleContext.of(context).getString(R.string.singbox_status_running)
        }))
    }
    
    override fun stop(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STOPPING, "Stopping sing-box proxy...")

        // Kill BOTH sing-box AND its GlobalProxyDaemon parent (`sentry_proxy`).
        // start() invokes adbLauncher.launchProxyDaemon → spawns
        // GlobalProxyDaemon under --nice-name=sentry_proxy, which in turn
        // launches sing-box. The previous code only killed sing-box; the
        // sentry_proxy parent stayed alive holding a wakelock + writing
        // a log line every 60 s indefinitely. Use stopProxyDaemon which
        // already routes through executeScript (tmpfile, no self-match)
        // and clears the global http_proxy settings as part of its
        // body — so we don't also need restoreProxySettings here.
        adbLauncher.stopSentryProxy(
            callback.stopCallback("Sing-box proxy stopped", reportFailureAsStopped = true)
        )
    }
    
    override fun isRunning(callback: (Boolean) -> Unit) {
        adbLauncher.executeShellCommand(
            // pidof reports the process itself, never its `sh -c` probe wrapper.
            "pidof sing-box 2>/dev/null || true",
            runningProbeCallback(callback)
        )
    }
    
    override fun cleanup() {
        // Same pattern as stop() — kill both sing-box and its sentry_proxy
        // parent so we don't leak a zombie wrapper.
        adbLauncher.stopSentryProxy(CleanupLaunchCallback)
    }

}
