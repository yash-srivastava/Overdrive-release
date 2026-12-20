package com.overdrive.app.launcher.adb

import com.overdrive.app.camera.DiLink100Platform
import com.overdrive.app.launcher.dilink5.enable.BydManualAdbModeAuthority

/**
 * The scope that admits ADB recovery. BYD's manual-mode authority is used wherever it exists.
 * A BYD100F without one (#2309: SurfaceTexture mode, or unreadable mode markers) gets
 * [BYD100F_LOCAL], which admits only the local adb_enabled restore: never wireless or TLS
 * recovery, the dialog auto-confirm, the classic-mode restart or BYD-tools enablement.
 */
internal object AdbRecoveryAuthority {
    /** Lacks BydManualAdbModeAuthority's prefix, so BYD-tools enablement never admits it. */
    const val BYD100F_LOCAL = "local:byd100f:v1"

    fun resolve(manualAuthority: String?, byd100f: Boolean): String? =
        manualAuthority ?: BYD100F_LOCAL.takeIf { byd100f }

    fun isLocalOnly(authority: String?): Boolean = authority == BYD100F_LOCAL

    /** Worker threads only: the manual scope waits for the config lock. */
    fun current(): String? = resolve(
        BydManualAdbModeAuthority.currentScope()?.authority(),
        DiLink100Platform.isByd100f(),
    )

    fun isCurrent(authority: String?): Boolean = authority != null && current() == authority
}
