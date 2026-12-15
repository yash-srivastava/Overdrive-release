package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The daemon's rule that a volume-lowering hold which already ended cannot lower again when its
 * late renewal reaches the daemon after the release, and how often a restore that keeps failing
 * is retried.
 */
public class MediaDuckControlTest {

    @Test
    public void aRenewalThatReachesTheDaemonAfterTheReleaseIsRefused() {
        MediaDuckControl.Holds holds = new MediaDuckControl.Holds();
        assertTrue(holds.begin(100));
        assertTrue(holds.end(100));
        assertFalse(holds.begin(100));
        assertFalse(holds.begin(99));
        assertTrue(holds.begin(101));
    }

    @Test
    public void aHoldOlderThanTheCurrentOneIsRefused() {
        MediaDuckControl.Holds holds = new MediaDuckControl.Holds();
        assertTrue(holds.begin(200));
        assertFalse(holds.begin(199));
        assertTrue(holds.begin(200));
        assertTrue(holds.begin(201));
    }

    @Test
    public void releasingAnOlderHoldDoesNotEndANewerOne() {
        MediaDuckControl.Holds holds = new MediaDuckControl.Holds();
        assertTrue(holds.begin(300));
        assertTrue(holds.begin(301));
        assertFalse(holds.end(300));
        // The newer hold is still current: its renewal is accepted and it can end.
        assertTrue(holds.begin(301));
        assertTrue(holds.end(301));
        assertFalse(holds.begin(301));
    }

    @Test
    public void noIdIsAlwaysAcceptedAndReleased() {
        MediaDuckControl.Holds holds = new MediaDuckControl.Holds();
        assertTrue(holds.begin(0));
        assertTrue(holds.begin(400));
        assertTrue(holds.end(0));
        assertFalse(holds.begin(400));
    }

    @Test
    public void endingTheCurrentHoldRefusesTheSameOneAgain() {
        MediaDuckControl.Holds holds = new MediaDuckControl.Holds();
        assertTrue(holds.begin(500));
        holds.endCurrent();
        assertFalse(holds.begin(500));
        assertTrue(holds.begin(501));
    }

    @Test
    public void restoringIsRetriedEveryTwoSecondsThenEveryThirty() {
        assertEquals(2_000, MediaDuckControl.restoreRetryDelayMs(1));
        assertEquals(2_000, MediaDuckControl.restoreRetryDelayMs(30));
        assertEquals(30_000, MediaDuckControl.restoreRetryDelayMs(31));
        assertEquals(30_000, MediaDuckControl.restoreRetryDelayMs(1_000_000));
    }
}
