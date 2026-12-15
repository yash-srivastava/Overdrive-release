package com.overdrive.app.ui.daemon

import com.overdrive.app.launcher.ProcessSnapshot

/**
 * What the always-on tunnel poll did besides drawing cards, kept on its cadence while no screen shows them:
 * a URL in cloudflared's live log ends its auto-start backoff (CloudflaredController.refreshTunnelUrl), a
 * restarted zrok share's new URL replaces the cached one before log rotation can hide it
 * (ZrokController.refreshTunnelUrl), and reading Tailscale's URL secures its tailnet dashboard and HTTPS
 * rules (TailscaleLauncher.getTunnelUrl). With a null snapshot each probe runs its own command, as before.
 */
internal object TunnelUpkeep {

    interface Tunnels {
        fun cloudflaredBackoffArmed(): Boolean
        fun cloudflaredConfigured(): Boolean
        fun cloudflaredRunning(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit)
        fun refreshCloudflaredUrl()
        fun zrokRunning(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit)
        fun refreshZrokUrl()
        fun tailscaleNeedsLogin(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit)
        fun tailscaleRunning(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit)
        fun refreshTailscaleUrl(snapshot: ProcessSnapshot?)
    }

    fun run(tunnels: Tunnels, snapshot: ProcessSnapshot?) {
        // The reset changes nothing until a launch has failed, so only then is cloudflared probed.
        if (tunnels.cloudflaredBackoffArmed() && tunnels.cloudflaredConfigured()) {
            tunnels.cloudflaredRunning(snapshot) { running -> if (running) tunnels.refreshCloudflaredUrl() }
        }
        tunnels.zrokRunning(snapshot) { running -> if (running) tunnels.refreshZrokUrl() }
        // Same gates as the card refresh: logged in, then running.
        tunnels.tailscaleNeedsLogin(snapshot) { needsLogin ->
            if (!needsLogin) {
                tunnels.tailscaleRunning(snapshot) { running -> if (running) tunnels.refreshTailscaleUrl(snapshot) }
            }
        }
    }
}
