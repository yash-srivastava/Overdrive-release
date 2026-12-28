package com.overdrive.app.launcher.adb

import com.overdrive.app.launcher.dilink5.enable.BydManualAdbModeAuthority
import com.overdrive.app.setup.VehicleSetupDetector.Evidence
import com.overdrive.app.setup.VehicleSetupDetector.isByd100f
import org.junit.Assert.*
import org.junit.Test

class AdbRecoveryAuthorityTest {
    private val byd100f = Evidence("DiLink100_5.0UI", "BYD100F", "BYD100F", "BYD100F", true)
    private val others = mapOf(
        "DiLink 5" to Evidence("Di5.0_5.0UI", "DiLink5.0 For BYD AUTO", "DiLink5.0", "DiLink5.0", true),
        "DiLink 3" to Evidence("DiLink50_5.0UI", "BYD AUTO", "DiLink3.0", "", false),
        "other DiLink 100" to Evidence("DiLink100_5.0UI", "BYD200X", "BYD200X", "BYD200X", true),
        "unknown" to Evidence(null, "", "", "", false),
    )
    private val manual = BydManualAdbModeAuthority.Scope("default").authority()!!

    @Test fun byd100fWithoutBydsManualScopeGetsTheLocalOnlyAuthority() {
        val authority = AdbRecoveryAuthority.resolve(null, isByd100f(byd100f))
        assertEquals(AdbRecoveryAuthority.BYD100F_LOCAL, authority)
        assertTrue(AdbRecoveryAuthority.isLocalOnly(authority))
    }

    @Test fun otherPlatformsKeepTheirManualScopeOrHaveNone() {
        others.forEach { (platform, evidence) ->
            assertFalse(platform, isByd100f(evidence))
            assertNull(platform, AdbRecoveryAuthority.resolve(null, isByd100f(evidence)))
            assertEquals(platform, manual, AdbRecoveryAuthority.resolve(manual, isByd100f(evidence)))
        }
        // A BYD100F whose mode does give BYD's manual scope keeps using it.
        assertEquals(manual, AdbRecoveryAuthority.resolve(manual, isByd100f(byd100f)))
        assertFalse(AdbRecoveryAuthority.isLocalOnly(manual))
        assertFalse(AdbRecoveryAuthority.isLocalOnly(null))
    }

    @Test fun theLocalOnlyAuthorityIsNeverABydManualAuthority() {
        assertFalse(BydManualAdbModeAuthority.isManualAuthority(AdbRecoveryAuthority.BYD100F_LOCAL))
        listOf("default", "dilink4", "dilink5", "camera2").forEach { mode ->
            val committed = BydManualAdbModeAuthority { BydManualAdbModeAuthority.Scope(mode, mode, "active") }
            assertFalse(mode, committed.isCurrent(AdbRecoveryAuthority.BYD100F_LOCAL))
        }
    }
}
