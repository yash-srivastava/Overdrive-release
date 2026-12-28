package com.overdrive.app.launcher.adb

import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.remoteaccess.KeyFobD50fExperiment

/**
 * Where ADB is restored over Android's wireless debugging: DiLink 5 mode, and the D50F head unit (2026 Seal) in every
 * mode. That car runs in the default mode, since DiLink 5 mode breaks its cameras, and its firmware can close port 5555
 * for good (#2715). Only the wireless restore asks here; all else of DiLink 5 stays behind its own mode check.
 */
internal object WirelessAdbHeadUnit {
    /** For the mode this process runs in; cheap enough for every connection attempt. */
    @JvmStatic
    fun isCurrent(): Boolean = appliesIn(DiLink5Platform.currentActiveMode())

    fun appliesIn(mode: String?): Boolean = appliesIn(mode, KeyFobD50fExperiment.isD50f())

    /** The committed vehicle mode a restore is bound to, or null when none may run: a new mode ends it. */
    fun generation(): String? =
        DiLink5Platform.currentActiveModeSnapshot()?.takeIf { appliesIn(it.mode) }?.generation

    fun recoveryAvailable(): Boolean = generation() != null

    internal fun appliesIn(mode: String?, d50f: Boolean): Boolean = d50f || DiLink5Platform.isSelected(mode, null)
}
