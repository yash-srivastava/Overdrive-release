package com.overdrive.app.navmap.cluster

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
        var saved: Int? = null
        var savable = true
        val sent = mutableListOf<Pair<Long, Int>>()
        private val due = mutableListOf<Pair<Long, Int>>()
        val size = InstrumentNaviSize(this) { lines += it }

        val asked get() = sent.map { it.second }

        override fun readMode(): Int = (unread.removeFirstOrNull() ?: mode).also { reads++ }
        override fun send(mode: Int): Boolean {
            if (!delivers) return false
            sent += at to mode
            if (follows(mode)) due += (at + followMs) to mode
            return true
        }
        override fun readSaved() = saved
        override fun writeSaved(mode: Int?): Boolean = savable.also { if (it) saved = mode }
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
            assertEquals(own, car.saved)
            assertEquals(4, car.mode)
        }
    }

    @Test
    fun aSizeThatCannotBeKeptForLaterIsNotChanged() {
        val car = Car(1).apply { savable = false }
        assertEquals(Raised.FAILED, car.size.raise { true })
        assertEquals(emptyList<Int>(), car.asked)
    }

    @Test
    fun aStartTheCarDoesNotFollowIsAskedForAndGoesOn() {
        val car = Car(1).apply { follows = { false } }
        val from = car.at
        assertEquals(Raised.ASKED, car.size.raise { true })
        assertEquals(listOf(4, 4, 4), car.asked)
        assertTrue("${car.at - from} ms", car.at - from <= 6_000L)
        // The size from before the projection is still the one to put back.
        assertEquals(1, car.saved)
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
        // Full was the owner's own size: nothing to put back.
        assertNull(car.saved)
    }

    @Test
    fun theStepKeepsTheSizeAnEarlierDriveSaved() {
        val car = Car(4).apply { saved = 3 }
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(3, car.saved)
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
        assertNull(car.saved)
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
        assertEquals(2, car.saved)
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
            override fun send(mode: Int): Boolean = if (first) { first = false; car.mode = 3; true } else car.send(mode)
        }
        assertEquals(Raised.FULL, InstrumentNaviSize(moved) { lines += it }.raise { true })
        assertEquals(1, car.saved)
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
        val car = Car(1).apply { saved = 3 }
        assertTrue(car.size.take())
        assertEquals(listOf(4), car.asked)
        assertEquals(3, car.saved)
        assertFalse(Car(1).apply { delivers = false }.size.take())
        assertFalse(Car(1).apply { accOff = true }.size.take())
    }

    @Test
    fun theSizeFromBeforeGoesBackOnceAndIsForgotten() {
        val car = Car(4).apply { saved = 2 }
        car.size.putBack { true }
        assertEquals(listOf(2), car.asked)
        assertEquals(2, car.mode)
        assertNull(car.saved)
        car.size.putBack { true }
        assertEquals(listOf(2), car.asked)
    }

    @Test
    fun aSizePickedSinceIsLeftAlone() {
        val car = Car(3).apply { saved = 1 }
        car.size.putBack { true }
        assertEquals(emptyList<Int>(), car.asked)
        assertNull(car.saved)
        // Nothing saved, or an unreadable setting: nothing is touched.
        val none = Car(4)
        none.size.putBack { true }
        assertEquals(emptyList<Int>(), none.asked)
        val blind = Car(-1).apply { saved = 1 }
        blind.size.putBack { true }
        assertEquals(1, blind.saved)
    }

    @Test
    fun aPutBackWaitsForARequestStillOnItsWay() {
        // Custom Layouts turned off right after a take: the car has not followed yet, and would land on Full afterwards.
        val car = Car(1, followMs = 900L).apply { saved = 1 }
        assertTrue(car.size.take())
        car.size.putBack { true }
        assertEquals(listOf(4, 1), car.asked)
        assertEquals(1, car.mode)
        assertNull(car.saved)
    }

    @Test
    fun aNewStartStopsAPutBackAndKeepsWhatItWouldHavePutBack() {
        val car = Car(4).apply { saved = 1; follows = { false } }
        var looks = 0
        car.size.putBack { looks++ < 3 }
        assertEquals(1, car.saved)
        assertTrue(car.at < 13_000L)
        // One that never began leaves the hand-over's instrument as it is.
        val idle = Car(4).apply { saved = 1 }
        idle.size.putBack { false }
        assertEquals(emptyList<Int>(), idle.asked)
        assertEquals(1, idle.saved)
        val moved = Car(3).apply { saved = 1 }
        moved.size.putBack { false }
        assertEquals(1, moved.saved)
    }

    @Test
    fun accOffStopsAPutBackForTheNextAccOn() {
        val car = Car(4).apply { saved = 1; accOff = true }
        car.size.putBack { true }
        assertEquals(emptyList<Int>(), car.asked)
        assertEquals(1, car.saved)
        assertEquals("no shell read as the car goes to sleep", 0, car.reads)
    }

    @Test
    fun aPutBackAndTheStartBehindItLeaveTheInstrumentTimeForBoth() {
        // ACC-on with Custom Layouts on (log F39WD8AC, 16:09): 4.7 s before, one second apart now.
        val car = Car(4).apply { saved = 1 }
        val from = car.at
        car.size.putBack { true }
        assertEquals(Raised.FULL, car.size.raise { true })
        assertEquals(listOf(1, 4), car.asked)
        assertTrue(car.sent[1].first - car.sent[0].first >= 1_000L)
        assertTrue("${car.at - from} ms", car.at - from <= 3_000L)
        assertEquals(1, car.saved)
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
    }
}
