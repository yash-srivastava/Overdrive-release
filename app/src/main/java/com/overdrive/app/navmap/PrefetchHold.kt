package com.overdrive.app.navmap

/**
 * What [MapTilePrefetcher] holds back while OverDrive steps back ([com.overdrive.app.priority.PriorityClient.held]:
 * BYD's camera view, the ACC-on start-up): only the latest request, which runs once the hold ends. Pure.
 */
internal class PrefetchHold<T : Any> {
    var held = false
        private set
    private var waiting: T? = null

    /** A request now: true to run it at once; false while held (it waits, in place of any older one). */
    fun request(r: T): Boolean {
        if (!held) return true
        waiting = r
        return false
    }

    /** The hold now; the request to run at once when it just ended (once), else null. */
    fun set(on: Boolean): T? {
        held = on
        if (on) return null
        val w = waiting
        waiting = null
        return w
    }
}
