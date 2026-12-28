package com.overdrive.app.ui.fragment.settings

import com.overdrive.app.launcher.adb.AdbRecoveryAuthority
import com.overdrive.app.launcher.dilink5.enable.BydManualAdbModeAuthority
import com.overdrive.app.setup.VehicleSetupDetector.Evidence
import com.overdrive.app.setup.VehicleSetupDetector.isByd100f
import org.junit.Assert.*
import org.junit.Test

class AdbSettingsAvailabilityTest {
    private val manual = BydManualAdbModeAuthority.Scope("default").authority()!!
    private val bools = listOf(false, true)

    @Test fun byd100fWithoutBydsManualScopeShowsTheAutomaticRecoveryCard() {
        val evidence = Evidence("DiLink100_5.0UI", "BYD100F", "BYD100F", "BYD100F", true)
        val card = AdbSettingsAvailability.of(
            manualAuthority = null, byd100f = isByd100f(evidence), tls = false, classic = false,
            manualTools = true, recoveryOwned = false,
        )
        assertTrue(card.enablementVisible)
        assertTrue(card.recoveryVisible)
        assertEquals(AdbRecoveryAuthority.BYD100F_LOCAL, card.recoveryAuthority)
        assertNull(card.manualAuthority)
        assertFalse(card.manualToolsVisible)
        assertTrue(card.automaticSwitchEnabled(false))
        assertTrue(card.automaticSwitchEnabled(true))
        // An unreadable preference still keeps the switch greyed out.
        assertFalse(card.automaticSwitchEnabled(null))
    }

    @Test fun theLocalOnlyCardNeverOffersWirelessDialogClassicRestartOrBydTools() {
        val card = AdbSettingsAvailability.of(
            manualAuthority = null, byd100f = true, tls = true, classic = true,
            manualTools = true, recoveryOwned = true,
        )
        assertFalse(card.tls)
        assertFalse(card.classic)
        assertFalse(card.manualToolsVisible)
        assertNull(card.manualAuthority)
    }

    @Test fun diLink5DiLink3AndUnknownUnitsKeepTheControlsTheyHad() {
        val platforms = mapOf(
            "DiLink 5" to Evidence("Di5.0_5.0UI", "DiLink5.0 For BYD AUTO", "DiLink5.0", "DiLink5.0", true),
            "DiLink 3" to Evidence("DiLink50_5.0UI", "BYD AUTO", "DiLink3.0", "", false),
            "unknown" to Evidence(null, "", "", "", false),
        ).mapValues { isByd100f(it.value) }
        platforms.forEach { (name, byd100f) -> assertFalse(name, byd100f) }
        // A BYD100F whose mode gives BYD's manual scope is unchanged too.
        val cases: List<Triple<String, String?, Boolean>> = platforms.flatMap { (name, byd100f) ->
            listOf(Triple(name, null, byd100f), Triple(name, manual, byd100f))
        } + Triple("BYD100F with a manual scope", manual, true)
        for ((platform, manualAuthority, byd100f) in cases) {
            for (tls in bools) for (classic in bools) for (tools in bools) for (owned in bools) {
                val card = AdbSettingsAvailability.of(manualAuthority, byd100f, tls, classic, tools, owned)
                val mode = manualAuthority != null
                val case = "$platform manual=$mode tls=$tls classic=$classic tools=$tools owned=$owned"
                // The rules SettingsAdbFragment applied before #2309.
                assertEquals(case, mode || tls || owned, card.enablementVisible)
                assertEquals(case, mode || owned, card.recoveryVisible)
                assertEquals(case, tls, card.tls)
                assertEquals(case, classic, card.classic)
                assertEquals(case, mode && tools, card.manualToolsVisible)
                assertEquals(case, manualAuthority, card.manualAuthority)
                assertEquals(case, manualAuthority, card.recoveryAuthority)
                for (saved in listOf(null, false, true)) {
                    assertEquals(case, saved != null && (mode || saved), card.automaticSwitchEnabled(saved))
                }
            }
        }
    }
}
