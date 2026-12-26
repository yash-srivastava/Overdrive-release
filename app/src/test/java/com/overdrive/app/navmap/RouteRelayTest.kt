package com.overdrive.app.navmap

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the daemon hears of a route, on a clock the test turns. */
class RouteRelayTest {
    private var time = 0L
    private val steps = ArrayList<Pair<Long, () -> Unit>>()
    private val told = ArrayList<String>()
    private var daemonUp = true
    private val relay = RouteRelay(
        now = { time },
        later = { ms, step -> steps.add(time + ms to step) },
        send = { word -> if (daemonUp) told.add(word); daemonUp },
    )

    private fun pass(ms: Long) {
        val end = time + ms
        while (true) {
            val next = steps.filter { it.first <= end }.minByOrNull { it.first } ?: break
            steps.remove(next)
            time = next.first
            next.second()
        }
        time = end
    }

    private fun heard(vararg words: String) {
        assertEquals(words.toList(), told)
        told.clear()
    }

    @Test
    fun aRouteStartsAndEndsOnce() {
        repeat(30) { relay.running("maps"); pass(1_000) }
        heard("started")
        relay.ended("maps", 5_000)
        pass(4_900)
        heard()
        pass(200)
        heard("ended")
        pass(600_000)
        heard()
    }

    @Test
    fun aRerouteOrANewDestinationIsStillTheSameRoute() {
        relay.running("roadsense")
        relay.ended("roadsense", 5_000)
        pass(3_000)
        relay.running("roadsense")
        pass(10_000)
        heard("started")
    }

    @Test
    fun aRouteLastsAsLongAsOneAppGuides() {
        relay.running("maps")
        relay.running("waze")
        relay.ended("maps", 5_000)
        pass(20_000)
        heard("started")
        relay.ended("waze", 5_000)
        pass(5_000)
        heard("ended")
    }

    @Test
    fun theSoonerEndCounts() {
        relay.running("maps")
        relay.ended("maps", 5_000)
        relay.ended("maps", 60_000)
        pass(5_000)
        heard("started", "ended")
        relay.ended("maps", 5_000)
        pass(10_000)
        heard()
    }

    @Test
    fun aRunningRouteIsRepeatedEveryMinute() {
        relay.running("roadsense")
        pass(180_000)
        heard("started", "running", "running", "running")
    }

    @Test
    fun aStartWaitsForTheDaemonAndAnEndDoesToo() {
        daemonUp = false
        relay.running("roadsense")
        pass(40_000)
        heard()
        daemonUp = true
        pass(5_000)
        heard("started")
        daemonUp = false
        relay.ended("roadsense", 5_000)
        pass(20_000)
        daemonUp = true
        pass(15_000)
        heard("ended")
        pass(600_000)
        heard()
    }

    @Test
    fun aDaemonThatStaysAwayIsNotAskedForever() {
        daemonUp = false
        relay.running("roadsense")
        relay.ended("roadsense", 5_000)
        pass(3_600_000)
        assertEquals("nothing left to try", 0, steps.size)
    }

    @Test
    fun afterAnAppStartAnOldRouteEndsUnlessItStillRuns() {
        relay.checkAfterStart()
        heard("ended")
        relay.running("maps")
        relay.checkAfterStart()
        heard("started")
    }
}
