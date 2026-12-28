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
    fun aLostSizeIsAskedBackAtOnceInAnyGearThenAtThePaceAndNeverGivenUp() {
        // At once, and once more a second later: a request right behind the car's own change could have been missed.
        for (gear in listOf(GEAR_P, GEAR_R, GEAR_D, unknown)) {
            val hold = InstrumentSizeHold()
            assertEquals("gear $gear", listOf(0L, 1_000L, 6_000L, 21_000L, 51_000L, 111_000L, 171_000L, 231_000L),
                hold.lostReads(0L, 231_000L, gear))
        }
    }

    @Test
    fun aDriverWhoPressesTheWheelButtonAgainAndAgainGetsTheLayoutBackAtOnceEachTime() {
        // Log 79AY6SGA (2026-12-23): six of seven losses came 0.2 to 0.4 s after the wheel's return button, which the instrument
        // answers itself. Log 63HHHVX5: a pace that counted requests that worked kept the layout away for up to 58 s.
        val hold = InstrumentSizeHold()
        for (lostAt in listOf(38_500L, 42_700L, 48_800L, 50_300L, 79_800L, 82_100L)) {
            assertTrue("$lostAt", hold.lost(1, GEAR_D, yielded = false, now = lostAt))
            assertTrue(hold.took(sent = true, now = lostAt).endsWith("(request 1, next in 1 s)"))
            assertFalse(hold.lost(1, GEAR_D, yielded = false, now = lostAt + 200L))
            assertFalse("back, but once more all the same", hold.calls(4, lostAt + 300L))
            assertTrue(hold.repeats(lostAt + 1_000L))
            hold.took(sent = true, now = lostAt + 1_000L)
            assertEquals("Instrument navigation is at Full again after 0.3 s and 1 request(s)", hold.full(lostAt + 1_100L, 4))
        }
    }

    @Test
    fun aFullWithTheInstrumentsOwnPictureOnItIsALossLikeAnyOther() {
        // The car's navigation closed its map, a phone's map ended, or the word that ours is open was lost: the size stays Full.
        val hidden = InstrumentPicture.HIDDEN
        val hold = InstrumentSizeHold()
        assertTrue(hold.calls(hidden, 0L))
        assertTrue(hold.lost(hidden, GEAR_D, yielded = false, now = 0L))
        assertEquals("Instrument navigation is at Full with the instrument's own picture: gear D, 42 km/h; asked for Full with the " +
            "map open, sent=true (request 1, next in 1 s)", hold.took(sent = true, now = 0L, speed = "42 km/h", opens = true))
        assertFalse("no answer yet", hold.calls(null, 500L))
        // An instrument that goes on keeping it is asked at the pace.
        val asked = (700L..60_000L step 100L).filter { now ->
            hold.calls(hidden, now) && hold.lost(hidden, GEAR_D, yielded = false, now = now).also { if (it) hold.took(sent = true, now = now) }
        }
        assertEquals(listOf(1_000L, 6_000L, 21_000L, 51_000L), asked)
        assertEquals(hidden, hold.waiting?.mode)
        // The size goes as well, then all is back.
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 60_500L))
        assertEquals("Instrument navigation is at Full again after 61.0 s and 5 request(s)", hold.full(61_000L, 4))
        assertNull(hold.status)
        // Let through at the first request: once more all the same, and done.
        val back = InstrumentSizeHold()
        back.lost(hidden, GEAR_D, yielded = false, now = 0L)
        back.took(sent = true, now = 0L)
        assertFalse(back.calls(4, 200L))
        assertTrue(back.repeats(1_000L))
        back.took(sent = true, now = 1_000L)
        assertEquals("Instrument navigation is at Full again after 0.2 s and 1 request(s)", back.full(1_100L, 4))
        assertFalse("a phone's map it stepped aside for", InstrumentSizeHold().lost(hidden, GEAR_D, yielded = true, now = 0L))
    }

    @Test
    fun aSettingBackAtFullIsOurOwnWordUntilFullWasAskedForTwice() {
        // BYD's request writes the setting itself. An instrument that was still closing missed it, and nothing would say so.
        val hold = InstrumentSizeHold()
        hold.lost(1, GEAR_D, yielded = false, now = 0L)
        hold.took(sent = true, now = 0L)
        assertFalse(hold.calls(4, 100L))
        assertFalse(hold.repeats(999L))
        assertNull("the loss stays open", hold.full(500L, 4))
        assertEquals(1, hold.status?.asks)
        assertTrue("whatever the setting reads", hold.calls(4, 1_000L))
        assertTrue(hold.repeats(1_000L))
        hold.took(sent = true, now = 1_000L)
        assertFalse("only once", hold.repeats(5_000L))
        assertTrue("now it counts", hold.calls(4, 1_100L))
        assertEquals("Instrument navigation is at Full again after 0.1 s and 1 request(s)", hold.full(1_100L, 4))
        assertNull(hold.status)
        // Yielded to a phone's map meanwhile: not even the repeat.
        val yields = InstrumentSizeHold()
        yields.lost(1, GEAR_D, yielded = false, now = 0L)
        yields.took(sent = true, now = 0L)
        yields.lost(1, GEAR_D, yielded = true, now = 500L)
        assertFalse(yields.repeats(1_000L))
    }

    @Test
    fun anInstrumentThatRefusesFullIsNotAskedEverySecondForever() {
        // It takes each request for a moment and drops it: the dash would flicker once a second.
        val hold = InstrumentSizeHold()
        val asked = mutableListOf<Long>()
        var fullUntil = -1L
        for (now in 0L..120_000L step 100L) {
            val mode = if (now <= fullUntil) 4 else 1
            val due = if (mode == 4) hold.repeats(now) else hold.lost(1, GEAR_D, yielded = false, now = now)
            if (due) {
                hold.took(sent = true, now = now)
                asked += now
                fullUntil = now + 200L
            } else if (mode == 4) hold.full(now, 4)
        }
        assertTrue("at first at once: $asked", asked.count { it <= 7_000L } in 8..12)
        assertTrue("then at the pace: $asked", asked.count { it > 20_000L } in 1..3)
        // A Full that holds ends that.
        val steady = InstrumentSizeHold()
        for (lostAt in 0L..90_000L step 10_000L) {
            assertTrue("$lostAt", steady.lost(1, GEAR_D, yielded = false, now = lostAt))
            steady.took(sent = true, now = lostAt)
            steady.calls(4, lostAt + 100L)
            steady.took(sent = true, now = lostAt + 1_000L)
            steady.full(lostAt + 1_100L, 4)
        }
    }

    @Test
    fun anInstrumentThatHearsOnlyBydsWordsIsLeftItsOwnChangeAndToldTwice() {
        // April: the car's own change comes first, then the size with the word about the map, and that once more.
        val hold = InstrumentSizeHold(straight = false, again = true)
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 0L))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 1_000L))
        hold.took(sent = true, now = 1_000L)
        assertFalse("the setting is not all that counts", hold.calls(4, 1_200L))
        assertNull(hold.full(1_300L, 4))
        assertTrue(hold.repeats(2_000L))
        hold.took(sent = true, now = 2_000L)
        assertEquals("Instrument navigation is at Full again after 1.2 s and 1 request(s)", hold.full(2_100L, 4))
    }

    @Test
    fun aPictureThatStaysAwayGetsTheSizeOnceMoreWithOurWindowUp() {
        // What a cast does by itself: its window is there before the size goes to Full. Once a loss, at the third request.
        val hidden = InstrumentPicture.HIDDEN
        val hold = InstrumentSizeHold()
        val steps = mutableListOf<Int>()
        for (now in listOf(0L, 1_000L, 6_000L, 21_000L, 51_000L)) {
            assertTrue("$now", hold.lost(hidden, GEAR_D, yielded = false, now = now))
            if (hold.steps()) steps += hold.status!!.asks + 1
            hold.took(sent = true, now = now)
        }
        assertEquals(listOf(3), steps)
        // Back before the third: a gear change started the pace over, so the second request is still owed its repeat.
        val back = InstrumentSizeHold()
        back.lost(hidden, GEAR_P, yielded = false, now = 0L)
        back.took(sent = true, now = 0L)
        assertTrue(back.lost(hidden, GEAR_D, yielded = false, now = 700L))
        back.took(sent = true, now = 700L)
        back.calls(4, 900L)
        assertTrue(back.repeats(1_700L))
        assertFalse("a picture that is there is not taken away", back.steps())
        val size = InstrumentSizeHold()
        for (now in listOf(0L, 1_000L, 6_000L)) {
            size.lost(1, GEAR_D, yielded = false, now = now)
            assertFalse("another size is asked for as it is", size.steps())
            size.took(sent = true, now = now)
        }
    }

    @Test
    fun whereTheInstrumentIsNotAskedStraightTheCarsOwnChangeComesFirstAndTheSettingIsBelieved() {
        val back = InstrumentSizeHold(straight = false)
        assertFalse(back.lost(1, GEAR_D, yielded = false, now = 0L))
        assertTrue(back.lost(1, GEAR_D, yielded = false, now = 1_000L))
        back.took(sent = true, now = 1_000L)
        assertTrue(back.calls(4, 1_300L))
        assertFalse(back.repeats(5_000L))
        assertEquals("Instrument navigation is at Full again after 1.3 s and 1 request(s)", back.full(1_300L, 4))
        val hold = InstrumentSizeHold(straight = false)
        assertFalse(hold.lost(1, GEAR_D, yielded = false, now = 0L))
        assertFalse(hold.calls(1, 999L))
        assertEquals(listOf(1_000L, 2_000L, 7_000L), hold.lostReads(1_000L, 10_000L, GEAR_D))
        // (a measured build's request is its whole open; another HDMI car hears of the size only through the setting, where a
        // request right behind the car's own change could pass for no change)
    }

    @Test
    fun anOpenTheAppDidNotConfirmIsAskedForAgainThoughTheSettingStaysAsItWas() {
        // A measured build's open leaves the setting where it was (Off here), so the setting says nothing of it.
        val hold = InstrumentSizeHold()
        assertTrue("nothing was lost", hold.settled(1))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 0L))
        assertTrue("not asked yet: back by itself", hold.settled(1))
        hold.took(sent = false, now = 0L)
        assertFalse("asked, not confirmed", hold.settled(1))
        assertTrue("the setting itself reads Full", hold.settled(4))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 1_000L))
        hold.took(sent = true, now = 1_000L)
        assertTrue("confirmed", hold.settled(1))
    }

    @Test
    fun aGearChangeAsksAtOnceBecauseTheCarMayTakeItInTheNextGear() {
        val hold = InstrumentSizeHold()
        assertEquals(listOf(0L, 1_000L, 6_000L, 21_000L), hold.lostReads(0L, 30_000L, GEAR_D))
        assertEquals(listOf(31_000L, 32_000L, 37_000L), hold.lostReads(31_000L, 40_000L, GEAR_P))
        // An unreadable gear is no change, and neither is the same gear after it.
        assertEquals(emptyList<Long>(), hold.lostReads(41_000L, 43_000L, unknown))
        assertEquals(emptyList<Long>(), hold.lostReads(44_000L, 46_000L, GEAR_P))
    }

    @Test
    fun theOwnerAskingAgainIsAnsweredAtOnce() {
        val hold = InstrumentSizeHold()
        assertEquals(listOf(0L, 1_000L, 6_000L, 21_000L), hold.lostReads(0L, 30_000L, unknown))
        hold.askNow()
        assertEquals(listOf(31_000L, 32_000L, 37_000L), hold.lostReads(31_000L, 40_000L, unknown))
    }

    @Test
    fun whileAPhoneMapHasTheClusterNothingIsAsked() {
        val hold = InstrumentSizeHold()
        assertEquals(emptyList<Long>(), hold.lostReads(0L, 30_000L, GEAR_D, yielded = true))
        assertEquals(listOf(31_000L, 32_000L), hold.lostReads(31_000L, 33_000L, GEAR_D))
    }

    @Test
    fun onlyRequestsThatDoNotBringFullBackSlowThePaceDown() {
        val hold = InstrumentSizeHold()
        assertEquals(listOf(0L, 1_000L, 6_000L, 21_000L), hold.lostReads(0L, 25_000L, GEAR_D))
        // Back, by the last request or by the driver, and there for a while: the next loss starts over.
        hold.full(25_500L, 4)
        assertEquals(listOf(27_000L, 28_000L, 33_000L, 48_000L), hold.lostReads(27_000L, 50_000L, GEAR_D))
    }

    @Test
    fun theSettingAloneCallsForARequestOrTheNextPanelLook() {
        val hold = InstrumentSizeHold()
        assertFalse("at Full", hold.calls(4, 0L))
        for (unread in listOf(null, -1, 0, 5)) assertFalse("$unread", hold.calls(unread, 0L))
        for (size in 1..3) assertTrue("left for $size", hold.calls(size, 100L))
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 100L))
        hold.took(sent = true, now = 150L)
        assertFalse("asked: on its way", hold.calls(1, 300L))
        assertFalse("back: once more all the same", hold.calls(4, 300L))
        assertTrue(hold.calls(1, 1_150L))
        hold.took(sent = true, now = 1_150L)
        assertFalse("from here the pace decides", hold.calls(1, 2_200L))
        assertTrue("or the car", hold.calls(4, 2_200L))
        assertTrue(hold.calls(1, 6_150L))
    }

    @Test
    fun aPhoneMapWithTheClusterCallsForNoLook() {
        val hold = InstrumentSizeHold()
        hold.lost(1, GEAR_D, yielded = true, now = 0L)
        assertFalse("nothing is asked for", hold.calls(1, 5_000L))
        assertTrue("back", hold.calls(4, 5_000L))
    }

    @Test
    fun theLastReadingAtFullSaysWhenItWasStillThere() {
        val hold = InstrumentSizeHold()
        assertNull(hold.fullAt)
        hold.full(1_000L, 4)
        hold.calls(4, 1_250L)
        hold.calls(null, 1_500L)
        hold.calls(1, 1_750L)
        hold.lost(1, GEAR_D, yielded = false, now = 1_800L)
        assertEquals(1_250L, hold.fullAt)
        // A panel with no problem is not one at Full: a measured build's open leaves the setting at Off.
        val measured = InstrumentSizeHold()
        measured.full(1_000L, 1)
        measured.full(2_000L, null)
        assertNull(measured.fullAt)
    }

    @Test
    fun theStatusSaysWhatTheDashReadsOnlyWhileItIsNotFull() {
        val hold = InstrumentSizeHold()
        assertNull(hold.status)
        hold.lost(2, GEAR_D, yielded = false, now = 0L)
        hold.took(sent = false, now = 0L)
        assertEquals(InstrumentSizeHold.Status(mode = 2, asks = 1, sent = false), hold.status)
        hold.lostReads(1_000L, 5_000L, GEAR_D, mode = 1)
        assertEquals(InstrumentSizeHold.Status(mode = 1, asks = 2, sent = true), hold.status)
        // A gear change starts the pace over, not the count of what this loss took.
        hold.lostReads(5_500L, 5_500L, GEAR_P, mode = 1)
        assertEquals(3, hold.status?.asks)
        hold.took(sent = true, now = 6_500L)
        hold.full(8_000L, 4)
        assertNull(hold.status)
    }

    @Test
    fun theLogSaysWhatLeftFullWhereAndWhatCameOfIt() {
        val hold = InstrumentSizeHold()
        assertTrue(hold.lost(1, GEAR_D, yielded = false, now = 1_000L))
        assertEquals("Instrument navigation reads 1 (Off), not Full: gear D, 54 km/h; asked for Full, sent=true " +
            "(request 1, next in 1 s)", hold.took(sent = true, now = 1_040L, speed = "54 km/h"))
        hold.calls(4, 1_300L)
        hold.took(sent = true, now = 2_040L)
        assertEquals("Instrument navigation is at Full again after 0.3 s and 1 request(s)", hold.full(2_100L, 4))
        assertNull("said once", hold.full(5_000L, 4))
        assertNull("nothing was lost", InstrumentSizeHold().full(1_000L, 4))
        val opened = InstrumentSizeHold()
        opened.lost(1, unknown, yielded = false, now = 0L)
        assertEquals("Instrument navigation reads 1 (Off), not Full: gear unknown; asked for Full with the map open, sent=true " +
            "(request 1, next in 1 s)", opened.took(sent = true, now = 0L, opens = true))
        val blind = InstrumentSizeHold()
        blind.lost(3, unknown, yielded = false, now = 0L)
        assertEquals("Instrument navigation reads 3 (Small), not Full: gear unknown; asked for Full, sent=false " +
            "(request 1, next in 1 s)", blind.took(sent = false, now = 0L))
        blind.lost(3, unknown, yielded = false, now = 1_000L)
        assertTrue(blind.took(sent = true, now = 1_000L).endsWith("(request 2, next in 5 s)"))
    }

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
        assertTrue(watch.indexOf("problem == null && mode != InstrumentPicture.HIDDEN && live.instrumentHold.settled(mode) -> ") in 0 until lost)
        // At Full, only a live session asks what is on it; no answer yet neither opens nor ends a loss.
        assertTrue(watch.indexOf("if (problem == null && isLiveSession(live)) mode?.let { read ->") in 0 until lost)
        assertTrue(watch.contains("problem == Sealion7HdmiProjection.UNREAD || unanswered -> Unit"))
        val take = method("holdInstrumentFull")
        // One request at a time, never against a stop: under the lock a stop takes to move the generation on.
        val lock = take.indexOf("synchronized(taskMutationLock.lock)")
        assertTrue(lock >= 0 && lock < take.indexOf("isLiveSession(live) && DiLink5InstrumentFullSession.take("))
        for (never in listOf("withdrawMapArea(", "failGuardedSession(", "stopInternal(")) assertFalse(never, take.contains(never))
        // The setting is read between two looks, and what took the size away is looked up once a loss, off this thread.
        // Only for the size: the looks that end the window for another problem stay a second apart.
        assertTrue(watch.contains(
            "if (problem == null || problem == INSTRUMENT_MODE) awaitPanelLook(context, live) else Thread.sleep(TASK_GUARD_POLL_MS)"))
        // A start reads Off, Simple or Small until it raised the size: nothing to look at sooner before the session is live. A
        // lost size is asked back from here, ten times a second and with no whole panel look before it, but never at ACC off.
        val quick = method("awaitPanelLook")
        val order = listOf("Thread.sleep(SEALION7_SIZE_LOOK_MS)", "if (!isLiveSession(live)) continue",
            "DiLink5InstrumentFullSession.shown(DiLink5InstrumentFullSession.sizeNow() ?: continue)", "live.instrumentHold.calls(mode, ",
            "if (mode == DiLink5InstrumentFullSession.FULL && !live.instrumentHold.repeats(", "AccMonitor.isAccStateAuthoritative()",
            "AccMonitor.isAccOn()", "holdInstrumentFull(context, live, mode)")
        assertEquals(order, order.sortedBy { quick.indexOf(it).also { at -> assertTrue(it, at >= 0) } })
        assertTrue(cast.contains("private const val SEALION7_SIZE_LOOK_MS = 100L"))
        assertTrue(take.indexOf("val fullAt = live.instrumentHold.fullAt.takeIf { live.instrumentHold.status == null }") in
            0 until take.indexOf("instrumentHold.lost("))
        assertTrue(take.contains("InstrumentSizeTrace.lost(live.sizeLooks, "))
        // The speed is for the log only: the request does not wait for it.
        assertTrue(take.indexOf("DiLink5InstrumentFullSession.take(") in 0 until take.indexOf("readSpeedNowKmh("))
    }

    @Test
    fun aStartAndEveryRequestTellTheInstrumentThatAMapIsOpen() {
        // The setting at Full is not enough: with no navigation app of the car's own to say that its map is up, the instrument
        // keeps its own picture (#1381). A measured build's open says so itself.
        val session = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/DiLink5InstrumentFullSession.kt").readText()
        assertTrue(session.contains("NaviSize.applies() -> current() && NaviSize.take(context, opens)"))
        assertTrue(session.contains("messages(words(), opens).map { bundle(it, mode) }"))
        // Past BYD's own words never to a build that left with a stuck cluster (#1426), whatever else is asked for.
        val words = session.substringAfter("private fun wordsFor(): Words = when {").substringBefore("\n        }")
        assertEquals(listOf("!Sealion7HdmiProjection.isUnmeasuredSealion7() -> Words.NONE",
            "Sealion7HdmiProjection.takesStraightMessages() -> Words.STRAIGHT", "else -> Words.OWN"),
            words.lines().map { it.trim() }.filter { it.isNotEmpty() })
        assertTrue(session.contains("override val opensAfterSize: Boolean get() = words() == Words.OWN"))
        assertTrue(cast.contains("InstrumentSizeHold(\n            straight = DiLink5InstrumentFullSession.sizeGoesStraight(), " +
            "again = DiLink5InstrumentFullSession.opensMap(),\n        )"))
        // A picture that stays away: the size once more, never against a stop.
        val steps = method("holdInstrumentFull")
        // (it takes seconds: a phone's map can have come meanwhile, so whether the map may open is asked after it)
        val order = listOf("if (live.instrumentHold.steps()) DiLink5InstrumentFullSession.stepSize(context) { isLiveSession(live) }",
            "val opens = CarPlayClusterArbiter.mayOpenMap(live.generation)", "synchronized(taskMutationLock.lock)")
        assertEquals(order, order.sortedBy { steps.indexOf(it).also { at -> assertTrue(it, at >= 0) } })
        val step = session.substringAfter("fun step(context: Context, current: () -> Boolean) {").substringBefore("\n        }")
        assertTrue(step, step.contains("if (!wanted) return"))
        assertFalse("a stop's put-back would not run", step.contains("wanted = true"))
        val take = method("holdInstrumentFull")
        assertTrue(take.indexOf("val opens = CarPlayClusterArbiter.mayOpenMap(live.generation)") in 0 until
            take.indexOf("DiLink5InstrumentFullSession.take(context, live.generation, readCurrentBootId(), opens)"))
        // Before the session goes live, and what the instrument answers is in the log.
        val started = cast.indexOf("DiLink5InstrumentFullSession.start(context, expectedGeneration, readCurrentBootId(), opens)")
        assertTrue(started in 0 until cast.indexOf("phase = SessionPhase.ACTIVE\n                    return true"))
        assertTrue(cast.contains("InstrumentSizeTrace.answered(live.sizeLooks, "))
        assertTrue(cast.contains("CarPlayClusterArbiter.mayOpenMap(CarPlayClusterArbiter.keepsCluster(target.kind == SessionKind.CUSTOM))"))
        // The start's own word; one that did not go out, or that a phone's map held back, is said while the session runs.
        assertTrue(session.contains("NaviSize.open(context, now = opens)"))
        val watch = method("watchSealion7Panel")
        assertTrue(watch.contains("DiLink5InstrumentFullSession.openOwed(live.generation)"))
        val again = method("openInstrumentAgain")
        assertTrue(again.indexOf("if (!CarPlayClusterArbiter.mayOpenMap(live.generation)) return") in 0 until again.indexOf("opens = true"))
        assertTrue("its answer is in the log too", again.contains("InstrumentSizeTrace.answered(live.sizeLooks, "))
        // The second request of a loss, where the size cannot be read between two looks.
        val second = watch.indexOf("if (mode == DiLink5InstrumentFullSession.FULL && live.instrumentHold.repeats(now)) {")
        assertTrue(second in 0 until watch.indexOf("live.instrumentHold.full("))
        for (line in listOf("Message.SIZE -> ClusterCommContract.displayMode(mode)", "Message.SIZE_STRAIGHT -> displayModeDirect(mode)",
                "Message.MAP_UP -> mapUp()", "Message.MAP_FOCUS -> mapFocus()", "mapUp: () -> Bundle = { presentation(OPEN_FULL) }")) {
            assertTrue(line, session.contains(line))
        }
    }

    @Test
    fun whatTheInstrumentShowsIsHeardOverTheLinkTheRequestsGo() {
        val session = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/DiLink5InstrumentFullSession.kt").readText()
        val send = session.substringAfter("override fun send(mode: Int, opens: Boolean, waitMs: Long): Boolean =").substringBefore("\n\n")
        // Only a Sealion 7 is listened to; asking BYD's service for its reports sends the instrument nothing.
        assertTrue(send, send.contains("if (words() == Words.NONE) null else events"))
        assertTrue("its answer is awaited from here", send.contains("if (it && opens) picture.asked(now())"))
        val receiver = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/ClusterCommReceiver.java").readText()
        val run = receiver.substringAfter("void run(Context context,")
        // Before the messages, so that the answer to them is heard; only from the interface it is known to be.
        assertTrue(run.indexOf("if (events != null && confirmedGeneration == target.generation) subscribe(") in 0 until
            run.indexOf("for (Bundle command : commands)"))
        // BYD's service or our app can restart in a drive, and the subscription with it: looked after while a projection runs.
        val watch = method("watchSealion7Panel")
        assertTrue(watch.contains("if (isLiveSession(live) && at - heardAt >= INSTRUMENT_LISTEN_MS) {"))
        assertTrue(watch.contains("DiLink5InstrumentFullSession.listen(context)"))
        assertTrue(cast.contains("private const val INSTRUMENT_LISTEN_MS = 30_000L"))
        assertTrue(session.contains("fun listen(context: Context) {\n        if (opensMap()) NaviSize.listen(context)"))
        val dispatcher = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/ClusterCommDispatcher.java").readText()
        // The watch does not wait for it: a lost size would go unseen meanwhile.
        assertFalse(dispatcher.substringAfter("static void listen(").substringBefore("\n    }").contains("await"))
        assertTrue(receiver.contains("if (raw == null || raw.isEmpty()) return listens ? new ArrayList<>() : null;"))
        assertTrue("asked again until it is known", run.contains(
            "(instrumentOwner != null || events != null) && confirmedGeneration != target.generation"))
        // New: what was said in between is lost. A start begins with nothing said at all.
        assertTrue(session.substringAfter("ClusterCommContract.RESULT_SUBSCRIBED -> {").substringBefore("logger.info").let {
            it.contains("picture.forget()") && it.contains("size.oweAgain()") })
        assertTrue(session.substringAfter("fun raise(context: Context, current: () -> Boolean): Boolean {").substringBefore("worker.submit")
            .contains("picture.forget()"))
        // As BYD's own software registers for it.
        val contract = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/ClusterCommContract.java").readText()
        for (line in listOf("COMMAND_FROM_INSTRUMENT = 64", "TRANSACTION_REGISTER_CALLBACK = 2", "TRANSACTION_RECEIVE_COMMAND = 1",
                "\"com.ts.lib.cluster.common.IClusterCommCallback\"", "DATA_UI_STATE = 36", "KEY_UI_STATE = \"uiState\"")) {
            assertTrue(line, contract.contains(line))
        }
    }

    @Test
    fun theWheelsReturnButtonIsAlwaysInTheLog() {
        // Everything else the wheel sends stops being logged after 30 events.
        val keys = File(root, "app/src/main/java/com/overdrive/app/byd/dilink5/Dilink5KeySource.java").readText()
        assertTrue(keys.contains("KEY_CLUSTER_RETURN = 13"))
        assertTrue(keys.contains("keyValue == KEY_CLUSTER_RETURN);"))
        assertTrue(keys.contains("if (!always) {"))
    }

    @Test
    fun aPhonesMapKeepsItsFocusFromASessionThatStepsAsideForIt() {
        // The yield takes two looks of the arbiter; the size can leave Full before that.
        for (phone in listOf(2, 3)) {
            assertFalse("$phone", CarPlayClusterArbiter.mayOpenMap(keeps = false) { phone })
            assertTrue("$phone: Custom Layouts keeps the cluster", CarPlayClusterArbiter.mayOpenMap(keeps = true) { phone })
        }
        for (other in listOf(0, 1, null)) assertTrue("$other", CarPlayClusterArbiter.mayOpenMap(keeps = false) { other })
    }

    @Test
    fun aStopHandsOverWhatTheDashLastReadForThePutBack() {
        // An ACC-off reads nothing itself, and a dash the car left at Off would pass for a size the owner picked since.
        // (what the instrument has on a Full is no size)
        assertTrue(method("releaseInstrumentMode").contains(
            "lost = live.instrumentHold.waiting?.mode?.takeIf { it != InstrumentPicture.HIDDEN }"))
        val session = File(root, "app/src/main/java/com/overdrive/app/navmap/cluster/DiLink5InstrumentFullSession.kt").readText()
        assertTrue(session.contains("if (NaviSize.applies()) NaviSize.close(context, lost, phoneMap = carPlayHoldsCluster)"))
        assertTrue(session.contains("worker.execute { size.putBack(lost, phoneMap) { !wanted } }"))
        // At the next ACC-on there is no session to ask whether a phone's map has the cluster.
        assertTrue(session.contains("if (NaviSize.applies()) NaviSize.close(context, phoneMap = !CarPlayClusterArbiter.mayOpenMap(keeps = false))"))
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
