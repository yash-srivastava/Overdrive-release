package com.overdrive.app.launcher.dilink5.cluster

import com.overdrive.app.monitor.GearMonitor.GEAR_D
import com.overdrive.app.monitor.GearMonitor.GEAR_P
import com.overdrive.app.monitor.GearMonitor.GEAR_R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Log F39WD8AC: the dash left Full three times in D and each time that ended the projection for the drive. A projection
 * that is on keeps the cluster (owner, 2026-12-22): the size is asked back in any gear, at a pace that never stops.
 */
class InstrumentSizeHoldTest {
    private val unknown = com.overdrive.app.byd.BydVehicleData.UNAVAILABLE

    /** Panel reads every second from [from] while it reads [mode]; the times a request went out. */
    private fun InstrumentSizeHold.lostReads(from: Long, until: Long, gear: Int, mode: Int = 1, yielded: Boolean = false) =
        (from..until step 1_000L).filter { now -> lost(mode, gear, yielded, now).also { if (it) took(sent = true, now = now) } }

    @Test
    fun aLostSizeIsAskedBackASecondLaterInAnyGearThenAtThePaceAndNeverGivenUp() {
        // That second lets the instrument take the car's own change first: a Full right behind it could be missed, and is
        // not asked for again once the setting reads Full.
        for (gear in listOf(GEAR_P, GEAR_R, GEAR_D, unknown)) {
            val hold = InstrumentSizeHold()
            assertEquals("gear $gear", listOf(1_000L, 6_000L, 21_000L, 51_000L, 111_000L, 171_000L, 231_000L),
                hold.lostReads(0L, 231_000L, gear))
        }
    }

    @Test
    fun eachNewLossIsLeftThatSecond() {
        val hold = InstrumentSizeHold()
        assertEquals(listOf(1_000L), hold.lostReads(0L, 1_000L, GEAR_D))
        hold.full(2_000L)
        // Lost again well after the pace allows the next request.
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 60_000L))
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 60_999L))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 61_000L))
    }

    @Test
    fun anOpenTheAppDidNotConfirmIsAskedForAgainThoughTheSettingStaysAsItWas() {
        // A measured build's open leaves the setting where it was (Off here), so the setting says nothing of it.
        val hold = InstrumentSizeHold()
        assertTrue("nothing was lost", hold.settled(1))
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 0L))
        assertTrue("not asked yet: back by itself", hold.settled(1))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 1_000L))
        hold.took(sent = false, now = 1_000L)
        assertFalse("asked, not confirmed", hold.settled(1))
        assertTrue("the setting itself reads Full", hold.settled(4))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 6_000L))
        hold.took(sent = true, now = 6_000L)
        assertTrue("confirmed", hold.settled(1))
    }

    @Test
    fun aGearChangeAsksAtOnceBecauseTheCarMayTakeItInTheNextGear() {
        val hold = InstrumentSizeHold()
        assertEquals(listOf(1_000L, 6_000L, 21_000L), hold.lostReads(0L, 30_000L, GEAR_D))
        assertEquals(listOf(31_000L, 36_000L), hold.lostReads(31_000L, 40_000L, GEAR_P))
        // An unreadable gear is no change, and neither is the same gear after it.
        assertEquals(emptyList<Long>(), hold.lostReads(41_000L, 43_000L, unknown))
        assertEquals(emptyList<Long>(), hold.lostReads(44_000L, 46_000L, GEAR_P))
    }

    @Test
    fun theOwnerAskingAgainIsAnsweredAtOnce() {
        val hold = InstrumentSizeHold()
        assertEquals(listOf(1_000L, 6_000L, 21_000L), hold.lostReads(0L, 30_000L, unknown))
        hold.askNow()
        assertEquals(listOf(31_000L, 36_000L), hold.lostReads(31_000L, 40_000L, unknown))
        // At Full there is nothing to ask: the next loss follows the pace it had.
        hold.full(41_000L)
        hold.askNow()
        hold.full(42_000L)
        assertEquals(emptyList<Long>(), hold.lostReads(43_000L, 45_000L, unknown))
    }

    @Test
    fun whileAPhoneMapHasTheClusterNothingIsAsked() {
        val hold = InstrumentSizeHold()
        assertEquals(emptyList<Long>(), hold.lostReads(0L, 30_000L, GEAR_D, yielded = true))
        assertEquals(listOf(31_000L), hold.lostReads(31_000L, 33_000L, GEAR_D))
    }

    @Test
    fun aDriverWhoKeepsPressingTheViewButtonIsNotFoughtEachSecond() {
        val hold = InstrumentSizeHold()
        val takes = mutableListOf<Long>()
        var mode = 4
        for (now in 0L..240_000L step 1_000L) {
            // The button every three seconds.
            if (now % 3_000L == 0L) mode = 1
            if (mode == 4) hold.full(now) else if (hold.lost(mode, GEAR_D, yielded = false, now = now)) {
                hold.took(sent = true, now = now)
                takes += now
                mode = 4
            }
        }
        assertEquals(listOf(1_000L, 6_000L, 21_000L, 51_000L, 111_000L, 171_000L, 231_000L), takes)
    }

    @Test
    fun twoQuietMinutesAtFullStartThePaceOver() {
        val hold = InstrumentSizeHold()
        hold.lostReads(0L, 25_000L, GEAR_D)
        for (now in 26_000L..150_000L step 1_000L) hold.full(now)
        assertEquals(listOf(152_000L, 157_000L), hold.lostReads(151_000L, 160_000L, GEAR_D))
    }

    @Test
    fun aLossInBetweenStartsTheTwoQuietMinutesOver() {
        val hold = InstrumentSizeHold()
        hold.lostReads(0L, 51_000L, GEAR_D)
        hold.full(52_000L)
        assertEquals(emptyList<Long>(), hold.lostReads(100_000L, 102_000L, GEAR_D))
        for (now in 103_000L..172_000L step 1_000L) hold.full(now)
        // Only 69 s at Full since: the pace goes on where it was, a minute between requests.
        assertEquals(listOf(174_000L), hold.lostReads(173_000L, 200_000L, GEAR_D))
    }

    @Test
    fun theStatusSaysWhatTheDashReadsOnlyWhileItIsNotFull() {
        val hold = InstrumentSizeHold()
        assertNull(hold.status)
        hold.lost(2, GEAR_D, yielded = false, now = 0L)
        hold.took(sent = false, now = 0L)
        assertEquals(InstrumentSizeHold.Status(mode = 2, asks = 1, sent = false), hold.status)
        hold.lostReads(1_000L, 6_000L, GEAR_D, mode = 1)
        assertEquals(InstrumentSizeHold.Status(mode = 1, asks = 2, sent = true), hold.status)
        // A gear change starts the pace over, not the count of what this loss took.
        hold.lostReads(7_000L, 7_000L, GEAR_P, mode = 1)
        assertEquals(3, hold.status?.asks)
        hold.full(8_000L)
        assertNull(hold.status)
    }

    @Test
    fun theLogSaysWhatLeftFullWhereAndWhatCameOfIt() {
        val hold = InstrumentSizeHold()
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 0L))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 1_000L))
        assertEquals("Instrument navigation reads 1 (Off), not Full: gear D, 54 km/h; asked for Full, sent=true " +
            "(request 1, next in 5 s)", hold.took(sent = true, now = 1_000L, speed = "54 km/h"))
        assertNull(hold.took0(4_000L))
        assertEquals("Instrument navigation is at Full again after 4 s and 1 request(s)", hold.full(4_000L))
        assertNull("said once", hold.full(5_000L))
        assertNull("nothing was lost", InstrumentSizeHold().full(1_000L))
        val blind = InstrumentSizeHold()
        blind.lost(3, unknown, yielded = false, now = 0L)
        assertEquals("Instrument navigation reads 3 (Small), not Full: gear unknown; asked for Full, sent=false " +
            "(request 1, next in 5 s)", blind.took(sent = false, now = 0L))
    }

    /** Not due: no request, so no line. */
    private fun InstrumentSizeHold.took0(now: Long): String? = if (lost(1, GEAR_D, yielded = false, now = now)) "due" else null

    // ── The cast's wiring ──

    private val root = File(".").canonicalFile.let { if (File(it, "app/src").isDirectory) it else it.parentFile }
    private val cast = File(root, "app/src/main/java/com/overdrive/app/launcher/DiLink5ClusterCast.kt").readText()
    private fun method(name: String) = cast.substringAfter("private fun $name(").substringBefore("\n    }")

    @Test
    fun noGearIsReadToStartHoldOrPutBackAProjection() {
        val session = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/DiLink5InstrumentFullSession.kt").readText()
        val size = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/InstrumentNaviSize.kt").readText()
        val arbiter = File(root, "app/src/main/java/com/overdrive/app/launcher/dilink5/cluster/CarPlayClusterArbiter.kt").readText()
        for ((name, source) in listOf("session" to session, "size" to size, "arbiter" to arbiter)) {
            for (gate in listOf("isDiLink5AccOnAndParked", "GEAR_P", "parked()", "GearMonitor")) {
                assertFalse("$gate in $name", source.contains(gate))
            }
        }
        for (gate in listOf("instrument_park_only", "parkOnly", "retryOpenAllowed", "mayOpenNow")) {
            assertFalse("$gate in the cast", cast.contains(gate))
        }
        for (locale in File(root, "app/src/main/assets/server-i18n").listFiles().orEmpty()) {
            assertFalse(locale.name, locale.readText().contains("instrument_park_only"))
        }
    }

    @Test
    fun aLostSizeIsHeldAndOnlyTheOtherPanelProblemsEndTheWindow() {
        val watch = method("watchSealion7Panel")
        val hold = watch.indexOf("holdInstrumentFull(context, live, it)")
        assertTrue(hold in 0 until watch.indexOf("withdrawMapArea("))
        assertTrue(hold < watch.indexOf("failGuardedSession("))
        val lost = watch.lastIndexOf(" -> {", hold)
        assertTrue(watch.substring(0, lost).endsWith("problem == null || problem == INSTRUMENT_MODE && isLiveSession(live)"))
        // At Full for good only once the dash reads it, or a measured build's open was confirmed.
        assertTrue(watch.indexOf("problem == null && live.instrumentHold.settled(mode) -> ") in 0 until lost)
        val take = method("holdInstrumentFull")
        // One request at a time, never against a stop: under the lock a stop takes to move the generation on.
        val lock = take.indexOf("synchronized(taskMutationLock.lock)")
        assertTrue(lock >= 0 && lock < take.indexOf("isLiveSession(live) && DiLink5InstrumentFullSession.take("))
        for (never in listOf("withdrawMapArea(", "failGuardedSession(", "stopInternal(")) assertFalse(never, take.contains(never))
    }

    @Test
    fun aStopHandsOverWhatTheDashLastReadForThePutBack() {
        // An ACC-off reads nothing itself, and a dash the car left at Off would pass for a size the owner picked since.
        assertTrue(method("releaseInstrumentMode").contains("lost = live.instrumentHold.status?.mode"))
        val session = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/DiLink5InstrumentFullSession.kt").readText()
        assertTrue(session.contains("if (NaviSize.applies()) NaviSize.close(context, lost)"))
        assertTrue(session.contains("worker.execute { size.putBack(lost) { !wanted } }"))
    }

    @Test
    fun castingTheSameAppAgainAsksAtOnceAndNeverEndsTheRunningWindow() {
        // Tapped again because the dash does not show it: a lost size or an unreadable panel is no reason to take it down.
        val ready = method("hdmiPanelReady")
        assertTrue(ready.contains("INSTRUMENT_MODE, Sealion7HdmiProjection.UNREAD -> isLiveSession(live)"))
        val start = method("startTargetAdmitted")
        val asked = start.indexOf("live.instrumentHold.askNow()")
        assertTrue(asked in 0 until start.indexOf("return StartTicket(generation)", asked))
        assertTrue(start.indexOf("!hdmiPanelReady(context, live)") in 0 until asked)
    }
}
