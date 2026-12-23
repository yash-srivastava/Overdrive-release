package com.overdrive.app.byd

/**
 * The car's distance unit as last reported (true = miles), kept across restarts (#2598). The car reports it only
 * while it is on, so after a restart while parked nothing else would tell. Pure; the caller stores it, and
 * [read] and [write] run without a lock held.
 */
internal class CarUnitMemory(private val read: () -> Boolean?, private val write: (Boolean) -> Unit) {
    @Volatile private var loaded = false
    @Volatile private var saved: Boolean? = null

    /** [live] when the car names its unit (stored when it changed), else the stored one, else null. */
    fun remember(live: Boolean?): Boolean? {
        if (!loaded) {
            val stored = try { read() } catch (_: Throwable) { null }
            synchronized(this) {
                if (!loaded) {
                    saved = stored
                    loaded = true
                }
            }
        }
        if (live == null) return saved
        val changed = synchronized(this) { (live != saved).also { saved = live } }
        if (changed) try { write(live) } catch (_: Throwable) { /* in memory until the next change */ }
        return live
    }
}
