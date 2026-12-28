package com.overdrive.app.navmap.cluster

import com.overdrive.app.navmap.NavSession
import com.overdrive.app.navmap.cluster.ClusterTripMap.Question
import com.overdrive.app.navmap.cluster.ClusterTripMap.Shown
import com.overdrive.app.navmap.nav.GeoPoint
import com.overdrive.app.navmap.nav.NavRoute
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * A Trip Briefing's question about the cluster, by where the map would go there, and the word to the daemon that the
 * trip goes on and ends (NavSession is process-wide, so a test leaves no trip behind).
 */
class ClusterTripMapTest {
    // ── The question ──

    @Test fun nothingIsAskedWhereTheMapAlreadyShowsOrCannotCome() {
        assertNull(ClusterTripMap.question(reply(false, ClusterTripMap.SHOWN)))
        assertNull(ClusterTripMap.question(reply(false, ClusterTripMap.BLOCKED)))
        assertNull("the full map is up", ClusterTripMap.question(reply(true, ClusterTripMap.FREE)))
        assertNull("for the trip before this one", ClusterTripMap.question(reply(true, ClusterTripMap.LENT)))
    }

    @Test fun onlyALayoutWithNoPlaceForAMapNeedsTheFurtherYes() {
        assertEquals(Question.TAKE_OVER, ClusterTripMap.question(reply(false, ClusterTripMap.TAKEOVER)))
        for (place in listOf(null, ClusterTripMap.FREE, ClusterTripMap.LAYOUT, ClusterTripMap.LENT, "", "a later version's"))
            assertEquals("$place", Question.SHOW, ClusterTripMap.question(reply(false, place)))
        assertEquals("no answer: as with no layout on", Question.SHOW, ClusterTripMap.question(null))
        assertTrue(Question.TAKE_OVER.takesCluster)
        assertFalse(Question.SHOW.takesCluster)
    }

    @Test fun everyQuestionHasItsRecordedClips() {
        val prompts = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }.resolve("voice/prompts")
        for (q in Question.values()) for (lang in listOf("en", "zh"))
            assertTrue("$lang/${q.clip}", prompts.resolve("$lang/${q.clip}.m4a").length() > 4_000L)
        assertEquals("one clip each", Question.values().size, Question.values().map { it.clip }.toSet().size)
    }

    // ── The answer to a yes ──

    private fun reply(projecting: Boolean, place: String?) = JSONObject().put("success", true).put("projecting", projecting)
        .apply { if (place != null) put("place", place) }

    @Test fun aYesEndsWithTheMapUpAFurtherQuestionOrAFailure() {
        assertEquals("on the whole cluster", Shown.YES, ClusterTripMap.result(reply(true, ClusterTripMap.LENT), false))
        assertEquals("in the layout", Shown.YES, ClusterTripMap.result(reply(false, ClusterTripMap.SHOWN), false))
        assertEquals("Custom Layouts is off", Shown.YES, ClusterTripMap.result(reply(true, ClusterTripMap.FREE), false))
        // The driver changed the layout between the question and the yes.
        assertEquals(Shown.NEEDS_TAKEOVER, ClusterTripMap.result(reply(false, ClusterTripMap.TAKEOVER), false))
        // Asked already: no second question.
        assertEquals(Shown.FAILED, ClusterTripMap.result(reply(false, ClusterTripMap.TAKEOVER), true))
        // Agreed to and on its way: a layout lets go of the cluster first, or the start waits behind another one's stop. One
        // that cannot start has given the cluster back before the answer.
        assertEquals("on its way", Shown.YES, ClusterTripMap.result(reply(false, ClusterTripMap.LENT), true))
        for (place in listOf(null, ClusterTripMap.FREE, ClusterTripMap.BLOCKED, ClusterTripMap.LAYOUT))
            assertEquals("$place", Shown.FAILED, ClusterTripMap.result(reply(false, place), false))
        assertEquals("no answer", Shown.FAILED, ClusterTripMap.result(null, true))
    }

    @Test fun aYesThatOutlastsItsAnswerCountsByWhatTheDaemonSaysThen() {
        var looks = 0
        fun after(answer: JSONObject?, status: JSONObject?) = ClusterTripMap.shown(answer, true) { looks++; status }
        assertEquals(Shown.YES, after(null, reply(false, ClusterTripMap.LENT)))
        assertEquals(Shown.FAILED, after(null, reply(false, ClusterTripMap.TAKEOVER)))
        assertEquals(Shown.FAILED, after(null, null))
        assertEquals(3, looks)
        assertEquals("answered in time", Shown.YES, after(reply(true, ClusterTripMap.LENT), null))
        assertEquals(3, looks)
    }

    @Test fun onlyAMapTheTripBroughtIsFollowedToItsEnd() {
        assertTrue(ClusterTripMap.follows(reply(false, ClusterTripMap.SHOWN)))
        assertTrue(ClusterTripMap.follows(reply(true, ClusterTripMap.LENT)))
        assertTrue("the start waits behind a stop", ClusterTripMap.follows(reply(false, ClusterTripMap.LENT)))
        assertTrue("it may be up all the same", ClusterTripMap.follows(null))
        for (r in listOf(reply(true, ClusterTripMap.FREE), reply(true, null), reply(false, ClusterTripMap.TAKEOVER)))
            assertFalse("$r", ClusterTripMap.follows(r))
    }

    @Test fun aRestoredTripIsFollowedAgainWhereItsMapIsUp() {
        // The word to the daemon died with the app: without it the map leaves the cluster five minutes into the drive.
        assertTrue(ClusterTripMap.goesOn(reply(true, ClusterTripMap.LENT)))
        assertTrue(ClusterTripMap.goesOn(reply(false, ClusterTripMap.SHOWN)))
        for (r in listOf(null, reply(false, ClusterTripMap.FREE), reply(true, ClusterTripMap.FREE), reply(false, ClusterTripMap.TAKEOVER)))
            assertFalse("$r", ClusterTripMap.goesOn(r))
    }

    @Test fun theMapScreenAsksByTheDaemonsWordAndFollowsARestoredTrip() {
        val screen = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .resolve("com/overdrive/app/navmap/RoadSenseMapActivity.kt").readText()
        // The saved "map is up" outlives a daemon restart; a trip after that would get no question.
        val offer = screen.substringAfter("private fun offerClusterMap() {").substringBefore("\n    }")
        assertFalse(offer.contains("isClusterProjectionActive()"))
        assertTrue(offer.contains("ClusterTripMap.question()"))
        val restored = screen.substringAfter("startGuidance(routes[0], destLabel, takes = briefingStart)").substringBefore("} else {")
        assertTrue(restored.contains("if (briefingStart) offerClusterMap() else ioExecutor().execute { ClusterTripMap.goesOn() }"))
    }

    // ── The trip, told to the daemon ──

    private class Map : NavSession.Guide {
        override fun onTripEnded() {}
        override fun onLeadOffered() = false
    }

    private var t = 0L
    private val tasks = ArrayList<Pair<Long, Runnable>>()
    private val told = ArrayList<Pair<Long, Boolean>>()
    private var hears = true
    private val watch = TripWatch({ ms, r -> tasks += (t + ms) to r }, { r -> tasks.removeAll { it.second === r } },
        { on, heard -> told += t to on; heard(hears) })
    private val map = Map()
    private val clearTurn = NavSession.clearTurn
    private val routeRuns = NavSession.routeRuns

    private fun go(by: NavSession.Guide = map) {
        val home = GeoPoint(52.5300, 13.4200)
        NavSession.publishRoute(NavRoute(listOf(GeoPoint(52.5200, 13.4050), home), emptyList(), 2_000.0, 150.0), "Home", by, home, true)
    }

    private fun advance(ms: Long) {
        val end = t + ms
        while (true) {
            val next = tasks.filter { it.first <= end }.minByOrNull { it.first } ?: break
            tasks.remove(next)
            t = next.first
            next.second.run()
        }
        t = end
    }

    @Before fun setUp() {
        NavSession.clearTurn = {}
        NavSession.routeRuns = {}
        assertNull("no trip left from another test", NavSession.state.route)
    }

    @After fun tearDown() {
        NavSession.endTrip(map)
        NavSession.removeListener(watch)
        NavSession.clearTurn = clearTurn
        NavSession.routeRuns = routeRuns
    }

    @Test fun theDaemonHearsEachMinuteThatTheTripGoesOn() {
        go()
        watch.start()
        watch.start() // a second yes on the same trip
        go() // a reroute
        advance(3 * 60_000L)
        assertEquals(listOf(60_000L to true, 120_000L to true, 180_000L to true), told)
    }

    @Test fun theTripsEndGivesTheClusterBackWithinSeconds() {
        go()
        watch.start()
        NavSession.endTrip(map)
        advance(4_999L)
        assertEquals(emptyList<Any>(), told)
        advance(1L)
        assertEquals(listOf(5_000L to false), told)
        // Over: a later trip says nothing until its own yes.
        go()
        advance(10 * 60_000L)
        NavSession.endTrip(map)
        advance(10 * 60_000L)
        assertEquals(1, told.size)
        assertTrue(tasks.isEmpty())
    }

    @Test fun aMapThatOnlyWentAwayHasTimeToComeBack() {
        go()
        watch.start()
        NavSession.release(map)
        advance(29_000L)
        go() // opened again: its saved trip goes on
        advance(31_000L)
        assertEquals(listOf(60_000L to true), told)
        NavSession.release(map)
        advance(30_000L)
        assertEquals(listOf(60_000L to true, 90_000L to false), told)
    }

    @Test fun aNewDestinationRightAfterTheOldOneKeepsTheMap() {
        go()
        watch.start()
        NavSession.endTrip(map)
        advance(3_000L)
        go()
        advance(56_000L)
        assertEquals(emptyList<Any>(), told)
        advance(1_000L)
        assertEquals(listOf(60_000L to true), told)
    }

    @Test fun aTripThatEndedBeforeTheMapCameUpEndsIt() {
        go()
        NavSession.endTrip(map)
        watch.start()
        advance(5_000L)
        assertEquals(listOf(5_000L to false), told)
    }

    @Test fun anEndTheDaemonDidNotHearIsSaidAgain() {
        hears = false
        go()
        watch.start()
        NavSession.endTrip(map)
        advance(5_000L)
        assertEquals(1, told.size)
        advance(60_000L)
        assertEquals("three times at most: the daemon's own check ends it then", listOf(false, false, false), told.map { it.second })
        assertTrue(tasks.isEmpty())
    }

    @Test fun aNewYesDropsAnEndStillBeingSaid() {
        hears = false
        go()
        watch.start()
        NavSession.endTrip(map)
        advance(5_000L)
        go()
        watch.start()
        advance(59_000L)
        assertEquals(listOf(5_000L to false), told)
    }
}
