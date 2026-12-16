package com.overdrive.app.surveillance.impact;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ParkedImpactControllerStatusTest {

    @Test
    public void unavailableStopsTheReassertLoop() {
        assertFalse(ParkedImpactController.shouldReassert("unavailable", 10 * 60_000L));
        assertTrue(ParkedImpactController.shouldReassert("sampling", 5 * 60_000L));
        assertFalse(ParkedImpactController.shouldReassert("sampling", 60_000L));
    }

    @Test
    public void unavailableDoesNotAgeIntoStale() {
        assertEquals("unavailable",
                ParkedImpactController.presentedState("unavailable", 10 * 60_000L, true));
        assertEquals("inactive",
                ParkedImpactController.presentedState("unavailable", 10 * 60_000L, false));
        assertEquals("stale",
                ParkedImpactController.presentedState("sampling", 60_000L, true));
        assertEquals("sampling",
                ParkedImpactController.presentedState("sampling", 10_000L, true));
    }
}
