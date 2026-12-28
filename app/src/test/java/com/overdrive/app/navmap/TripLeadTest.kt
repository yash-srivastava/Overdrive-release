package com.overdrive.app.navmap

import com.overdrive.app.navmap.nav.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One trip, one lead: OverDrive Map in a pane and the full-screen map guide the trip the cluster shows, and only one of
 * them publishes it. The car's case (2026-12-18): a route set in the pane, the full-screen map opened (it restores the
 * saved trip) and closed again, and the cluster's route gone with it.
 */
class TripLeadTest {
    private val home = GeoPoint(52.5200, 13.4050)
    private val homeRestored = GeoPoint(52.5201, 13.4051) // ~13 m: the same place
    private val work = GeoPoint(52.5300, 13.4200)

    @Test
    fun theFirstMapToGuideLeadsAndPublishes() {
        val t = TripLead<String>()
        assertTrue(t.publish("pane", home, takes = true).publishes)
        assertTrue(t.leads("pane"))
        // its own reroutes publish
        assertTrue(t.publish("pane", home, takes = false).publishes)
    }

    @Test
    fun aMapRestoringTheTripAnotherLeadsFollowsItAndPublishesNothing() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        assertFalse(t.publish("full", homeRestored, takes = false).publishes)
        // nor its own reroutes
        assertFalse(t.publish("full", homeRestored, takes = false).publishes)
        assertTrue(t.leads("pane"))
        assertFalse(t.leads("full"))
    }

    @Test
    fun closingTheFollowingMapLeavesTheTripToItsLead() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        t.publish("full", homeRestored, takes = false)
        assertNull(t.release("full"))
        assertTrue(t.leads("pane"))
        // a map that never guided goes too
        assertNull(t.release("idle"))
        assertTrue(t.leads("pane"))
    }

    @Test
    fun theDriversChangeOnTheFollowingMapTakesTheLeadAndTheOldLeadFollows() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        t.publish("full", homeRestored, takes = false)
        val p = t.publish("full", homeRestored, takes = true)
        assertTrue(p.publishes)
        assertTrue(p.ended.isEmpty())
        assertTrue(t.leads("full"))
        // the old lead guides it still: closing the new one hands the trip back
        assertEquals(listOf("pane"), t.release("full"))
        assertNull(t.lead)
    }

    @Test
    fun aNewDestinationTakenOnAnotherMapEndsTheOldTripOnTheMapsGuidingIt() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        t.publish("full", homeRestored, takes = false)
        val p = t.publish("other", work, takes = true)
        assertTrue(p.publishes)
        assertEquals(setOf("pane", "full"), p.ended.toSet())
        assertTrue(t.leads("other"))
        // they are no one's guides now: ending there touches nothing
        assertFalse(t.end("pane").clears)
        assertTrue(t.leads("other"))
    }

    @Test
    fun theLeadTakingANewDestinationEndsTheOldTripOnTheMapsFollowingIt() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        t.publish("full", homeRestored, takes = false)
        val p = t.publish("pane", work, takes = true)
        assertTrue(p.publishes)
        assertEquals(listOf("full"), p.ended)
        assertTrue(t.leads("pane"))
    }

    @Test
    fun anAutomaticStartForAnotherDestinationDoesNotTakeALedTrip() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        val p = t.publish("full", work, takes = false)
        assertFalse(p.publishes)
        assertTrue(p.ended.isEmpty())
        assertTrue(t.leads("pane"))
        // nor does its end touch the pane's
        assertFalse(t.end("full").clears)
        assertTrue(t.leads("pane"))
    }

    @Test
    fun endingTheTripOnTheFollowingMapEndsItOnTheLeadToo() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        t.publish("full", homeRestored, takes = false)
        val e = t.end("full")
        assertTrue(e.clears)
        assertEquals(listOf("pane"), e.ended)
        assertNull(t.lead)
    }

    @Test
    fun endingTheTripOnTheLeadEndsItOnTheMapsFollowing() {
        val t = TripLead<String>()
        t.publish("pane", home, takes = true)
        t.publish("full", homeRestored, takes = false)
        val e = t.end("pane")
        assertTrue(e.clears)
        assertEquals(listOf("full"), e.ended)
        assertNull(t.lead)
        // the second map's own end afterwards (its stop) is nothing more
        assertFalse(t.end("full").clears)
    }

    @Test
    fun anEndWithNoTripLedClearsNothing() {
        val t = TripLead<String>()
        assertFalse(t.end("pane").clears)
    }

    @Test
    fun closingTheLeadHandsTheTripToTheLatestMapStillGuidingIt() {
        val t = TripLead<String>()
        t.publish("full", home, takes = true)
        t.publish("pane", homeRestored, takes = false)
        t.publish("third", homeRestored, takes = false)
        assertEquals(listOf("third", "pane"), t.release("full"))
        assertNull(t.lead)
        // the heir takes it as it publishes its route
        assertTrue(t.publish("pane", homeRestored, takes = true).publishes)
        assertTrue(t.leads("pane"))
    }

    @Test
    fun closingTheLeadWithNoOtherMapGuidingItLeavesNoHeir() {
        val t = TripLead<String>()
        t.publish("full", home, takes = true)
        t.publish("pane", work, takes = false) // another trip, which it doesn't lead
        assertEquals(emptyList<String>(), t.release("full"))
        assertNull(t.lead)
    }

    @Test
    fun aMapThatTurnsTheLeadDownIsForgotten() {
        val t = TripLead<String>()
        t.publish("full", home, takes = true)
        t.publish("pane", homeRestored, takes = false)
        assertEquals(listOf("pane"), t.release("full"))
        t.forget("pane")
        // the same trip led anew: the map that turned it down is no heir
        assertTrue(t.publish("other", home, takes = false).publishes)
        assertEquals(emptyList<String>(), t.release("other"))
    }

    @Test
    fun oneTripIsOneDestinationWithinFiftyMetres() {
        assertTrue(TripLead.sameTrip(home, homeRestored))
        assertTrue(TripLead.sameTrip(home, home))
        assertFalse(TripLead.sameTrip(home, GeoPoint(52.5205, 13.4050))) // ~56 m
        assertFalse(TripLead.sameTrip(home, work))
        assertFalse(TripLead.sameTrip(null, home))
        assertFalse(TripLead.sameTrip(null, null))
    }
}
