package com.overdrive.app.navmap.cluster

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context

/**
 * Turns the cluster's notification listener on or off from core, for cars without the notification-access screen
 * (the app crashed when it tried to open it there). The daemon, as the shell, adds or removes the service from
 * enabled_notification_listeners.
 */
object MapNotificationAccess {
    const val COMPONENT = "com.overdrive.app/com.overdrive.app.navmap.cluster.ClusterNavigationNotificationService"
    const val SHORT_COMPONENT = "com.overdrive.app/.navmap.cluster.ClusterNavigationNotificationService"

    /** POST: the daemon lists or unlists the service. OverDrive's main app on this head unit only. */
    const val PATH = "/api/cluster/apps/notification-access"

    private const val LIST = "enabled_notification_listeners"

    private const val READ_BACK_TRIES = 10
    private const val READ_BACK_PAUSE_MS = 200L

    /** True when [enabled] holds the service, as a whole entry of the colon-separated list. */
    @JvmStatic
    fun isListed(enabled: String?): Boolean {
        if (enabled.isNullOrBlank() || enabled.trim() == "null") return false
        return enabled.split(':').any {
            val entry = it.trim()
            entry == COMPONENT || entry == SHORT_COMPONENT
        }
    }

    /**
     * Daemon: lists the service where it is missing, or removes it, and reads the result back. [shell] runs one
     * command and returns its output, or null when it failed. Android updates the setting a moment after the command
     * returns, so the read-back is retried for a while. True when the setting ends in [allowed]. Blocking.
     */
    @JvmStatic
    @JvmOverloads
    fun set(allowed: Boolean, userId: Int, shell: (String) -> String?,
            pause: () -> Unit = { Thread.sleep(READ_BACK_PAUSE_MS) }): Boolean {
        val read = if (userId >= 0) {
            "settings get --user $userId secure $LIST"
        } else {
            "settings get secure $LIST"
        }
        val before = shell(read) ?: return false
        if (isListed(before) == allowed) return true
        val verb = if (allowed) "allow_listener" else "disallow_listener"
        val user = if (userId >= 0) " $userId" else ""
        shell("cmd notification $verb $COMPONENT$user") ?: return false
        repeat(READ_BACK_TRIES) {
            pause()
            val after = shell(read) ?: return false
            if (isListed(after) == allowed) return true
        }
        return false
    }

    /** App: whether Android currently grants the service notification access. */
    fun isAllowed(context: Context): Boolean = try {
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName.unflattenFromString(COMPONENT)!!) == true
    } catch (_: Exception) {
        false
    }
}
