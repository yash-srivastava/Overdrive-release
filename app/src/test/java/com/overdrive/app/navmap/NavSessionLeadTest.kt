package com.overdrive.app.navmap

import com.overdrive.app.navmap.nav.GeoPoint
import com.overdrive.app.navmap.nav.NavRoute
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What the cluster's NavSession listeners see as two head-unit maps guide one trip (NavSession is process-wide). */
class NavSessionLeadTest {
    private class Map : NavSession.Guide {
        var ended = 0
        var offers = 0
        var take: (() -> Boolean)? = null
        override fun onTripEnded() { ended++ }
        override fun onLeadOffered(): Boolean { offers++; return take?.invoke() ?: false }
    }

    private val home = GeoPoint(52.5300, 13.4200)
    private val work = GeoPoint(52.5000, 13.3500)
    private val paneRoute = route(home)
    private val fullRoute = route(home)
    private val pane = Map()
    private val full = Map()
    private val shown = ArrayList<NavRoute?>()
    private val listener = NavSession.Listener { shown.add(it.route) }
    private val clearTurn = NavSession.clearTurn
    private val routeRuns = NavSession.routeRuns
    private val routes = ArrayList<Boolean>()
    private var turnsCleared = 0

    private fun route(to: GeoPoint) = NavRoute(listOf(GeoPoint(52.5200, 13.4050), to), emptyList(), 2_000.0, 150.0)

    @Before
    fun setUp() {
        NavSession.clearTurn = { turnsCleared++ }
        NavSession.routeRuns = { routes.add(it) }
        NavSession.addListener(listener)
        assertNull("no trip left from another test", NavSession.state.route)
        shown.clear()
    }

    @After
    fun tearDown() {
        // whatever a test left led ends, so the next one starts with no trip
        NavSession.endTrip(pane)
        NavSession.endTrip(full)
        NavSession.removeListener(listener)
        NavSession.clearTurn = clearTurn
        NavSession.routeRuns = routeRuns
    }

    @Test
    fun automationsHearOfTheTripOnceItStartsAndOnceItEnds() {
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
        // a map that follows the trip says nothing, and its closing ends nothing
        NavSession.publishRoute(fullRoute, "Home", full, home, takes = false)
        NavSession.release(full)
        assertEquals(listOf(true), routes)
        NavSession.endTrip(pane)
        assertEquals(listOf(true, false), routes)
    }

    @Test
    fun aPaneRouteStaysOnTheClusterWhileTheFullScreenMapRestoresTheTripAndCloses() {
        assertTrue(NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true))
        assertEquals(listOf<NavRoute?>(paneRoute), shown)
        // the full-screen map restores the saved trip: it follows, the cluster keeps the pane's route
        assertFalse(NavSession.publishRoute(fullRoute, "Home", full, home, takes = false))
        assertEquals(listOf<NavRoute?>(paneRoute), shown)
        assertTrue(NavSession.leads(pane))
        assertFalse(NavSession.leads(full))
        // Back on it: it goes, the pane's trip stays (it was wiped here before)
        NavSession.release(full)
        assertSame(paneRoute, NavSession.state.route)
        assertEquals(listOf<NavRoute?>(paneRoute), shown)
        assertEquals(0, turnsCleared)
        assertTrue(NavSession.leads(pane))
    }

    @Test
    fun anIdleMapClosingLeavesTheTripAlone() {
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
        NavSession.release(full)
        assertSame(paneRoute, NavSession.state.route)
        assertEquals(0, turnsCleared)
    }

    @Test
    fun endingTheTripOnEitherMapEndsItOnTheOtherAndClearsTheClusterOnce() {
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
        NavSession.publishRoute(fullRoute, "Home", full, home, takes = false)
        NavSession.endTrip(full)
        assertEquals(1, pane.ended)
        assertNull(NavSession.state.route)
        assertEquals(listOf<NavRoute?>(paneRoute, null), shown)
        assertEquals(1, turnsCleared)
        // the pane's own stop that follows clears nothing more
        NavSession.endTrip(pane)
        assertEquals(1, turnsCleared)
        assertEquals(0, full.ended)
    }

    @Test
    fun closingTheLeadHandsTheTripToTheMapStillGuidingIt() {
        NavSession.publishRoute(fullRoute, "Home", full, home, takes = true)
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = false)
        pane.take = { NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true) }
        NavSession.release(full)
        assertEquals(1, pane.offers)
        assertSame(paneRoute, NavSession.state.route)
        assertEquals(listOf<NavRoute?>(fullRoute, paneRoute), shown)
        assertEquals(0, turnsCleared)
        assertTrue(NavSession.leads(pane))
    }

    @Test
    fun closingTheLeadWithNoMapLeftGuidingClearsTheRouteAndTheTurn() {
        NavSession.publishRoute(fullRoute, "Home", full, home, takes = true)
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = false)
        // the pane stopped meanwhile, so it turns the lead down
        NavSession.release(full)
        assertEquals(1, pane.offers)
        assertNull(NavSession.state.route)
        assertEquals(1, turnsCleared)
    }

    @Test
    fun aNewTripStartedOnTheFullScreenMapReplacesThePanesTrip() {
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
        val toWork = route(work)
        assertTrue(NavSession.publishRoute(toWork, "Work", full, work, takes = true))
        assertEquals(1, pane.ended)
        assertSame(toWork, NavSession.state.route)
        assertTrue(NavSession.leads(full))
        assertEquals(0, turnsCleared)
    }

    @Test
    fun listenersCanTellAnEndedTripFromAMapThatOnlyWentAway() {
        val ended = ArrayList<Boolean>()
        val l = NavSession.Listener { if (it.route == null) ended.add(NavSession.tripEnded) }
        NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
        NavSession.addListener(l)
        try {
            NavSession.release(pane)
            assertEquals(listOf(false), ended)
            NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
            NavSession.endTrip(pane)
            assertEquals(listOf(false, true), ended)
            // the next trip's map going away is no end either
            NavSession.publishRoute(paneRoute, "Home", pane, home, takes = true)
            NavSession.release(pane)
            assertEquals(listOf(false, true, false), ended)
        } finally {
            NavSession.removeListener(l)
        }
    }
}
