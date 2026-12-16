package com.overdrive.app.overlay;

import static org.junit.Assert.assertEquals;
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

    // ── The home leaving: the pill waits a moment for the band's word, never longer than GRACE_MS ─────────────

    /** A launcher whose band showed the chips over an app, then stepped aside for the home. */
    private static HomeFront.TopStatus bandThatShowedChips() {
        HomeFront.TopStatus t = new HomeFront.TopStatus();
        t.take(true, LAUNCHER);
        t.take(false, LAUNCHER);
        return t;
    }

    private static final HomeFront.State AWAY = HomeFront.State.AWAY;

    @Test
    public void homeLeaves_pillWaitsForTheBand() {
        HomeFront.TopStatus t = bandThatShowedChips();
        assertTrue(t.homeLeft(1_000L));
        assertTrue("no flash while the band comes", t.pillAside(AWAY, 1_000L));
        assertTrue(t.pillAside(AWAY, 1_300L));
        // The band says it shows the chips 300 ms on: the pill stays aside because the band shows them.
        assertTrue(t.take(true, LAUNCHER));
        assertTrue(t.shows());
        assertFalse(t.waiting(1_300L));
        assertTrue(t.pillAside(AWAY, 5_000L));
    }

    @Test
    public void bandNeverSays_pillBackAfterTheGrace() {
        // The safety rule: the recording and microphone indicators are never missing longer than GRACE_MS.
        HomeFront.TopStatus t = bandThatShowedChips();
        assertTrue(t.homeLeft(1_000L));
        assertEquals(1_000L + HomeFront.TopStatus.GRACE_MS, t.waitEndsAt());
        assertTrue(t.pillAside(AWAY, 1_000L + HomeFront.TopStatus.GRACE_MS - 1L));
        assertFalse(t.pillAside(AWAY, 1_000L + HomeFront.TopStatus.GRACE_MS));
        assertFalse(t.waitOver(1_000L + HomeFront.TopStatus.GRACE_MS - 1L));
        assertTrue("its end tells the pill to come back", t.waitOver(1_000L + HomeFront.TopStatus.GRACE_MS));
        assertFalse(t.waiting(1_000L + HomeFront.TopStatus.GRACE_MS));
        // The band stepping aside meanwhile (a fullscreen app) changes nothing of that.
        HomeFront.TopStatus u = bandThatShowedChips();
        u.homeLeft(2_000L);
        u.take(false, LAUNCHER);
        u.take(false, LAUNCHER);
        assertFalse(u.pillAside(AWAY, 2_000L + HomeFront.TopStatus.GRACE_MS));
    }

    @Test
    public void graceIsAtMost500ms() {
        assertTrue(HomeFront.TopStatus.GRACE_MS <= 500L);
    }

    @Test
    public void bandThatNeverShowedChips_noWait() {
        HomeFront.TopStatus t = new HomeFront.TopStatus();
        t.take(false, LAUNCHER);
        assertFalse(t.homeLeft(1_000L));
        assertFalse(t.pillAside(AWAY, 1_000L));
    }

    @Test
    public void launcherDiesWhileWaiting_pillBackAtOnce() {
        HomeFront.TopStatus t = bandThatShowedChips();
        t.homeLeft(1_000L);
        assertTrue(t.died(LAUNCHER));
        assertFalse(t.pillAside(AWAY, 1_010L));
        assertFalse("its band says nothing for the next home leaving", t.homeLeft(2_000L));
    }

    @Test
    public void restartedLauncher_waitsOnlyOnceItsBandShowedChips() {
        HomeFront.TopStatus t = bandThatShowedChips();
        // A new launcher process spoke: the old one's band says nothing of it.
        t.take(false, OTHER);
        assertFalse(t.homeLeft(1_000L));
        t.take(true, OTHER);
        t.take(false, OTHER);
        assertTrue(t.homeLeft(2_000L));
    }

    @Test
    public void homeBackWhileWaiting_noWait() {
        HomeFront.TopStatus t = bandThatShowedChips();
        t.homeLeft(1_000L);
        t.homeCame();
        assertFalse(t.waiting(1_100L));
        assertEquals(-1L, t.waitEndsAt());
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
