package com.overdrive.app.overlay;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The main app's floating status pill and the launcher's top band over apps: the pill steps aside while the band
 * shows the same chips, and comes back the moment the band stops (it said so, or its process died).
 */
public class HomeFrontTopStatusTest {
    private static final Object LAUNCHER = new Object();
    private static final Object OTHER = new Object();

    @Test
    public void extraTrue_pillAside() {
        HomeFront.TopStatus t = new HomeFront.TopStatus();
        assertFalse(t.shows());
        assertFalse(HomeFront.TopStatus.pillAside(HomeFront.State.AWAY, t.shows()));
        assertTrue(t.take(true, LAUNCHER));
        assertTrue(t.shows());
        assertTrue(HomeFront.TopStatus.pillAside(HomeFront.State.AWAY, t.shows()));
        // the same again changes nothing
        assertFalse(t.take(true, LAUNCHER));
    }

    @Test
    public void binderDeath_pillBack() {
        HomeFront.TopStatus t = new HomeFront.TopStatus();
        t.take(true, LAUNCHER);
        // another process's death says nothing of this one
        assertFalse(t.died(OTHER));
        assertTrue(t.shows());
        assertTrue(t.died(LAUNCHER));
        assertFalse(t.shows());
        assertFalse(HomeFront.TopStatus.pillAside(HomeFront.State.AWAY, t.shows()));
        assertFalse(t.died(LAUNCHER));
    }

    @Test
    public void extraFalse_pillBack() {
        HomeFront.TopStatus t = new HomeFront.TopStatus();
        t.take(true, LAUNCHER);
        assertTrue(t.take(false, LAUNCHER));
        assertFalse(t.shows());
        assertFalse(HomeFront.TopStatus.pillAside(HomeFront.State.AWAY, t.shows()));
    }

    @Test
    public void noBinder_pillStays() {
        // A band that says it shows the chips but can't be watched for dying: the pill stays (never missing).
        HomeFront.TopStatus t = new HomeFront.TopStatus();
        assertFalse(t.take(true, null));
        assertFalse(t.shows());
    }

    @Test
    public void theHomeRuleStillHolds() {
        HomeFront.State home = new HomeFront.State(true, true, 120, 0, true);
        assertTrue(HomeFront.TopStatus.pillAside(home, false));
        // an older home in front that can't show the chips, and no band: the pill shows
        assertFalse(HomeFront.TopStatus.pillAside(new HomeFront.State(true, true, 120, 0, false), false));
        assertTrue(HomeFront.TopStatus.pillAside(new HomeFront.State(true, true, 120, 0, false), true));
    }
}
