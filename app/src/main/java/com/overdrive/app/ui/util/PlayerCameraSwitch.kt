package com.overdrive.app.ui.util

import kotlin.math.roundToInt

/** The player's 360° ⇄ dashcam front switch (#1656), mirroring the web player: same moment, signed offset. */
object PlayerCameraSwitch {
    /** [hintSec] > 0: the dashcam front video starts that many seconds from now, so it plays from 0:00 with a hint. */
    data class Target(val positionMs: Long, val hintSec: Int)

    /** front = 360° − offset, 360° = front + offset, clamped at 0; offset < 0 when the front clip starts first. */
    fun target(toFront: Boolean, positionMs: Long, offsetMs: Long): Target {
        if (!toFront) return Target((positionMs + offsetMs).coerceAtLeast(0L), 0)
        val hint = ((offsetMs - positionMs) / 1000.0).roundToInt()
        return Target((positionMs - offsetMs).coerceAtLeast(0L), if (hint >= 1) hint else 0)
    }
}
