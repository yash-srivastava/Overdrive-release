package com.overdrive.app.ui.daemon

import com.overdrive.app.launcher.ProcessSnapshot
import com.overdrive.app.ui.model.DaemonState
import com.overdrive.app.ui.model.DaemonStatus
import com.overdrive.app.ui.model.DaemonType

/**
 * What the always-on tunnel poll did besides drawing cards, kept on its cadence while no screen shows them:
 * a URL in cloudflared's live log ends its auto-start backoff (CloudflaredController.refreshTunnelUrl), a
 * restarted zrok share's new URL replaces the cached one before log rotation can hide it
 * (ZrokController.refreshTunnelUrl), and reading Tailscale's URL secures its tailnet dashboard and HTTPS
 * rules (TailscaleLauncher.getTunnelUrl). With a null snapshot each probe runs its own command, as before.
 * From the same snapshot, a RUNNING card whose process is gone turns STOPPED, so no screen opens on a dead
 * tunnel shown online.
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
        /** The polled tunnels' cards. */
        fun cards(): Collection<DaemonState>
        /** [type]'s process check read from [snapshot], or null when the snapshot can't tell. */
        fun runningIn(type: DaemonType, snapshot: ProcessSnapshot): Boolean?
        /** Shows [card]'s tunnel STOPPED, unless its card has changed since. */
        fun showStopped(card: DaemonState)
    }

    /** [askedAt] is when [snapshot] was asked for, on [DaemonState.lastUpdated]'s clock. */
    fun run(tunnels: Tunnels, snapshot: ProcessSnapshot?, askedAt: Long) {
        // A card set after the snapshot was asked for may be newer than it, so it is left for the next tick.
        if (snapshot != null) {
            for (card in tunnels.cards()) {
                if (card.status == DaemonStatus.RUNNING && card.lastUpdated < askedAt &&
                    tunnels.runningIn(card.type, snapshot) == false
                ) {
                    tunnels.showStopped(card)
                }
            }
        }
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
