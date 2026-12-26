package com.overdrive.app.navmap.cluster

import com.overdrive.app.navmap.cluster.InstrumentNaviSize.Kept
import com.overdrive.app.navmap.cluster.InstrumentNaviSize.Raised
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unmeasured HDMI builds (log F39WD8AC): the instrument's size through BYD's own request. A projection that is on takes
 * the cluster in any gear (owner, 2026-12-22), so nothing here can ask for one: [InstrumentNaviSize.Io] has no gear.
 */
class InstrumentNaviSizeTest {
    private val lines = mutableListOf<String>()

    /** The car: the setting, which follows a request [followMs] after it went out ([follows]), on a clock only [sleep] moves. */
    private inner class Car(var mode: Int, var followMs: Long = 200L) : InstrumentNaviSize.Io {
        var at = 10_000L
        var accOff = false
        var follows: (Int) -> Boolean = { true }
        var delivers = true
        /** What the next reads answer instead of the setting. */
        val unread = ArrayDeque<Int>()
        var reads = 0
        var saved: Kept? = null
        var savable = true
        val sent = mutableListOf<Pair<Long, Int>>()
        val opens = mutableListOf<Boolean>()
        val waits = mutableListOf<Long>()
        private val due = mutableListOf<Pair<Long, Int>>()
        val size = InstrumentNaviSize(this) { lines += it }

        val asked get() = sent.map { it.second }
        val own get() = saved?.own

        override var opensAfterSize = false
        override fun readMode(): Int = (unread.removeFirstOrNull() ?: mode).also { reads++ }
        override fun send(mode: Int, opens: Boolean, waitMs: Long): Boolean {
            waits += waitMs
            if (!delivers) return false
            sent += at to mode
            this.opens += opens
            if (follows(mode)) due += (at + followMs) to mode
            return true
        }
        override fun readSaved() = saved
        override fun writeSaved(kept: Kept?): Boolean = savable.also { if (it) saved = kept }
        override fun accOff() = accOff
        override fun now() = at
        override fun sleep(ms: Long): Boolean {
            at += ms
            due.filter { it.first <= at }.forEach { mode = it.second }
            due.removeAll { it.first <= at }
            return true
        }
    }

    @Test
    fun anySmallerSizeIsKeptForLaterAndRaisedToFull() {
        for (own in 1..3) {
            val car = Car(own)
            assertEquals(Raised.FULL, car.size.raise { true })
            assertEquals(listOf(4), car.asked)
            assertEquals(own, car.own)
            assertEquals(4, car.mode)
        }
    }

    @Test
    fun aSizeThatCannotBeKeptForLaterIsNotChanged() {
        for (before in listOf(1, 4)) {
            val car = Car(before).apply { savable = false }
            assertEquals(Raised.FAILED, car.size.raise { true })
            assertEquals(emptyList<Int>(), car.asked)
        }
    }

    @Test
    fun aStartTheCarDoesNotFollowIsAskedForAndGoesOn() {
        val car = Car(1).apply { follows = { false } }
        val from = car.at
        assertEquals(Raised.ASKED, car.size.raise { true })
        assertEquals(listOf(4, 4, 4), car.asked)
        assertTrue("${car.at - from} ms", car.at - from <= 6_000L)
        // The size from before the projection is still the one to put back.
        assertEquals(1, car.own)
    }

    @Test
    fun aStartWhoseRequestNeverLeavesFailsAfterTheAppHadTimeToComeUp() {
        // ACC-on: the app that sends the request can take several seconds to start.
        val late = Car(1).apply { delivers = false }
        val from = late.at
        val slow = object : InstrumentNaviSize.Io by late {
            override fun sleep(ms: Long): Boolean = late.sleep(ms).also { if (late.at - from >= 12_000L) late.delivers = true }
        }
        assertEquals(Raised.FULL, InstrumentNaviSize(slow) { lines += it }.raise { true })
        val never = Car(1).apply { delivers = false }
        assertEquals(Raised.FAILED, never.size.raise { true })
        assertTrue(never.at - from >= 30_000L)
    }

    @Test
    fun fullTheDashAlreadyReadsIsSteppedThroughOffBecauseTheCarPassesOnlyAChange() {
        val car = Car(4)
        val from = car.at
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(listOf(1, 4), car.asked)
        assertTrue("both sizes must reach the instrument", car.sent[1].first - car.sent[0].first >= 1_000L)
        assertTrue("${car.at - from} ms", car.at - from <= 3_000L)
        // Full was the owner's own size: it is there already when the projection ends.
        assertEquals(Kept(4), car.saved)
        car.size.putBack { true }
        assertEquals(listOf(1, 4), car.asked)
        assertNull(car.saved)
    }

    @Test
    fun theStepKeepsTheSizeAnEarlierDriveSaved() {
        // Left at Full, or at Off with the last request for Full still answered after the car was switched off.
        for (left in listOf(4, 1)) {
            val car = Car(4).apply { saved = Kept(3, left) }
            assertEquals(Raised.FULL, car.size.raise { true })
            assertEquals(Kept(3), car.saved)
        }
    }

    @Test
    fun aHandOverAtFullIsSteppedTooBecauseTheNextWindowIsNew() {
        // The owner's own size is Full, so nothing was put back between the two sessions.
        val car = Car(4)
        car.size.raise { true }
        car.size.putBack { true }
        car.sent.clear()
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(listOf(1, 4), car.asked)
        assertEquals(Kept(4), car.saved)
    }

    @Test
    fun aStartAtFullStandsWhenTheStepCannotBeSent() {
        val car = Car(4).apply { delivers = false }
        assertEquals(Raised.FULL, car.size.raise { true })
        // A car that ignores the step to Off still reads Full.
        val deaf = Car(4).apply { follows = { false } }
        assertEquals(Raised.FULL, deaf.size.raise { true })
    }

    @Test
    fun anUnreadableSettingIsReadAgainBeforeAnythingIsSent() {
        val car = Car(2).apply { unread += listOf(-1, -1) }
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(2, car.own)
        val blind = Car(-1)
        assertEquals(Raised.FAILED, blind.size.raise { true })
        assertEquals(emptyList<Int>(), blind.asked)
        assertNull(blind.saved)
    }

    @Test
    fun aSizeTheCarMovesToOnTheWayIsAskedForFullToo() {
        // Off to Small instead of Full: whatever it reads, Full is what the projection needs.
        val car = Car(1)
        var first = true
        val moved = object : InstrumentNaviSize.Io by car {
            override fun send(mode: Int, opens: Boolean, waitMs: Long): Boolean =
                if (first) { first = false; car.mode = 3; true } else car.send(mode, opens, waitMs)
        }
        assertEquals(Raised.FULL, InstrumentNaviSize(moved) { lines += it }.raise { true })
        assertEquals(1, car.own)
    }

    @Test
    fun aSupersededStartOrAKnownAccOffSendsNothing() {
        val superseded = Car(1)
        assertEquals(Raised.FAILED, superseded.size.raise { false })
        assertEquals(emptyList<Int>(), superseded.asked)
        assertNull(superseded.saved)
        val off = Car(1).apply { accOff = true }
        assertEquals(Raised.FAILED, off.size.raise { true })
        assertEquals(emptyList<Int>(), off.asked)
    }

    @Test
    fun aTakeIsOneRequestForFullAndKeepsTheSizeToPutBack() {
        val car = Car(1).apply { saved = Kept(3) }
        assertTrue(car.size.take())
        assertEquals(listOf(4), car.asked)
        assertEquals(Kept(3), car.saved)
        assertFalse(Car(1).apply { delivers = false }.size.take())
        assertFalse(Car(1).apply { accOff = true }.size.take())
    }

    @Test
    fun onlyATakeCanSayThatAMapIsOpen() {
        // The raise comes before the window is up, and the size that goes back is no map's.
        val car = Car(1)
        car.size.raise { true }
        assertTrue(car.size.take(opens = true))
        assertTrue(car.size.take(opens = false))
        car.size.putBack { true }
        assertEquals(listOf(4, 4, 4, 1), car.asked)
        assertEquals(listOf(false, true, false, false), car.opens)
        // A running projection's request holds up a stop while it waits for the app.
        assertEquals(listOf(4_000L, 1_500L, 1_500L, 4_000L), car.waits)
    }

    @Test
    fun whereOnlyBydsOwnWordsGoOutTheMapOpensOnceTheSizeIsThere() {
        // The April cluster service passes a size on by way of its setting, and what a map shows at once: sent together, the
        // instrument would hear of the map first, while it is still closed.
        val car = Car(1).apply { opensAfterSize = true; saved = Kept(1) }
        assertTrue(car.size.take(opens = true))
        assertEquals(listOf(4 to false, 4 to true), car.asked zip car.opens)
        val (size, map) = car.sent.map { it.first }
        assertTrue("${map - size} ms", map - size in 300L..600L)
        assertFalse(car.size.openOwed)
        assertEquals(Kept(1, opened = true), car.saved)
        // Already there, as at every start.
        val ready = Car(4).apply { opensAfterSize = true; saved = Kept(1) }
        assertTrue(ready.size.open(now = true))
        assertEquals(listOf(false, true), ready.opens)
        // The size alone is one request, and a restart or the owner's size say nothing of a map.
        ready.opens.clear()
        ready.size.take()
        ready.size.putBack { true }
        assertEquals(listOf(false, false), ready.opens)
    }

    @Test
    fun aMapIsNotSaidToBeOpenWhereTheSizeDidNotCome() {
        val refuses = Car(1).apply { opensAfterSize = true; saved = Kept(1); follows = { false } }
        val from = refuses.at
        assertTrue("the size was asked for", refuses.size.take(opens = true))
        assertTrue("${refuses.at - from} ms", refuses.at - from <= 800L)
        assertEquals(listOf(false), refuses.opens)
        assertTrue("so it is still to be said", refuses.size.openOwed)
        assertEquals(Kept(1), refuses.saved)
        val silent = Car(1).apply { opensAfterSize = true; delivers = false }
        assertFalse(silent.size.take(opens = true))
        // Switched off meanwhile.
        val off = Car(4).apply { opensAfterSize = true; accOff = true }
        assertFalse(off.size.take(opens = true))
        assertEquals(emptyList<Boolean>(), off.opens)
    }

    @Test
    fun anOwnerAtFullGetsItBackThroughOffOnceAMapWasOpened() {
        // The instrument still takes our map for open: its picture would stay, empty. The size that changes ends that, and the
        // car's own navigation says again what it shows.
        val car = Car(4)
        assertEquals(Raised.FULL, car.size.raise { true })
        car.size.take(opens = true)
        car.sent.clear()
        car.size.putBack { true }
        assertEquals(listOf(1, 4), car.asked)
        assertEquals(4, car.mode)
        assertNull(car.saved)
        // A phone's map has the cluster: the step would take it from that map.
        val phone = Car(4)
        phone.size.raise { true }
        phone.size.take(opens = true)
        phone.sent.clear()
        phone.size.putBack(phoneMap = true) { true }
        assertEquals(emptyList<Int>(), phone.asked)
        assertNull(phone.saved)
        // Nothing was opened: nothing to end.
        val plain = Car(4)
        plain.size.raise { true }
        plain.sent.clear()
        plain.size.putBack { true }
        assertEquals(emptyList<Int>(), plain.asked)
    }

    @Test
    fun aFullTheCarDoesNotTakeBackAfterTheStepIsStillOwed() {
        for (restarted in listOf(false, true)) {
            val car = Car(4)
            car.size.raise { true }
            car.size.take(opens = true)
            car.follows = { it != 4 }
            car.size.putBack { true }
            assertEquals(1, car.mode)
            assertEquals("restarted $restarted", 4, car.own)
            // The next ACC-on.
            car.follows = { true }
            (if (restarted) InstrumentNaviSize(car) { lines += it } else car.size).putBack { true }
            assertEquals("restarted $restarted", 4, car.mode)
            assertNull(car.saved)
        }
        // A car that ignores the step reads Full all along: nothing is owed.
        val deaf = Car(4)
        deaf.size.raise { true }
        deaf.size.take(opens = true)
        deaf.follows = { false }
        deaf.size.putBack { true }
        assertEquals(4, deaf.mode)
        assertNull(deaf.saved)
    }

    @Test
    fun aRestartStillEndsTheMapThatWasOpened() {
        for (opens in listOf(false, true)) {
            val car = Car(4)
            car.size.raise { true }
            repeat(3) { car.size.take(opens) }
            assertEquals(Kept(4, opened = opens), car.saved)
            car.sent.clear()
            // The process died with the projection running: the next one knows only what was saved.
            InstrumentNaviSize(car) { lines += it }.putBack { true }
            assertEquals("opens $opens", if (opens) listOf(1, 4) else emptyList(), car.asked)
            assertEquals(4, car.mode)
            assertNull(car.saved)
        }
    }

    @Test
    fun theSizeRaisedAgainUnderARunningProjectionIsStillTheOwnersToGetBack() {
        // The dash can leave Full between the look that asked for this and its own reading: the wheel's button, not a choice.
        for (own in 1..4) for (reads in listOf(4, 1)) {
            val car = Car(own)
            car.size.raise { true }
            car.size.take(opens = true)
            car.mode = reads
            assertEquals(Raised.FULL, car.size.raise { true })
            car.size.take(opens = true)
            assertEquals("own $own, reads $reads", own, car.own)
            car.size.putBack { true }
            assertEquals("own $own, reads $reads", own, car.mode)
        }
        // After the projection it is the owner's choice.
        val picked = Car(2)
        picked.size.raise { true }
        picked.size.putBack { true }
        picked.mode = 3
        picked.size.raise { true }
        assertEquals(3, picked.own)
    }

    @Test
    fun aMapIsEndedOnceByASizeThatChanges() {
        // The next projection's own step already ended the last one's map, and this one never opened its own.
        val car = Car(4)
        car.size.raise { true }
        car.size.take(opens = true)
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(Kept(4), car.saved)
        car.sent.clear()
        car.size.putBack { true }
        assertEquals(emptyList<Int>(), car.asked)
        // Stopped before that step went out: the last one's map is still open.
        val stopped = Car(4)
        stopped.size.raise { true }
        stopped.size.take(opens = true)
        stopped.delivers = false
        var looks = 0
        assertEquals(Raised.FAILED, stopped.size.raise { looks++ < 3 })
        stopped.delivers = true
        stopped.sent.clear()
        stopped.size.putBack { true }
        assertEquals(listOf(1, 4), stopped.asked)
        assertNull(stopped.saved)
    }

    @Test
    fun theWordThatAMapIsOpenIsOwedUntilItWentOut() {
        val car = Car(1)
        assertFalse("before a projection", car.size.openOwed)
        car.size.raise { true }
        assertTrue(car.size.open(now = true))
        assertFalse(car.size.openOwed)
        assertEquals(listOf(false, true), car.opens)
        // A phone's map has the cluster at the start, or the app did not answer: the running projection says so later.
        for (phoneMap in listOf(true, false)) {
            val later = Car(1)
            later.size.raise { true }
            later.delivers = phoneMap
            later.opens.clear()
            assertFalse(later.size.open(now = !phoneMap))
            assertEquals(emptyList<Boolean>(), later.opens)
            assertTrue(later.size.openOwed)
            later.delivers = true
            later.size.take(opens = false)
            assertTrue("a size alone does not say it", later.size.openOwed)
            later.size.take(opens = true)
            assertFalse(later.size.openOwed)
            assertEquals(Kept(1, opened = true), later.saved)
            // Whoever lost the link to the instrument cannot know what became of it.
            later.size.oweAgain()
            assertTrue(later.size.openOwed)
        }
    }

    @Test
    fun aStepBackThroughOffThatIsCutShortStillKnowsTheOwnersSize() {
        for (startsAgain in listOf(false, true)) {
            val car = Car(4)
            car.size.raise { true }
            car.size.take(opens = true)
            car.size.putBack { car.mode != 1 }
            assertEquals(1, car.mode)
            assertEquals(4, car.own)
            val next = InstrumentNaviSize(car) { lines += it }
            if (startsAgain) assertEquals(Raised.FULL, next.raise { true })
            next.putBack { true }
            assertEquals("starts again $startsAgain", 4, car.mode)
            assertNull(car.saved)
        }
    }

    @Test
    fun theSizeFromBeforeGoesBackOnceAndIsForgotten() {
        val car = Car(4).apply { saved = Kept(2) }
        car.size.putBack { true }
        assertEquals(listOf(2), car.asked)
        assertEquals(2, car.mode)
        assertNull(car.saved)
        car.size.putBack { true }
        assertEquals(listOf(2), car.asked)
    }

    @Test
    fun aSizePickedSinceIsLeftAlone() {
        val car = Car(3).apply { saved = Kept(1) }
        car.size.putBack { true }
        assertEquals(emptyList<Int>(), car.asked)
        assertNull(car.saved)
        // Nothing saved, or an unreadable setting: nothing is touched.
        val none = Car(4)
        none.size.putBack { true }
        assertEquals(emptyList<Int>(), none.asked)
        val blind = Car(-1).apply { saved = Kept(1) }
        blind.size.putBack { true }
        assertEquals(1, blind.own)
    }

    @Test
    fun aPutBackWaitsForARequestStillOnItsWay() {
        // Custom Layouts turned off right after a take: the car has not followed yet, and would land on Full afterwards.
        val car = Car(1, followMs = 900L).apply { saved = Kept(1) }
        assertTrue(car.size.take())
        car.size.putBack { true }
        assertEquals(listOf(4, 1), car.asked)
        assertEquals(1, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun aStartStoppedInsideItsStepPutsTheOwnersFullBack() {
        // Custom Layouts turned off, or another cast, in the second between Off and Full: Off just asked for, Off read
        // back, Full just asked for.
        val stops = listOf<(Car) -> Boolean>({ it.asked == listOf(1) }, { it.mode == 1 }, { it.asked == listOf(1, 4) })
        for ((n, stop) in stops.withIndex()) {
            val car = Car(4, followMs = 900L)
            assertEquals("stop $n", Raised.FAILED, car.size.raise { !stop(car) })
            car.size.putBack { true }
            car.sleep(5_000L)
            assertEquals("stop $n", 4, car.mode)
            // The next start still knows Full as the owner's.
            car.size.raise { true }
            car.size.putBack { true }
            assertEquals("stop $n", 4, car.mode)
        }
    }

    @Test
    fun aStartStoppedInsideItsStepStillOwesAnEarlierDrivesSize() {
        val car = Car(4).apply { saved = Kept(3) }
        car.size.raise { car.mode != 1 }
        car.size.putBack { true }
        assertEquals(3, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun aRestartInsideTheStepStillKnowsTheOwnersSize() {
        for (startsAgain in listOf(false, true)) {
            val car = Car(4)
            car.size.raise { car.mode != 1 }
            // The process died there: the next one knows only what was saved.
            val next = InstrumentNaviSize(car) { lines += it }
            if (startsAgain) assertEquals(Raised.FULL, next.raise { true })
            next.putBack { true }
            assertEquals("starts again $startsAgain", 4, car.mode)
            assertNull(car.saved)
        }
    }

    @Test
    fun aDashTheCarTookOffFullStillGetsTheOwnersSizeBack() {
        // Log F39WD8AC: Full to Off in D, and Full refused after that. Nobody picked that Off.
        val car = Car(2)
        car.size.raise { true }
        car.mode = 1
        car.follows = { it != 4 }
        car.size.take()
        car.size.putBack { true }
        assertEquals(2, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun accOffWhileTheDashIsNotAtFullPutsTheOwnersSizeBackAtTheNextAccOn() {
        // Parked and switched off in the second before the car took Full back in P.
        for (restarted in listOf(false, true)) {
            val car = Car(2)
            car.size.raise { true }
            car.mode = 1
            car.accOff = true
            car.reads = 0
            car.size.putBack(lost = 1) { true }
            assertEquals("no shell read as the car goes to sleep", 0, car.reads)
            car.accOff = false
            val next = if (restarted) InstrumentNaviSize(car) { lines += it } else car.size
            next.putBack { true }
            assertEquals("restarted $restarted", 2, car.mode)
            assertNull(car.saved)
        }
    }

    @Test
    fun aHandOverWhileTheDashIsNotAtFullKeepsTheOwnersSize() {
        val car = Car(2)
        car.size.raise { true }
        car.mode = 1
        // The next projection is already starting, so nothing is put back in between.
        car.size.putBack(lost = 1) { false }
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(Kept(2), car.saved)
        car.size.putBack { true }
        assertEquals(2, car.mode)
    }

    @Test
    fun aSizePickedAfterTheProjectionIsTheOwnersNow() {
        // An ACC-off at Full, or with the dash at Off; Small is picked before the put-back or the next start runs.
        for (lost in listOf(null, 1)) for (startsAgain in listOf(false, true)) {
            val car = Car(2)
            car.size.raise { true }
            lost?.let { car.mode = it }
            car.accOff = true
            car.size.putBack(lost) { true }
            car.accOff = false
            car.mode = 3
            car.sent.clear()
            if (startsAgain) car.size.raise { true }
            car.size.putBack { true }
            assertEquals("lost $lost, starts again $startsAgain", if (startsAgain) listOf(4, 3) else emptyList(), car.asked)
            assertEquals(3, car.mode)
            assertNull(car.saved)
        }
    }

    @Test
    fun offPickedAfterARestartIsNotTakenForTheStepsOff() {
        // The process died with the projection at Full; the start before it had stepped through Off.
        val car = Car(4)
        car.size.raise { true }
        car.mode = 1
        car.sent.clear()
        InstrumentNaviSize(car) { lines += it }.putBack { true }
        assertEquals(emptyList<Int>(), car.asked)
        assertEquals(1, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun whatTheDashReadsAtTheEndIsKeptWhenTheCarRefusesTheSizeForNow() {
        // Turned off in D, where the car takes no size: the next ACC-on puts it back, whoever turned the dash to Off.
        val car = Car(2)
        car.size.raise { true }
        car.mode = 1
        car.follows = { false }
        car.size.putBack { true }
        assertEquals(Kept(2, left = 1), car.saved)
        car.follows = { true }
        InstrumentNaviSize(car) { lines += it }.putBack { true }
        assertEquals(2, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun aSizePickedWhileTheOwnersGoesBackStays() {
        val car = Car(4).apply { saved = Kept(2) }
        val picked = object : InstrumentNaviSize.Io by car {
            override fun send(mode: Int, opens: Boolean, waitMs: Long): Boolean =
                true.also { car.sent += car.at to mode; car.mode = 3 }
        }
        InstrumentNaviSize(picked) { lines += it }.putBack { true }
        assertEquals(listOf(2), car.asked)
        assertEquals(3, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun aChangeSeenOnTheWayGetsItsSecondToo() {
        // The dash leaves Full by itself just as the start looks at it: no step is needed, but the instrument needs its time.
        val car = Car(2).apply { unread += 4 }
        val from = car.at
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(listOf(4), car.asked)
        assertTrue("${car.sent[0].first - from} ms", car.sent[0].first - from >= 1_000L)
    }

    @Test
    fun theSizeToPutBackIsSavedAsOlderBuildsReadIt() {
        for (own in 1..3) assertEquals("$own", Kept(own).encode())
        // (they read the first two numbers and pass over a third)
        assertEquals(listOf("3:1", "3:4:1", "3:1:1"), listOf(Kept(3, 1), Kept(3, opened = true), Kept(3, 1, opened = true)).map { it.encode() })
        for (own in 1..4) for (left in 1..4) for (opened in listOf(false, true)) {
            assertEquals(Kept(own, left, opened), Kept.decode(Kept(own, left, opened).encode()))
        }
        for (bad in listOf(null, "", "0", "5", "x", "2:", "2:x", "2:7", ":1")) assertNull("$bad", Kept.decode(bad))
    }

    @Test
    fun aPutBackRightAfterATakeLeavesTheInstrumentTimeForBoth() {
        val car = Car(2)
        car.size.raise { true }
        car.sleep(60_000L)
        car.mode = 1
        car.size.take()
        car.size.putBack { true }
        assertEquals(2, car.mode)
        val (take, back) = car.sent.takeLast(2)
        assertEquals(listOf(4, 2), listOf(take.second, back.second))
        assertTrue("${back.first - take.first} ms", back.first - take.first >= 1_000L)
    }

    @Test
    fun aNewStartStopsAPutBackAndKeepsWhatItWouldHavePutBack() {
        val car = Car(4).apply { saved = Kept(1); follows = { false } }
        var looks = 0
        car.size.putBack { looks++ < 3 }
        assertEquals(1, car.own)
        assertTrue(car.at < 13_000L)
        // One that never began leaves the hand-over's instrument as it is.
        val idle = Car(4).apply { saved = Kept(1) }
        idle.size.putBack { false }
        assertEquals(emptyList<Int>(), idle.asked)
        assertEquals(1, idle.own)
        val moved = Car(3).apply { saved = Kept(1) }
        moved.size.putBack { false }
        assertEquals(1, moved.own)
    }

    @Test
    fun accOffStopsAPutBackForTheNextAccOn() {
        val car = Car(4).apply { saved = Kept(1); accOff = true }
        car.size.putBack { true }
        assertEquals(emptyList<Int>(), car.asked)
        assertEquals(1, car.own)
        assertEquals("no shell read as the car goes to sleep", 0, car.reads)
    }

    @Test
    fun aPutBackAndTheStartBehindItLeaveTheInstrumentTimeForBoth() {
        // ACC-on with Custom Layouts on (log F39WD8AC, 16:09): 4.7 s before, one second apart now.
        val car = Car(4).apply { saved = Kept(1) }
        val from = car.at
        car.size.putBack { true }
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(listOf(1, 4), car.asked)
        assertTrue(car.sent[1].first - car.sent[0].first >= 1_000L)
        assertTrue("${car.at - from} ms", car.at - from <= 3_000L)
        assertEquals(1, car.own)
    }

    @Test
    fun anInterruptedStartEndsAtOnce() {
        val car = Car(1).apply { follows = { false } }
        val interrupted = object : InstrumentNaviSize.Io by car {
            override fun sleep(ms: Long) = false
        }
        assertEquals(Raised.FAILED, InstrumentNaviSize(interrupted) { lines += it }.raise { true })
        assertEquals(1, car.sent.size)
    }

    @Test
    fun whatItAskedForAndReadIsLoggedInNumbers() {
        Car(1).size.raise { true }
        assertEquals(listOf("Instrument navigation size reads 4 after 1 request(s) for 4"), lines)
        lines.clear()
        Car(1).apply { follows = { false } }.size.raise { true }
        assertEquals(listOf("Instrument navigation size reads 1 after 3 request(s) for 4; the projection goes on and asks again"), lines)
        // The owner's own Full, put back after a stopped start: no projection goes on there.
        val car = Car(4)
        car.size.raise { car.mode != 1 }
        car.follows = { false }
        lines.clear()
        car.size.putBack { true }
        assertEquals(listOf("Instrument navigation size reads 1 after 3 request(s) for 4"), lines)
    }
}
