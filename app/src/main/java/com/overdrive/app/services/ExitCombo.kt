package com.overdrive.app.services

import org.json.JSONObject

/**
 * The on-car exit combo of a hidden Service Mode visit ("Hide OverDrive"): [feed] is true once the combo's presses
 * arrive in order within [windowMs]. Pure: the caller hands in every hardware key event and its own monotonic clock,
 * from one thread.
 *
 * A press is a key's DOWN. Releases and auto-repeats (repeatCount > 0) are no presses, and neither is the rest of a
 * press's firmware burst: a BYD wheel key can send several DOWNs for one press, back to back before its UP, or as
 * pairs within [BURST_MS] of the first (the burst KeyMapDispatcher coalesces too). Only the last presses count, so a
 * wrong key, or presses spread over more than the window, start the matching over; after a match the next one needs
 * presses of its own.
 */
class ExitCombo(keys: IntArray = DEFAULT_KEYS, private val windowMs: Long = WINDOW_MS) {

    private var keys: IntArray = checked(keys)
    // The last presses, oldest first, at most MAX_KEYS (the longest combo): their key codes and times.
    private val pressed = ArrayDeque<Int>()
    private val pressedAt = ArrayDeque<Long>()
    // Keys that are down (a DOWN and no UP yet), with the time they went down.
    private val held = HashMap<Int, Long>()
    // Each key's last press, for BURST_MS.
    private val lastPressAt = HashMap<Int, Long>()

    /** One key event; true when it completes the combo. */
    fun feed(keyCode: Int, isDown: Boolean, nowMs: Long, repeatCount: Int = 0): Boolean {
        if (!isDown) {
            held.remove(keyCode)
            return false
        }
        if (repeatCount > 0) return false
        // A DOWN before the UP of the key's last one is the same press. Past the window its UP was lost: a press.
        val heldSince = held[keyCode]
        if (heldSince != null && nowMs - heldSince in 0..windowMs) return false
        held[keyCode] = nowMs
        val last = lastPressAt[keyCode]
        if (last != null && nowMs - last in 0 until BURST_MS) return false
        lastPressAt[keyCode] = nowMs
        pressed.addLast(keyCode)
        pressedAt.addLast(nowMs)
        while (pressed.size > MAX_KEYS) {
            pressed.removeFirst()
            pressedAt.removeFirst()
        }
        if (!matches(nowMs)) return false
        pressed.clear()
        pressedAt.clear()
        return true
    }

    /** The combo to watch for from now on; the presses so far still count towards it. */
    fun setKeys(keys: IntArray) {
        if (!keys.contentEquals(this.keys)) this.keys = checked(keys)
    }

    /** Forgets every press and every key held. */
    fun reset() {
        pressed.clear()
        pressedAt.clear()
        held.clear()
        lastPressAt.clear()
    }

    private fun matches(nowMs: Long): Boolean {
        val first = pressed.size - keys.size
        if (first < 0) return false
        for (i in keys.indices) {
            if (pressed[first + i] != keys[i]) return false
        }
        return nowMs - pressedAt[first] <= windowMs
    }

    companion object {
        /** Next three times, then Previous three times. */
        val DEFAULT_KEYS: IntArray get() = intArrayOf(87, 87, 87, 88, 88, 88)
        /** From the combo's first press to its last. */
        const val WINDOW_MS = 8_000L
        /** A same-key DOWN this soon after a press is its firmware burst: the one key mapping coalesces. */
        const val BURST_MS = KeyMapDispatcher.BURST_COALESCE_MS
        // ServiceModeManager's rules for the preset's combo. The app process never loads the manager, so these and
        // DEFAULT_KEYS are a copy, which ServiceModeExitKeysTest checks.
        internal const val MIN_KEYS = 3
        internal const val MAX_KEYS = 16
        internal const val MAX_KEY_CODE = 1000

        /** The preset's exitKeys as Service Mode takes them (3 to 16 key codes, each 1 to 1000), else the default. */
        @JvmStatic
        fun keysFrom(preset: JSONObject?): IntArray {
            val given = preset?.optJSONArray("exitKeys") ?: return DEFAULT_KEYS
            if (given.length() !in MIN_KEYS..MAX_KEYS) return DEFAULT_KEYS
            val keys = IntArray(given.length())
            for (i in keys.indices) {
                val code = given.opt(i)
                if (code !is Int || code !in 1..MAX_KEY_CODE) return DEFAULT_KEYS
                keys[i] = code
            }
            return keys
        }

        private fun checked(keys: IntArray): IntArray {
            require(keys.size in 1..MAX_KEYS) { "an exit combo has 1 to $MAX_KEYS presses" }
            return keys.copyOf()
        }
    }
}
