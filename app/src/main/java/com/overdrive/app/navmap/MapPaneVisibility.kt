package com.overdrive.app.navmap

/**
 * Whether OverDrive Map's pane shows, as core's panes say it (daemon to app). Hidden (its pane out of view, the home
 * not in front, the park map closed), the map draws nothing: no follow camera, no puck or route redraws. Guidance, GPS
 * and the motion estimate go on, and the GL context, style and tiles stay, so the pane shows its last frame again at
 * once and the map catches up from there. Hidden costs only memory, so core parks the map's pane after the full
 * while even when recording ([com.overdrive.app.rails.panes.PaneMap.parkAfterMs]).
 *
 * The word is a broadcast only the shell daemon may send (DUMP), to the map's own receiver: [ACTION] with
 * [EXTRA_DISPLAY] (the pane's display) and [EXTRA_SHOWN].
 */
object MapPaneVisibility {
    const val ACTION = "com.overdrive.app.navmap.action.PANE_SHOWN"
    const val EXTRA_DISPLAY = "displayId"
    const val EXTRA_SHOWN = "shown"
    /** Held by the shell daemon (and the system), never by an ordinary app. */
    const val SENDER_PERMISSION = "android.permission.DUMP"

    /**
     * The map's own view of it. Hidden only on core's word for the display the map is on now; a start (the pane woke
     * or the map came back), another display, or a touch (the owner sees it) means shown, so a word that never came
     * can't leave a visible map standing still. Main thread; times are uptime ms.
     */
    class State {
        var hidden = false
            private set
        /** The display core hid the map on (-1: shown). */
        var hiddenDisplay = -1
            private set
        var hiddenAt = 0L
            private set

        /** Core said [shown] for [display] while the map is on [current]; true when hidden changed. */
        fun core(display: Int, shown: Boolean, current: Int, now: Long): Boolean {
            if (display <= 0 || display != current) return false
            return set(!shown, display, now)
        }

        /** The map started, moved to [current], or was touched: shown, unless still hidden on that same display by core. */
        fun shownBy(current: Int, now: Long, always: Boolean): Boolean {
            if (!hidden) return false
            if (!always && current == hiddenDisplay) return false
            return set(false, -1, now)
        }

        private fun set(h: Boolean, display: Int, now: Long): Boolean {
            if (h == hidden) return false
            hidden = h
            hiddenDisplay = if (h) display else -1
            if (h) hiddenAt = now
            return true
        }
    }

    /**
     * How long the main thread stood still over the map's first seconds, from a heartbeat every [periodMs]: in all,
     * and the longest stall. The cluster HUD's window shares that thread. Pure; the activity posts the beats.
     */
    class MainThreadStalls(private val periodMs: Long = 50L, private val slackMs: Long = 16L) {
        var stalledMs = 0L
            private set
        var longestMs = 0L
            private set
        private var dueAt = 0L

        /** Starts at [now]; returns when the first beat is due. */
        fun start(now: Long): Long {
            stalledMs = 0L
            longestMs = 0L
            dueAt = now + periodMs
            return dueAt
        }

        /** The beat ran at [now]; returns when the next one is due. A beat later than [slackMs] counts as a stall. */
        fun beat(now: Long): Long {
            val late = now - dueAt
            if (late > slackMs) {
                stalledMs += late
                if (late > longestMs) longestMs = late
            }
            dueAt = now + periodMs
            return dueAt
        }
    }
}
