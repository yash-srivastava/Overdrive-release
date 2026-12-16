package com.overdrive.app.ui.daemon

/**
 * Cadence of the tunnel status poll: one tick every [intervalMs] for the view model's whole life.
 *
 * Gated, a tick refreshes the cards only while a screen shows them ([Tick.SHOWN]) and otherwise does the
 * non-display upkeep, turning a dead tunnel's card STOPPED ([Tick.HIDDEN]). A screen that starts on cards older
 * than one interval is refreshed at once, so cards are never staler than before. Not gated, every tick is the old
 * refresh ([Tick.ALWAYS_ON]).
 *
 * [setShown] and ticks run on the poll's own thread, [start] before its first tick; [stop] from any thread.
 */
class DaemonsPoll(
    private val gated: Boolean,
    private val post: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val now: () -> Long,
    private val onTick: (Tick) -> Unit,
    private val intervalMs: Long = INTERVAL_MS
) {
    enum class Tick { ALWAYS_ON, SHOWN, HIDDEN }

    @Volatile private var stopped = false
    private var shown = false
    private var lastShownAt = 0L

    private val tick = Runnable { if (!stopped) fire() }

    /** The view model's own first refresh counts as shown, so a screen opening now does not repeat it. */
    fun start() {
        lastShownAt = now()
        post(tick, intervalMs)
    }

    fun setShown(value: Boolean) {
        if (stopped || !gated || shown == value) return
        shown = value
        if (value && now() - lastShownAt >= intervalMs) {
            cancel(tick)
            fire()
        }
    }

    fun stop() {
        stopped = true
        cancel(tick)
    }

    private fun fire() {
        val kind = when {
            !gated -> Tick.ALWAYS_ON
            shown -> Tick.SHOWN
            else -> Tick.HIDDEN
        }
        if (kind != Tick.HIDDEN) lastShownAt = now()
        onTick(kind)
        if (!stopped) post(tick, intervalMs)
    }

    companion object {
        const val INTERVAL_MS = 30_000L
    }
}
