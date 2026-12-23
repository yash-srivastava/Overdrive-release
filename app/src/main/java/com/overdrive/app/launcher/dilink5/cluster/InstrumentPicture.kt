package com.overdrive.app.launcher.dilink5.cluster

/**
 * What the instrument says it shows, as BYD's cluster service passes it on. Its size at Full does not mean that the driver sees
 * our picture: the head unit's is let through only while a map is open in the instrument, and it closes that by itself or when
 * another map of the car's ends. Nothing reported is no evidence. The reports come on a binder thread, all else is the panel
 * watch's.
 */
internal class InstrumentPicture {
    @Volatile private var state: Int? = null
    @Volatile private var askedAt = -ANSWER_MS

    /** The instrument reports [state] ([NAMES]); the log line when that is news. */
    fun reported(state: Int): String? {
        val name = NAMES[state] ?: return null
        if (this.state == state) return null
        this.state = state
        return "The instrument shows: $name ($state)"
    }

    /** What it said is no longer known to be so: a new start, or a link that was cut meanwhile. */
    fun forget() {
        state = null
    }

    /** The instrument was told at [now] that our map is open. */
    fun asked(now: Long) {
        askedAt = now
    }

    /**
     * What the size [mode] means to a running projection: a Full with the instrument's own picture on it is [HIDDEN]. Null while
     * the instrument may still answer ([asked]): its last word is older than ours.
     */
    fun shown(mode: Int, now: Long): Int? = when {
        mode != FULL || state == null || state == LET_THROUGH -> mode
        now - askedAt < ANSWER_MS -> null
        else -> HIDDEN
    }

    companion object {
        /** Beside the car's own sizes (1 Off, 2 Simple, 3 Small, 4 Full), and nothing its setting could read. */
        const val HIDDEN = 40
        private const val FULL = 4
        private const val LET_THROUGH = 1
        /** It answers within a tenth of a second or two. */
        private const val ANSWER_MS = 700L
        /** The instrument's message 5. In the car's own words the head unit's picture "penetrates" a map mode, or not. */
        val NAMES = mapOf(1 to "picture let through", 2 to "picture not let through", 3 to "small map let through",
            4 to "small map not let through", 5 to "simple map let through", 6 to "simple map not let through", 7 to "map closed")
    }
}
