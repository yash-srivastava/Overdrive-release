package com.overdrive.app.launcher

import com.overdrive.app.launcher.dilink5.cluster.D50fClusterDisplay
import com.overdrive.app.launcher.dilink5.cluster.DiLink5HostedProjectionBridge
import com.overdrive.app.launcher.dilink5.cluster.HostedProjectionBoundary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #2716: the opt-in switch that lets a D50F head unit cast on the one cluster display it has. */
class D50fClusterDisplayTest {
    private val background = "fission_bg_XDJAScreenProjection"
    private val onlyBackground = listOf("Built-in Screen", background)

    private fun topology(displays: List<String>, product: String = "trinket") =
        classifyDiLink5ProjectionTopology(product, product, "BYD-AUTO/$product", false, "0", displays)

    private fun target(displays: List<String>, allowed: Boolean, product: String = "trinket") = selectDiLink5ProjectionDisplayName(
        displays, preferFull = false, requireShared = requiresSharedDiLink5ProjectionDisplay(product, product, null),
        preferredName = diLink5OnlyDisplay(topology(displays, product), allowed))

    @Test
    fun isOffUntilTheOwnerTurnsItOn() {
        assertFalse(D50fClusterDisplay.isOn(null))
        assertFalse(D50fClusterDisplay.isOn(JSONObject()))
        assertFalse(D50fClusterDisplay.isOn(JSONObject().put(D50fClusterDisplay.CONFIG_KEY, "true")))
        assertTrue(D50fClusterDisplay.isOn(JSONObject().put(D50fClusterDisplay.CONFIG_KEY, true)))
    }

    @Test
    fun switchedOnTheBackgroundDisplayIsTheTarget() {
        assertNull("off, as before", target(onlyBackground, allowed = false))
        assertEquals(background, target(onlyBackground, allowed = true))
    }

    /** What the daemon needs there, measured on the Sealion 7 and on an emulator posing as a D50F. */
    @Test
    fun theDaemonHostsTheWindowAsTheShellOnAPublicDisplayOfItsOwn() {
        assertTrue(HostedProjectionBoundary.shellIdentityAccepted(2000, "com.android.shell", 2000, 2000, "android", true))
        assertFalse(HostedProjectionBoundary.shellIdentityAccepted(2000, "com.android.shell", 2000, 2000, "android"))
        val asked = mutableListOf<Int>()
        assertNull("no second try with a display the app can't see",
            HostedProjectionBoundary.allocateDisplay<Any>(true) { asked += it; null })
        assertEquals(listOf(DiLink5HostedProjectionBridge.FLAGS_SEALION7), asked)
    }

    @Test
    fun aRealTargetStillComesFirst() {
        val shared = "shared_fission_bg_XDJAScreenProjection_0"
        assertEquals(shared, target(onlyBackground + shared, allowed = true))
        // A head unit of another kind never gets its background display, whatever the switch says.
        assertNull(diLink5OnlyDisplay(topology(onlyBackground, "dilink50"), allowed = true))
        assertNull(target(onlyBackground, allowed = true, product = "dilink50"))
    }
}
