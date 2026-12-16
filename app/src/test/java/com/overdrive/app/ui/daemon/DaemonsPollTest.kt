package com.overdrive.app.ui.daemon

import com.overdrive.app.ui.daemon.DaemonsPoll.Tick
import org.junit.Assert.assertEquals
import org.junit.Test

class DaemonsPollTest {

    /** A virtual looper: posted tasks run in time order as the clock advances. */
    private class Looper {
        var now = 0L
        private val queue = mutableListOf<Pair<Long, Runnable>>()
        fun post(task: Runnable, delayMs: Long) { queue += (now + delayMs) to task }
        fun cancel(task: Runnable) { queue.removeAll { it.second === task } }
        fun advanceTo(at: Long) {
            while (true) {
                val next = queue.filter { it.first <= at }.minByOrNull { it.first } ?: break
                queue.remove(next)
                now = next.first
                next.second.run()
            }
            now = at
        }
    }

    private val looper = Looper()
    private val ticks = mutableListOf<Pair<Long, Tick>>()

    private fun poll(gated: Boolean, onTick: (Tick) -> Unit = {}) =
        DaemonsPoll(gated, looper::post, looper::cancel, { looper.now }, { ticks += looper.now to it; onTick(it) })
            .also { it.start() }

    private fun s(seconds: Int) = seconds * 1000L

    @Test
    fun withNoScreenOnlyTheUpkeepRunsOnTheOldCadence() {
        poll(gated = true)
        looper.advanceTo(s(600))
        assertEquals((1..20).map { s(30 * it) to Tick.HIDDEN }, ticks)
    }

    @Test
    fun aShownScreenRefreshesEveryInterval() {
        val poll = poll(gated = true)
        looper.advanceTo(s(1))
        poll.setShown(true)  // the view model's own first refresh just ran
        looper.advanceTo(s(90))
        assertEquals(listOf(s(30) to Tick.SHOWN, s(60) to Tick.SHOWN, s(90) to Tick.SHOWN), ticks)
    }

    @Test
    fun aScreenStartingOnStaleCardsRefreshesAtOnceAndRestartsTheCadence() {
        val poll = poll(gated = true)
        looper.advanceTo(s(100))
        poll.setShown(true)
        looper.advanceTo(s(160))
        poll.setShown(false)
        looper.advanceTo(s(200))
        assertEquals(listOf(
            s(30) to Tick.HIDDEN, s(60) to Tick.HIDDEN, s(90) to Tick.HIDDEN,
            s(100) to Tick.SHOWN, s(130) to Tick.SHOWN, s(160) to Tick.SHOWN, s(190) to Tick.HIDDEN
        ), ticks)
    }

    @Test
    fun aScreenStartingOnFreshCardsWaitsForTheNextTick() {
        val poll = poll(gated = true)
        poll.setShown(true)
        looper.advanceTo(s(40))
        poll.setShown(false)
        looper.advanceTo(s(50))
        poll.setShown(true)  // cards are 20 s old
        looper.advanceTo(s(60))
        assertEquals(listOf(s(30) to Tick.SHOWN, s(60) to Tick.SHOWN), ticks)
    }

    @Test
    fun switchOffKeepsTheAlwaysOnPoll() {
        val poll = poll(gated = false)
        looper.advanceTo(s(45))
        poll.setShown(true)
        poll.setShown(false)
        looper.advanceTo(s(120))
        assertEquals((1..4).map { s(30 * it) to Tick.ALWAYS_ON }, ticks)
    }

    @Test
    fun stopEndsThePollEvenFromInsideATick() {
        lateinit var p: DaemonsPoll
        p = poll(gated = true) { if (looper.now == s(60)) p.stop() }
        looper.advanceTo(s(300))
        p.setShown(true)
        looper.advanceTo(s(400))
        assertEquals(listOf(s(30) to Tick.HIDDEN, s(60) to Tick.HIDDEN), ticks)
    }
}
