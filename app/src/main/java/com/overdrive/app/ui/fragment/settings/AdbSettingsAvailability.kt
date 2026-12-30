package com.overdrive.app.ui.fragment.settings

import com.overdrive.app.launcher.adb.AdbRecoveryAuthority

/**
 * What Settings → ADB offers. A BYD100F without BYD's manual-mode authority shows only the
 * Automatic recovery card, for the local restore (#2309); every other input shows what it did.
 */
internal data class AdbSettingsAvailability(
    /** BYD-tools enablement and its advanced buttons. */
    val manualAuthority: String?,
    /** The automatic restore switch and Recover ADB now. */
    val recoveryAuthority: String?,
    val tls: Boolean,
    val classic: Boolean,
    val enablementVisible: Boolean,
    val recoveryVisible: Boolean,
    val manualToolsVisible: Boolean,
) {
    /** Off needs only a readable preference; on also needs a recovery authority. */
    fun automaticSwitchEnabled(savedAutomaticRestore: Boolean?): Boolean =
        savedAutomaticRestore != null && (recoveryAuthority != null || savedAutomaticRestore)

    companion object {
        fun of(
            manualAuthority: String?,
            byd100f: Boolean,
            tls: Boolean,
            classic: Boolean,
            manualTools: Boolean,
            recoveryOwned: Boolean,
        ): AdbSettingsAvailability {
            val recovery = AdbRecoveryAuthority.resolve(manualAuthority, byd100f)
            // The local-only authority admits no wireless, dialog or classic-mode work.
            val localOnly = AdbRecoveryAuthority.isLocalOnly(recovery)
            val wireless = tls && !localOnly
            return AdbSettingsAvailability(
                manualAuthority = manualAuthority,
                recoveryAuthority = recovery,
                tls = wireless,
                classic = classic && !localOnly,
                enablementVisible = recovery != null || wireless || recoveryOwned,
                recoveryVisible = recovery != null || recoveryOwned,
                manualToolsVisible = manualAuthority != null && manualTools,
            )
        }
    }
}
