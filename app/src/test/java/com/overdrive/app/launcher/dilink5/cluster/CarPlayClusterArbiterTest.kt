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

/**
 * #1687: yield to CarPlay's cluster map (focus_map=2), reclaim when it leaves, no flapping. Custom Layouts keeps the
 * cluster instead (owner, 2026-12-21): a phone map is reclaimed at once in any gear, then at a backoff's pace.
 */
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

    /** Polls every 2 s from [from] while the setting reads [focus]; the times a kept session reclaimed. */
    private fun CarPlayClusterArbiter.Decider.keptPolls(focus: Int?, from: Long, until: Long): List<Long> =
        (from..until step CarPlayClusterArbiter.POLL_MS).filter { onFocus(focus, keep = true, now = it) == Action.RECLAIM }

    @Test
    fun keepingTheClusterReclaimsASustainedPhoneMapAtOnceInAnyGearAndNeverYields() {
        for (phone in listOf(CarPlayClusterArbiter.CARPLAY_MAP, CarPlayClusterArbiter.ANDROID_AUTO_MAP)) {
            val d = CarPlayClusterArbiter.Decider()
            var parkedReads = 0
            val notParked = { parkedReads++; false }
            assertEquals(Action.NONE, d.onFocus(1, keep = true, now = 0L, parked = notParked))
            assertEquals(Action.NONE, d.onFocus(phone, keep = true, now = 2_000L, parked = notParked))
            // Two equal reads: taken back at once, out of Park too, and Park is never even read.
            assertEquals(Action.RECLAIM, d.onFocus(phone, keep = true, now = 4_000L, parked = notParked))
            assertFalse(d.yielded)
            assertEquals(0, parkedReads)
            assertEquals(1, d.pace.takes)
        }
    }

    @Test
    fun keptReclaimsGoOutAtOnceThenAfterAboutFiveFifteenAndThirtySecondsThenEachMinute() {
        val d = CarPlayClusterArbiter.Decider()
        // A phone that keeps the focus: the first take on the second read, then at the pace (on the 2 s polls).
        val takes = d.keptPolls(CarPlayClusterArbiter.CARPLAY_MAP, 0L, 240_000L)
        assertEquals(listOf(2_000L, 8_000L, 24_000L, 54_000L, 114_000L, 174_000L, 234_000L), takes)
        assertEquals(listOf(6_000L, 16_000L, 30_000L, 60_000L, 60_000L, 60_000L), takes.zipWithNext { a, b -> b - a })
        assertFalse(d.yielded)
        // Only the take that waited the longest step says the phone keeps winning: each minute from then on.
        val pace = CarPlayClusterArbiter.Backoff()
        val persistent = (0 until 7).map { pace.took(it * 60_000L); pace.persistent }
        assertEquals(listOf(false, false, false, false, true, true, true), persistent)
    }

    @Test
    fun thePaceStartsOverOnlyOnceThePhoneMapHasStayedAwayForTwoMinutes() {
        val d = CarPlayClusterArbiter.Decider()
        assertEquals(listOf(2_000L, 8_000L, 24_000L), d.keptPolls(CarPlayClusterArbiter.CARPLAY_MAP, 0L, 30_000L))
        // Back after a short absence: it waits for its step (30 s after the third take), as if it never left.
        assertEquals(emptyList<Long>(), d.keptPolls(1, 32_000L, 40_000L))
        assertEquals(listOf(54_000L), d.keptPolls(CarPlayClusterArbiter.CARPLAY_MAP, 42_000L, 56_000L))
        // Away a little under two minutes, with an unreadable value and a lone phone read on the way: still paced.
        assertEquals(emptyList<Long>(), d.keptPolls(1, 58_000L, 80_000L))
        assertEquals(Action.NONE, d.onFocus(null, keep = true, now = 82_000L))
        assertEquals(Action.NONE, d.onFocus(2, keep = true, now = 84_000L))
        assertEquals(emptyList<Long>(), d.keptPolls(1, 86_000L, 178_000L))
        assertEquals(4, d.pace.takes)
        // Two minutes from the first read that counted (at 60 s): the pace starts over, and the next map goes at once.
        assertEquals(emptyList<Long>(), d.keptPolls(1, 180_000L, 182_000L))
        assertEquals(0, d.pace.takes)
        assertEquals(listOf(186_000L), d.keptPolls(CarPlayClusterArbiter.ANDROID_AUTO_MAP, 184_000L, 188_000L))
        assertEquals(1, d.pace.takes)
    }

    @Test
    fun theOwnersAskGoesOutAtOnceAndStartsThePaceOverWhileAnAutomaticAskWaitsForIt() {
        val d = CarPlayClusterArbiter.Decider()
        // An automatic start's ask is the first take.
        assertEquals(5_000L, d.onAsk(manual = false, now = 0L))
        // The watch counts the map afresh after it, and the next take waits for its step.
        assertEquals(listOf(Action.NONE, Action.NONE), listOf(d.onFocus(2, keep = true, now = 2_000L),
            d.onFocus(2, keep = true, now = 4_000L)))
        assertNull(d.onAsk(manual = false, now = 4_000L))
        assertEquals(Action.RECLAIM, d.onFocus(2, keep = true, now = 6_000L))
        assertNull(d.onAsk(manual = false, now = 10_000L))
        assertEquals(15_000L, d.pace.waitMs(6_000L))
        // The owner's own ask goes out now, whatever the pace, and the pace starts over from it.
        assertEquals(5_000L, d.onAsk(manual = true, now = 10_000L))
        assertEquals(1, d.pace.takes)
        assertFalse(d.yielded)
        assertEquals(15_000L, d.onAsk(manual = false, now = 15_000L))
    }

    @Test
    fun aYieldFromBeforeTheSwitchIsTakenBackOnceTheSessionKeepsTheCluster() {
        val d = CarPlayClusterArbiter.Decider()
        assertEquals(listOf(Action.NONE, Action.YIELD), d.feed(2, 2))
        assertTrue(d.yielded)
        // The debug property cleared mid-session: the next poll keeps the cluster and takes the map back at once.
        assertEquals(Action.RECLAIM, d.onFocus(2, keep = true, now = 4_000L))
        assertFalse(d.yielded)
        // Set again: the old rules, with a fresh yield to the map.
        assertEquals(Action.YIELD, d.onFocus(2, keep = false, now = 6_000L))
    }

    @Test
    fun onlyACustomLayoutsSessionKeepsTheClusterAndTheDebugPropertyBringsBackTheYield() {
        // The Navigator and OverDrive's map keep today's yield.
        assertFalse(CarPlayClusterArbiter.keepsCluster(customLayouts = false) { false })
        assertTrue(CarPlayClusterArbiter.keepsCluster(customLayouts = true) { false })
        assertFalse(CarPlayClusterArbiter.keepsCluster(customLayouts = true) { true })
        assertEquals("persist.overdrive.cl.yield_phone_map", CarPlayClusterArbiter.YIELD_PROPERTY)
        for (on in listOf("1", "true", " TRUE\n")) {
            assertTrue(on, CarPlayClusterArbiter.yieldsToPhoneMap { name ->
                assertEquals(CarPlayClusterArbiter.YIELD_PROPERTY, name)
                on
            })
        }
        for (off in listOf(null, "", "0", "false", "yes", "2")) assertFalse("$off", CarPlayClusterArbiter.yieldsToPhoneMap { off })
        // Off the car (no SystemProperties) it keeps the cluster.
        assertFalse(CarPlayClusterArbiter.yieldsToPhoneMap())
    }

    @Test
    fun aKeptSessionsReleaseLeavesASavedFullAloneOnlyWhileAPhoneMapHasTheFocus() {
        fun status(focus: Int?, yielded: Boolean, keeps: Boolean) =
            CarPlayClusterArbiter.Status(Observation(focus, 4), yielded, keeps)
        assertTrue(status(1, yielded = true, keeps = false).phoneHoldsCluster)
        assertFalse(status(2, yielded = false, keeps = false).phoneHoldsCluster)
        for (phone in listOf(2, 3)) assertTrue(status(phone, yielded = false, keeps = true).phoneHoldsCluster)
        for (other in listOf(0, 1, null)) assertFalse("$other", status(other, yielded = false, keeps = true).phoneHoldsCluster)
        val cast = read("app/src/main/java/com/overdrive/app/launcher/DiLink5ClusterCast.kt")
        assertTrue(cast.contains("CarPlayClusterArbiter.status(live.generation)?.phoneHoldsCluster == true"))
    }

    @Test
    fun aKeptWatchSaysSoAndAKeptAskNeverYieldsIt() {
        val config = DaemonLogger.getConfig()
        DaemonLogger.configure(DaemonLogger.Config.defaults().withConsoleLog(false).withFileLog(false))
        try {
            CarPlayClusterArbiter.start(4_201L, isLive = { true }, reclaim = { false }, keep = { true })
            assertTrue(CarPlayClusterArbiter.status(4_201L)!!.keeps)
            CarPlayClusterArbiter.phoneMapKept(4_201L)
            assertFalse(CarPlayClusterArbiter.status(4_201L)!!.yielded)
            assertEquals(0, CarPlayClusterArbiter.status(4_201L)!!.takes)
            assertNull(CarPlayClusterArbiter.status(4_201L)!!.sent)
            // A keep that throws is no keep.
            CarPlayClusterArbiter.start(4_202L, isLive = { true }, reclaim = { false }, keep = { error("unread") })
            assertFalse(CarPlayClusterArbiter.status(4_202L)!!.keeps)
        } finally {
            CarPlayClusterArbiter.stop(4_201L)
            CarPlayClusterArbiter.stop(4_202L)
            DaemonLogger.configure(config)
        }
        // Each reclaim's line: its reason, the map, and when the next may go out, in kinds and numbers only.
        val arbiter = read("app/src/main/java/com/overdrive/app/launcher/dilink5/cluster/CarPlayClusterArbiter.kt")
        val line = arbiter.substringAfter("private fun dispatchReclaim(").substringBefore("\n    }")
        assertTrue(line.contains("\"sent=\$sent reason=\$reason focus=\${focus ?: \"unread\"}\""))
        assertTrue(line.contains("\"; take \$takes, next allowed in \${(it + 999L) / 1_000L} s\""))
        val poll = arbiter.substringAfter("private fun poll(").substringBefore("\n    }")
        assertTrue(poll.contains("if (keeps) dispatchReclaim(current, REASON_PHONE_MAP, focus, wait)"))
        // Kept, Park is read for no reclaim.
        assertTrue(poll.contains("val parked = if (!keeps && focus != null && !isPhoneMap(focus) && current.decider.yielded)"))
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
        assertTrue(cast.contains("if (live.sealion7Hdmi) {\n                val customLayouts = target.kind == SessionKind.CUSTOM\n" +
            "                CarPlayClusterArbiter.start("))
        assertTrue(cast.contains(".reassert(context, expectedGeneration)"))
        // Only a Custom Layouts session keeps the cluster; the property is read at each poll.
        assertTrue(cast.contains("keep = { CarPlayClusterArbiter.keepsCluster(customLayouts) },"))
        assertTrue(cast.contains("CarPlayClusterArbiter.reclaimNow(it.generation)"))
        // The hosted view's window goes back on top only for a live hosted Custom Layouts session, by its own bridge.
        val raise = cast.substringAfter("fun raiseCustomLayoutsHosted(").substringBefore("\n    }")
        assertTrue(raise.contains("it.kind == SessionKind.CUSTOM && it.generation == expectedGeneration && " +
            "it.projectionTransport == \"hosted\""))
        assertTrue(raise.contains("DiLink5HostedProjectionBridge.raise(live.hostedResourceGeneration)"))
        val bridge = read("app/src/main/java/com/overdrive/app/launcher/dilink5/cluster/DiLink5HostedProjectionBridge.kt")
            .substringAfter("fun raise(").substringBefore("\n    }")
        assertTrue(bridge.contains("sessions[generation]?.takeIf { it.sealion7Hdmi && !it.surfaceLost }"))
        assertTrue(bridge.contains(".setAction(ACTION_RAISE)"))
        assertTrue(bridge.contains("putBinder(EXTRA_BRIDGE, binder)"))
        val service = read("app/src/main/java/com/overdrive/app/launcher/dilink5/cluster/DiLink5HostedProjectionService.kt")
        val raised = service.substringAfter("private fun raiseSealion(").substringBefore("\n    }")
        assertTrue(raised.contains("bridge == null || bridge != overlay.bridge || !state.published || state.hidden"))
        // Hidden before it is taken down, so its lost Surface hides nothing and no hide is counted; re-added at once.
        assertTrue(raised.indexOf("state.hidden = true") in 0 until raised.indexOf("removeViewImmediate(overlay.view)"))
        assertTrue(raised.contains("scheduleReadd(0L)"))
        for (never in listOf("state.hides", "hideSealion(", "misses")) assertFalse(never, raised.contains(never))
        assertTrue(service.contains("params.title = DiLink5HostedProjectionBridge.WINDOW_TITLE"))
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
