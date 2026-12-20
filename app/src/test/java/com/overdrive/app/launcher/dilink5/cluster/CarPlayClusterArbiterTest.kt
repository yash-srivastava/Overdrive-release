package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.launcher.dilink5.cluster.CarPlayClusterArbiter.Action
import com.overdrive.app.launcher.dilink5.cluster.CarPlayClusterArbiter.Observation
import com.overdrive.app.logging.DaemonLogger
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
    fun aManualReclaimThePhoneMapKeptYieldsAgainAndReclaimsOnlyOnceItLeavesInPark() {
        val d = CarPlayClusterArbiter.Decider()
        d.feed(2, 2)
        d.onManualReclaim(2)
        // Custom Layouts' window stayed under CarPlay's: back to the automatic rules.
        d.onKept()
        assertTrue(d.yielded)
        // The value it stayed at raises no second yield.
        assertEquals(listOf(Action.NONE, Action.NONE), d.feed(2, 2))
        // Out of Park the map leaving keeps the yield; in Park it reclaims.
        assertEquals(listOf(Action.NONE, Action.NONE), listOf(d.onFocus(1) { false }, d.onFocus(1) { false }))
        assertTrue(d.yielded)
        assertEquals(Action.RECLAIM, d.onFocus(1))
        // A new route yields again.
        assertEquals(listOf(Action.NONE, Action.YIELD), d.feed(2, 2))
    }

    @Test
    fun anExplicitStartsReclaimBeforeTheFirstPollHoldsTheStuckValueUntilItIsKept() {
        // Custom Layouts' own start reclaims right after the watch starts, before any poll counted a value.
        val d = CarPlayClusterArbiter.Decider()
        d.onManualReclaim(3)
        assertEquals(listOf(Action.NONE, Action.NONE, Action.NONE), d.feed(3, 3, 3))
        assertFalse(d.yielded)
        d.onKept()
        assertEquals(listOf(Action.NONE, Action.RECLAIM), d.feed(0, 0))
        // Shown after the reclaim (nothing kept): the map leaving sends nothing more.
        val shown = CarPlayClusterArbiter.Decider()
        shown.onManualReclaim(2)
        assertEquals(listOf(Action.NONE, Action.NONE, Action.NONE, Action.NONE), shown.feed(2, 2, 1, 1))
        assertEquals(listOf(Action.NONE, Action.YIELD), shown.feed(2, 2))
    }

    @Test
    fun aKeptReclaimYieldsOnlyTheLiveWatchItNames() {
        val config = DaemonLogger.getConfig()
        DaemonLogger.configure(DaemonLogger.Config.defaults().withConsoleLog(false).withFileLog(false))
        var live = true
        try {
            CarPlayClusterArbiter.start(4_101L, isLive = { live }, reclaim = { false })
            CarPlayClusterArbiter.phoneMapKept(4_100L)
            assertFalse(CarPlayClusterArbiter.status(4_101L)!!.yielded)
            CarPlayClusterArbiter.phoneMapKept(4_101L)
            assertTrue(CarPlayClusterArbiter.status(4_101L)!!.yielded)
            live = false
            assertNull(CarPlayClusterArbiter.status(4_101L))
        } finally {
            CarPlayClusterArbiter.stop(4_101L)
            DaemonLogger.configure(config)
        }
        // Under the command lock, as a manual reclaim: no poll acts on a sample taken before it.
        val kept = read("app/src/main/java/com/overdrive/app/launcher/dilink5/cluster/CarPlayClusterArbiter.kt")
            .substringAfter("fun phoneMapKept(").substringBefore("\n    }")
        val lock = kept.indexOf("synchronized(current.commandLock)")
        assertTrue(lock >= 0 && lock < kept.indexOf("isCurrentLocked(current)") && lock < kept.indexOf("current.decider.onKept()"))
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
