package com.overdrive.app.priority;

import static com.overdrive.app.priority.ReversePriorityRules.BOOT;
import static com.overdrive.app.priority.ReversePriorityRules.BOOT_MAX_MS;
import static com.overdrive.app.priority.ReversePriorityRules.HOLD;
import static com.overdrive.app.priority.ReversePriorityRules.HOLD_MS;
import static com.overdrive.app.priority.ReversePriorityRules.LOOK_FRESH_MS;
import static com.overdrive.app.priority.ReversePriorityRules.R;
import static com.overdrive.app.priority.ReversePriorityRules.REVERSE;
import static com.overdrive.app.priority.ReversePriorityRules.STARTUP;
import static com.overdrive.app.priority.ReversePriorityRules.STARTUP_MS;
import static com.overdrive.app.priority.ReversePriorityRules.VIEW;
import static com.overdrive.app.priority.ReversePriorityRules.VIEW_ALONE_MAX_MS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/** When OverDrive's non-critical work waits: R, BYD's camera view, the hold after it, and the ACC-on start-up. */
public class ReversePriorityRulesTest {

    /** ACC on at 0 and the start-up window over, so only the camera view's reasons are left. */
    private static ReversePriorityRules driving() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.acc(true, 0L);
        return p;
    }

    private static final long T = STARTUP_MS + 10_000L;

    @Test
    public void nothingHoldsWithAccOff() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.gear(true, 100L);
        p.front(true, 200L);
        assertEquals(0, p.reasons(300L));
        assertEquals(-1L, p.nextChangeAt(300L));
    }

    @Test
    public void accOnHoldsStartUpForItsWindow() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.acc(true, 1_000L);
        assertEquals(STARTUP, p.reasons(1_000L));
        assertEquals(STARTUP, p.reasons(1_000L + STARTUP_MS - 1));
        assertEquals(1_000L + STARTUP_MS, p.nextChangeAt(2_000L));
        assertEquals(0, p.reasons(1_000L + STARTUP_MS));
        assertEquals(-1L, p.nextChangeAt(1_000L + STARTUP_MS));
    }

    @Test
    public void rHoldsAndAShortHoldFollowsIt() {
        ReversePriorityRules p = driving();
        p.gear(true, T);
        assertEquals(R, p.reasons(T + 5_000L));
        assertEquals(-1L, p.nextChangeAt(T + 5_000L));
        p.gear(false, T + 6_000L);
        assertEquals(HOLD, p.reasons(T + 6_000L));
        assertEquals(T + 6_000L + HOLD_MS, p.nextChangeAt(T + 6_500L));
        assertEquals(0, p.reasons(T + 6_000L + HOLD_MS));
    }

    @Test
    public void theViewKeepsHoldingAfterRUntilItCloses() {
        ReversePriorityRules p = driving();
        p.gear(true, T);
        p.front(true, T + 300L);
        assertEquals(R | VIEW, p.reasons(T + 1_000L));
        // R to D: BYD keeps its view up until 10 km/h.
        p.gear(false, T + 4_000L);
        assertEquals(VIEW, p.reasons(T + 10_000L));
        // It closes 11 s later: the hold, then nothing.
        p.front(false, T + 15_000L);
        assertEquals(HOLD, p.reasons(T + 15_000L));
        assertEquals(0, p.reasons(T + 15_000L + HOLD_MS));
    }

    @Test
    public void aParkingShuffleIsOneStretch() {
        ReversePriorityRules p = driving();
        long t = T;
        p.gear(true, t);
        p.front(true, t + 100L);
        for (int i = 0; i < 4; i++) {
            p.gear(false, t += 4_000L);
            assertNotEquals(0, p.reasons(t + 1_000L) & REVERSE);
            p.gear(true, t += 8_000L);
            assertNotEquals(0, p.reasons(t + 1_000L) & REVERSE);
        }
        p.gear(false, t += 3_000L);
        p.front(false, t += 12_000L);
        assertEquals(HOLD, p.reasons(t + 1));
        assertEquals(0, p.reasons(t + HOLD_MS));
    }

    @Test
    public void aViewThatClosesAndReopensWithinTheHoldNeverDrops() {
        ReversePriorityRules p = driving();
        p.front(true, T);
        p.front(false, T + 5_000L);
        assertEquals(HOLD, p.reasons(T + 5_500L));
        p.front(true, T + 6_000L);
        assertEquals(VIEW, p.reasons(T + 6_000L));
    }

    @Test
    public void aViewWithoutRHoldsForItsBoundOnly() {
        // The turn-signal side view, or a view BYD leaves up after R.
        ReversePriorityRules p = driving();
        p.front(true, T);
        assertEquals(VIEW, p.reasons(T + VIEW_ALONE_MAX_MS - 1));
        assertEquals(T + VIEW_ALONE_MAX_MS, p.nextChangeAt(T + 1_000L));
        assertEquals(0, p.reasons(T + VIEW_ALONE_MAX_MS));
        // Closing it later starts no hold: it no longer held.
        p.front(false, T + VIEW_ALONE_MAX_MS + 30_000L);
        assertEquals(0, p.reasons(T + VIEW_ALONE_MAX_MS + 30_001L));
    }

    @Test
    public void aStuckViewAfterRCountsFromWhenTheCarLeftR() {
        ReversePriorityRules p = driving();
        p.gear(true, T);
        p.front(true, T + 200L);
        p.gear(false, T + 60_000L);
        assertEquals(VIEW, p.reasons(T + 60_000L + VIEW_ALONE_MAX_MS - 1));
        assertEquals(0, p.reasons(T + 60_000L + VIEW_ALONE_MAX_MS));
        // The next R counts again, and so does the view with it.
        p.gear(true, T + 200_000L);
        assertEquals(R | VIEW, p.reasons(T + 200_001L));
    }

    @Test
    public void theWatchsLooksStandInForAnUnreadableTaskList() {
        ReversePriorityRules p = driving();
        p.gear(true, T);
        p.gear(false, T + 3_000L);
        // Looks every second after R: BYD's property says the view is up.
        for (long t = T + 3_000L; t <= T + 10_000L; t += 1_000L) p.look(true, t);
        assertEquals(VIEW, p.reasons(T + 10_500L));
        // It looks again and sees it closed: the hold.
        p.look(false, T + 11_000L);
        assertEquals(HOLD, p.reasons(T + 11_000L));
        assertEquals(0, p.reasons(T + 11_000L + HOLD_MS));
    }

    @Test
    public void aLookGoesStaleWhenTheWatchStopsLooking() {
        ReversePriorityRules p = driving();
        p.look(true, T);
        assertEquals(VIEW, p.reasons(T + LOOK_FRESH_MS - 1));
        assertEquals(T + LOOK_FRESH_MS, p.nextChangeAt(T + 1L));
        assertEquals(0, p.reasons(T + LOOK_FRESH_MS));
        // The tracker's word outlasts a stale look.
        p.front(true, T + 10_000L);
        p.look(true, T + 10_100L);
        assertEquals(VIEW, p.reasons(T + 30_000L));
    }

    @Test
    public void rDuringStartUpHoldsPastItsWindow() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.acc(true, 0L);
        p.gear(true, 14_000L);
        p.front(true, 14_200L);
        assertEquals(R | VIEW | STARTUP, p.reasons(20_000L));
        p.gear(false, 30_000L);
        assertEquals(VIEW, p.reasons(STARTUP_MS));
        p.front(false, 60_000L);
        assertEquals(HOLD, p.reasons(60_000L));
        assertEquals(0, p.reasons(60_000L + HOLD_MS));
    }

    @Test
    public void accOffForgetsTheGearAndTheView() {
        ReversePriorityRules p = driving();
        p.gear(true, T);
        p.front(true, T + 100L);
        p.acc(false, T + 1_000L);
        assertEquals(0, p.reasons(T + 1_000L));
        p.acc(true, T + 60_000L);
        assertEquals(STARTUP, p.reasons(T + 60_000L));
        assertEquals(T + 60_000L, p.accOnAt());
    }

    @Test
    public void theDaemonsStartHoldsUntilItHearsAcc() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.boot(1_000L);
        assertEquals(BOOT, p.reasons(2_000L));
        assertEquals(1_000L + BOOT_MAX_MS, p.nextChangeAt(2_000L));
        // The head unit woke with the car: ACC on 3 s later starts the start-up window from there.
        p.acc(true, 4_000L);
        assertEquals(STARTUP, p.reasons(4_000L));
        assertEquals(4_000L + STARTUP_MS, p.nextChangeAt(5_000L));
    }

    @Test
    public void aDaemonStartWithAccOffIsFreeOnceAccIsHeard() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.boot(0L);
        p.acc(false, 3_000L);
        assertEquals(0, p.reasons(3_000L));
        assertEquals(-1L, p.nextChangeAt(3_000L));
        // A later boot call (ACC known by then) changes nothing.
        p.boot(5_000L);
        assertEquals(0, p.reasons(5_000L));
    }

    @Test
    public void theDaemonsStartWaitsForAccAtMostItsBound() {
        ReversePriorityRules p = new ReversePriorityRules();
        p.boot(0L);
        assertEquals(0, p.reasons(BOOT_MAX_MS));
        assertEquals(-1L, p.nextChangeAt(BOOT_MAX_MS));
    }

    @Test
    public void describeNamesEachReason() {
        assertEquals("R, BYD's camera view up", ReversePriorityRules.describe(R | VIEW));
        assertEquals("just after BYD's camera view, ACC-on start-up", ReversePriorityRules.describe(HOLD | STARTUP));
        assertEquals("daemon start, ACC not heard yet", ReversePriorityRules.describe(BOOT));
        assertEquals("nothing", ReversePriorityRules.describe(0));
    }
}
