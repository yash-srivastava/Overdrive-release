package com.overdrive.app.network

/**
 * Turning the hotspot off, and knowing that it went off (#2524): from Android 11 on a refused stop looks
 * like an accepted one, so only the access point's own state counts. Pure; HotspotManager supplies the rest.
 */
internal object HotspotStop {
    /** Off, or failed (Android has torn it down). Still disabling is not off yet. */
    fun isOff(apState: Int): Boolean = apState == HotspotManager.AP_DISABLED || apState == HotspotManager.AP_FAILED

    /** [stop], then [stopAsShell] only while the access point is still up. True when it is off in the end. */
    fun run(stop: () -> Unit, stopAsShell: () -> Unit, awaitOff: () -> Boolean): Boolean {
        stop()
        if (awaitOff()) return true
        stopAsShell()
        return awaitOff()
    }

    /** Reads [apState] until it is off, for up to [timeoutMs]. */
    fun awaitOff(apState: () -> Int, timeoutMs: Long, now: () -> Long, sleep: (Long) -> Unit): Boolean {
        val end = now() + timeoutMs
        while (true) {
            if (isOff(apState())) return true
            if (now() >= end) return false
            sleep(POLL_MS)
        }
    }

    const val POLL_MS = 250L
}
