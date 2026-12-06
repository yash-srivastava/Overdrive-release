package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.launcher.dilink5.cluster.CarPlayClusterArbiter.Action
import com.overdrive.app.launcher.dilink5.cluster.CarPlayClusterArbiter.Observation
import com.overdrive.app.monitor.BoundedShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #1687: yield to CarPlay's cluster map (focus_map=2), reclaim when it leaves, no flapping. */
class CarPlayClusterArbiterTest {

    private fun CarPlayClusterArbiter.Decider.feed(vararg values: Int?) = values.map { onFocus(it) }

    @Test
    fun readsFocusThroughTheBoundedSettingsCommandAndParsesItsOutput() {
        assertEquals(2, CarPlayClusterArbiter.readFocus { command, deadlineMs ->
            assertEquals("exec /system/bin/settings get global moet_extension_navi_focus_map", command)
            assertEquals(BoundedShell.DEFAULT_DEADLINE_MS, deadlineMs)
            " 2\n"
        })
        assertEquals(0, CarPlayClusterArbiter.readFocus { _, _ -> "0" })
        for (unreadable in listOf(null, "null", "", "  ", "permission denied", "2\nerror")) {
            assertNull(CarPlayClusterArbiter.readFocus { _, _ -> unreadable })
        }
    }

    @Test
    fun fullModeNoticeRequiresAConfirmedFullSelectionButDoesNotInferVisibilityFromFocus() {
        assertTrue(Observation(focus = 2, savedMode = 4).savedFull)
        assertTrue(Observation(focus = 1, savedMode = 4).savedFull)
        assertTrue(Observation(focus = null, savedMode = 4).savedFull)
        assertFalse(Observation(focus = 2, savedMode = 1).savedFull)
        assertFalse(Observation(focus = 2, savedMode = -1).savedFull)
        assertFalse(Observation(focus = 2, savedMode = null).savedFull)
    }

    @Test
    fun yieldsOnASustainedTwoAndReclaimsWhenItLeaves() {
        val d = CarPlayClusterArbiter.Decider()
        assertEquals(listOf(Action.NONE, Action.NONE), d.feed(1, 1))
        assertEquals(listOf(Action.NONE, Action.YIELD, Action.NONE), d.feed(2, 2, 2))
        assertTrue(d.yielded)
        assertEquals(listOf(Action.NONE, Action.RECLAIM), d.feed(0, 0))
        assertFalse(d.yielded)
    }

    @Test
    fun aSingleTransientReadNeverFlapsTheCluster() {
        val d = CarPlayClusterArbiter.Decider()
        assertEquals(listOf(Action.NONE, Action.NONE, Action.NONE, Action.NONE), d.feed(1, 2, 1, 2))
        assertFalse(d.yielded)
        d.feed(2, 2)
        assertEquals(listOf(Action.NONE, Action.NONE), d.feed(1, 2))
        assertTrue("one non-2 read doesn't reclaim", d.yielded)
    }

    @Test
    fun unreadableValuesBreakTheStreakWithoutChangingArbitration() {
        val d = CarPlayClusterArbiter.Decider()
        assertEquals(listOf(Action.NONE, Action.NONE, Action.NONE), d.feed(null, 2, null))
        assertEquals(listOf(Action.NONE, Action.YIELD), d.feed(2, 2))
        assertEquals(listOf(Action.NONE, Action.NONE, Action.NONE), d.feed(1, null, 1))
        assertTrue(d.yielded)
        assertEquals(Action.RECLAIM, d.onFocus(1))
    }

    @Test
    fun manualReclaimHoldsWhileTheSettingStaysStuckAtTwoThenReArms() {
        val d = CarPlayClusterArbiter.Decider()
        d.feed(2, 2)
        assertTrue(d.yielded)
        d.onManualReclaim(2)
        assertFalse(d.yielded)
        // CarPlay left the setting at 2 after the route: don't yield again on the stale value.
        assertEquals(listOf(Action.NONE, Action.NONE, Action.NONE), d.feed(2, 2, 2))
        assertFalse(d.yielded)
        // Once it leaves 2, a new CarPlay route yields again.
        d.feed(0, 0)
        assertEquals(listOf(Action.NONE, Action.YIELD), d.feed(2, 2))
    }

    @Test
    fun manualReclaimWithUnreadableFocusKeepsTheLastKnownYieldFromImmediatelyReturning() {
        val d = CarPlayClusterArbiter.Decider()
        d.feed(2, 2, null)
        d.onManualReclaim(null)
        assertEquals(listOf(Action.NONE, Action.NONE), d.feed(2, 2))
        d.feed(1, 1)
        assertEquals(listOf(Action.NONE, Action.YIELD), d.feed(2, 2))
    }

    @Test
    fun wiringIsScopedToTheSealion7HostedCastAndTheReclaimRoute() {
        val cast = read("app/src/main/java/com/overdrive/app/launcher/DiLink5ClusterCast.kt")
        assertTrue(cast.contains("if (live.sealion7Hdmi) {\n                CarPlayClusterArbiter.start("))
        assertTrue(cast.contains(".reassert(context, expectedGeneration)"))
        assertTrue(cast.contains("CarPlayClusterArbiter.reclaimNow(it.generation)"))
        val server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java")
        assertTrue(server.contains("return ClusterReclaimApiHandler.handle(method, path, out);"))
        assertTrue(server.contains("if (clean.equals(\"/api/cluster/reclaim\")) return true;"))
        val auth = read("app/src/main/java/com/overdrive/app/server/AuthMiddleware.java")
        assertFalse(auth.contains("/api/cluster/reclaim"))
        val keymap = read("app/src/main/assets/web/shared/key-mapping.js")
        assertTrue(keymap.contains("id: 'cluster_reclaim', i18n: 'keymap.act_cluster_reclaim'"))
        val arbiter = read("app/src/main/java/com/overdrive/app/launcher/dilink5/cluster/CarPlayClusterArbiter.kt")
        // Yield never writes the focus setting.
        assertFalse(arbiter.contains("Settings.Global.put"))
    }

    private fun read(path: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(6) {
            val f = File(dir, path)
            if (f.isFile) return f.readText()
            dir = dir?.parentFile
        }
        throw AssertionError("Missing $path")
    }
}
