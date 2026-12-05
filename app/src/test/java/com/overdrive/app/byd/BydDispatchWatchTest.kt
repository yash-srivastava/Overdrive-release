package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.function.LongSupplier

class BydDispatchWatchTest {
    private var now = 0L
    private val logs = ArrayList<String>()
    private val told = ArrayList<Long>()
    private var dropsAllowed = true
    private var resolved = true
    private var resolves = 0
    private val queue = FakeQueue()
    private val watch = BydDispatchWatch(
        resolve = {
            resolves++
            if (resolved) queue else null
        },
        clock = LongSupplier { now },
        log = logs::add,
        dropAllowed = { dropsAllowed },
    ).apply { addListener { told += it } }

    /** The SDK's queue: probes wait until the main thread gets to them ([deliver]). */
    private inner class FakeQueue(private val thread: String = "BydEvents") : BydDispatchWatch.Queue {
        val pending = ArrayList<Runnable>()
        var dropped = 0

        override fun describe() = thread

        override fun post(probe: Runnable): Boolean {
            pending += probe
            return true
        }

        override fun dropAll() {
            dropped++
            pending.clear()
        }

        fun deliver(atMs: Long) {
            now = atMs
            val due = pending.toList()
            pending.clear()
            due.forEach(Runnable::run)
        }
    }

    private fun tickAt(t: Long) {
        now = t
        watch.tick()
    }

    @Test
    fun aQueueThatKeepsUpIsMeasuredAndNeverDropped() {
        for (s in 0L until 120L) {
            tickAt(s * 1_000)
            queue.deliver(s * 1_000 + 20)
        }
        assertEquals(20L, watch.delayMs)
        assertEquals(0, queue.dropped)
        assertTrue(told.isEmpty())
        // A quiet minute logs nothing: only the start line.
        assertEquals(listOf("Watching the BYD SDK's event queue on BydEvents: events later than 3 s are dropped"), logs)
    }

    @Test
    fun aProbeStillWaitingAfterThreeSecondsDropsTheQueueOnceAndTellsTheListeners() {
        tickAt(0)
        assertEquals(1, queue.pending.size)
        val stuck = queue.pending.single()
        tickAt(1_000)
        tickAt(2_000)
        assertEquals(0, queue.dropped)
        // The main thread is still 3 s behind the probe: every queued SDK event goes, and the listeners are told.
        tickAt(3_000)
        assertEquals(1, queue.dropped)
        assertEquals(listOf(3_000L), told)
        assertEquals(1, watch.drops)
        assertEquals(1, logs.count { it.startsWith("BYD SDK events were 3.0 s behind: dropped every queued SDK event (drop 1)") })
        // A fresh probe goes out at once, and one from before the drop that still runs changes nothing.
        assertEquals(1, queue.pending.size)
        stuck.run()
        queue.deliver(3_010)
        assertEquals(10L, watch.delayMs)
        tickAt(4_000)
        queue.deliver(4_005)
        assertEquals(1, queue.dropped)
    }

    @Test
    fun aMinuteWithALateProbeOrADropIsLoggedAndAQuietOneIsNot() {
        tickAt(0)
        queue.deliver(700)
        for (s in 1L..60L) {
            tickAt(s * 1_000)
            queue.deliver(s * 1_000 + 10)
        }
        assertEquals(1, logs.count { it.startsWith("BYD SDK events up to 700 ms late in the last 60 s: 1 of ") })
        for (s in 61L..121L) {
            tickAt(s * 1_000)
            queue.deliver(s * 1_000 + 10)
        }
        assertEquals(1, logs.count { it.startsWith("BYD SDK events up to") })
    }

    @Test
    fun withDropsSwitchedOffTheWatchOnlyMeasures() {
        dropsAllowed = false
        for (s in 0L..61L) tickAt(s * 1_000)
        assertEquals(0, queue.dropped)
        assertTrue(told.isEmpty())
        // The probe waits all along; the minute's line shows how far behind the queue is.
        assertEquals(61_000L, watch.delayMs)
        assertTrue(logs.any { it.startsWith("BYD SDK events up to 60000 ms late in the last 60 s") })
    }

    @Test
    fun theQueueIsLookedForEveryTickForTwoMinutesThenEveryMinute() {
        resolved = false
        for (s in 0L until 120L) tickAt(s * 1_000)
        assertEquals(120, resolves)
        assertEquals(listOf("BYD SDK event queue not found yet; looking again every minute"), logs)
        for (s in 120L until 179L) tickAt(s * 1_000)
        assertEquals(120, resolves)
        resolved = true
        tickAt(179_000)
        assertEquals(121, resolves)
        assertEquals(1, queue.pending.size)
        assertEquals("Watching the BYD SDK's event queue on BydEvents: events later than 3 s are dropped", logs.last())
    }

    @Test
    fun aHandlerThatMovesToAnotherThreadIsFollowedWithinAMinute() {
        val moved = FakeQueue("main")
        var current: BydDispatchWatch.Queue = moved
        val follower = BydDispatchWatch(resolve = { current }, clock = LongSupplier { now }, log = logs::add)
        now = 0
        follower.tick()
        assertEquals(1, moved.pending.size)
        // The SDK's Handler is moved to BydEvents: the next minute's look finds it, and the probes go there.
        current = queue
        for (s in 1L..59L) {
            now = s * 1_000
            follower.tick()
        }
        assertTrue(queue.pending.isEmpty())
        now = 60_000
        follower.tick()
        assertEquals("Watching the BYD SDK's event queue on BydEvents now (it was on main)", logs.last { it.startsWith("Watching") })
        assertEquals(1, queue.pending.size)
        queue.deliver(60_010)
        assertEquals(10L, follower.delayMs)
        // The probe left behind on the old queue changes nothing when it finally runs.
        assertEquals(1, moved.pending.size)
        moved.deliver(61_000)
        assertEquals(10L, follower.delayMs)
        assertEquals(0, queue.dropped)
    }

    @Test
    fun theMainThreadWatchNamesItsSubjectAndOnlyMeasures() {
        val mainQueue = FakeQueue("main")
        val mainWatch = BydDispatchWatch(resolve = { mainQueue }, clock = LongSupplier { now }, log = logs::add,
            dropAllowed = { false }, subject = "Main-thread tasks", queueName = "the main thread's queue")
        for (s in 0L..60L) {
            now = s * 1_000
            mainWatch.tick()
        }
        assertEquals("Watching the main thread's queue on main: measured only", logs.first())
        assertEquals(0, mainQueue.dropped)
        assertTrue(logs.any { it.startsWith("Main-thread tasks up to 60000 ms late in the last 60 s") })
    }

    @Test
    fun aFailingListenerDoesNotKeepTheOthersFromBeingTold() {
        val others = ArrayList<Long>()
        val failing = BydDispatchWatch.Listener { throw IllegalStateException("listener gone") }
        watch.addListener(failing)
        watch.addListener { others += it }
        tickAt(0)
        tickAt(3_500)
        assertEquals(listOf(3_500L), told)
        assertEquals(listOf(3_500L), others)
    }
}
