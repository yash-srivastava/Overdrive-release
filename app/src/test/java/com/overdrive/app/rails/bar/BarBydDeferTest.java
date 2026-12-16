package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * BYD's bar writes while BYD's camera view holds the bar away (R, com.byd.avc in front or its window on top): none at
 * all, whatever asks (the R step-aside, an auto-hide flip, park/unpark, a visibility edge, the launcher dying or
 * hanging), and exactly one after the hold, the latest. Out of R a restore goes after a minute at most, so BYD's bar
 * always comes back; any other write waits for the view to close (a turn-signal view may stay up for minutes), with a
 * ten-minute sanity bound. Nothing is ever forced in R.
 *
 * <p>Driven the way {@link BarHost} drives it: every write asks {@link BarBydDefer#defer} first, every look feeds
 * {@link BarBydDefer#update}, and a due write runs after the look's own work ({@code state.post(bydFlush)}).
 */
public class BarBydDeferTest {
    private static final long T0 = 1_000_000L;
    private static final long SETTLE = BarNativeScreens.SETTLE_MS;

    private final BarBydDefer defer = new BarBydDefer();
    /** What reached BYD's bar. */
    private final List<String> writes = new ArrayList<>();
    /** The reasons BarHost logs ("BYD's bar left as it is ... (deferred: why)"). */
    private final List<String> said = new ArrayList<>();
    private boolean flushPosted;

    private void apply(String why, long at) {
        ask(BarBydDefer.APPLY, why, at);
    }

    private void restore(String why, long at) {
        ask(BarBydDefer.RESTORE, why, at);
    }

    private void ask(int kind, String why, long at) {
        int d = defer.defer(kind, why, T0 + at);
        if (d == BarBydDefer.GO) writes.add(name(kind) + ": " + why);
        if (d == BarBydDefer.WAIT_NEW) said.add(why);
    }

    private void look(boolean hold, boolean freshReverse, long at) {
        if (defer.update(hold, freshReverse, T0 + at)) flushPosted = true;
    }

    /** The posted flush runs (after the look's own work). */
    private void runPosted() {
        if (!flushPosted) return;
        flushPosted = false;
        int kind = defer.take();
        if (kind != BarBydDefer.NONE) writes.add(name(kind) + ": " + defer.takenWhy());
    }

    private static String name(int kind) {
        return kind == BarBydDefer.APPLY ? "apply" : kind == BarBydDefer.RESTORE ? "restore" : "none";
    }

    /** Looks every second from {@code from} to {@code to} (ms after T0), held, R fresh or not; the flush runs each time. */
    private void looksEverySecond(long from, long to, boolean freshReverse) {
        for (long at = from; at <= to; at += 1_000L) {
            look(true, freshReverse, at);
            runPosted();
        }
    }

    // ── Nothing during the hold, one write after it ──────────────────────────────────────────────────────────────

    @Test
    public void noWriteWhileTheCameraViewHoldsWhateverAsksAndTheLatestGoesOnceAfter() {
        look(true, true, 0L); // R: the hold begins (OverDrive hears R after BYD started its view)
        apply("steps aside for BYD's screen: reverse", 10L); // the R step-aside
        look(true, false, 4_000L); // R -> D, com.byd.avc in front
        apply("auto-hide off", 4_100L); // an auto-hide flip
        apply("unpark", 4_200L);
        apply("park", 4_300L);
        apply("the app in front hid the navigation bar", 4_400L); // a visibility edge
        apply("settings changed by someone else", 4_500L); // heal
        restore("launcher died", 5_000L);
        restore("launcher not answering for 6 s", 6_000L);
        looksEverySecond(7_000L, 11_000L + SETTLE - 1L, false); // view closed at 11 s; the settle runs
        assertEquals("nothing reached BYD's bar during the hold", Collections.emptyList(), writes);
        assertTrue(defer.held());
        assertTrue(defer.waiting());

        look(false, false, 11_000L + SETTLE); // the hold ends 1.5 s after the view closed
        assertTrue(flushPosted);
        runPosted();
        assertEquals(Collections.singletonList("restore: launcher not answering for 6 s"), writes);
        assertEquals(8, defer.takenCount());
        assertEquals(T0 + 10L, defer.takenFirstAt());
        assertEquals(BarBydDefer.BY_HOLD_END, defer.takenBy());
        assertFalse(defer.waiting());
    }

    @Test
    public void theLatestWinsABarBackUpAfterTheLauncherDiedIsApplied() {
        look(true, false, 0L);
        restore("launcher died", 100L);
        apply("bar up", 3_000L);
        look(false, false, 10_000L);
        runPosted();
        assertEquals(Collections.singletonList("apply: bar up"), writes);
    }

    @Test
    public void aWriteTheHoldsEndMakesItselfGoesInsteadExactlyOneWrite() {
        look(true, true, 0L);
        apply("steps aside for BYD's screen: reverse", 0L);
        look(false, false, 9_000L); // the hold ends: the flush is posted...
        apply("auto-hide off", 9_000L); // ...and the same look brings the bar back first
        runPosted();
        assertEquals(Collections.singletonList("apply: auto-hide off"), writes);
    }

    @Test
    public void aNewHoldBeforeTheFlushRunsKeepsTheWriteWaiting() {
        look(true, false, 0L);
        restore("launcher died", 100L);
        look(false, false, 9_000L); // the hold ends: the flush is posted...
        look(true, true, 9_050L); // ...but a gear change to R queued before it runs first
        runPosted();
        assertEquals("never under the new hold", Collections.emptyList(), writes);
        assertTrue(defer.waiting());
        look(false, false, 20_000L);
        runPosted();
        assertEquals(Collections.singletonList("restore: launcher died"), writes);
    }

    @Test
    public void nothingWaitedNothingGoes() {
        look(true, true, 0L);
        looksEverySecond(1_000L, 20_000L, false);
        look(false, false, 21_500L);
        assertFalse(flushPosted);
        assertEquals(Collections.emptyList(), writes);
    }

    @Test
    public void writesOutsideTheHoldGoAtOnce() {
        apply("auto-hide on", 0L);
        look(true, true, 1_000L);
        look(false, false, 5_000L);
        restore("turned off", 6_000L);
        assertEquals(java.util.Arrays.asList("apply: auto-hide on", "restore: turned off"), writes);
        assertFalse(flushPosted);
    }

    // ── How long a write waits: a restore a minute at most, any other write until the view closes ───────────────

    @Test
    public void aRestoreWaitsAMinuteAtMostOutOfRSoBydsBarAlwaysComesBack() {
        look(true, false, 0L); // a 360 view opened in P, say
        restore("launcher died", 500L);
        looksEverySecond(1_000L, 60_000L, false);
        assertEquals(Collections.emptyList(), writes);
        look(true, false, 60_500L);
        assertTrue(flushPosted);
        runPosted();
        assertEquals(Collections.singletonList("restore: launcher died"), writes);
        assertEquals(BarBydDefer.BY_RESTORE_CAP, defer.takenBy());

        // The view still up and the bar back: that write waits for the view, with no cap.
        apply("bar up", 61_000L);
        looksEverySecond(62_000L, 300_000L, false);
        assertEquals(1, writes.size());
        assertTrue(defer.waiting());
    }

    @Test
    public void anyOtherWriteWaitsForTheViewToCloseHoweverLong() {
        // BYD's turn-signal side view at a long light: up for five minutes, never in R.
        look(true, false, 0L);
        apply("steps aside for BYD's screen: com.byd.avc in front", 0L);
        apply("auto-hide off", 30_000L);
        apply("the app in front hid the navigation bar", 90_000L);
        looksEverySecond(1_000L, 300_000L + SETTLE - 1L, false); // the indicator off at 300 s: the view closes
        assertEquals("nothing under the view, however long it stays", Collections.emptyList(), writes);

        look(false, false, 300_000L + SETTLE);
        runPosted();
        assertEquals(Collections.singletonList("apply: the app in front hid the navigation bar"), writes);
        assertEquals(BarBydDefer.BY_HOLD_END, defer.takenBy());
        assertEquals(3, defer.takenCount());
    }

    @Test
    public void aWriteWaitsTenMinutesAtMostTheSanityBoundForAHoldThatNeverEnds() {
        look(true, false, 0L);
        apply("auto-hide off", 0L);
        looksEverySecond(1_000L, BarBydDefer.BOUND_MS - 1_000L, false);
        assertEquals(Collections.emptyList(), writes);
        look(true, false, BarBydDefer.BOUND_MS);
        assertTrue(flushPosted);
        runPosted();
        assertEquals(Collections.singletonList("apply: auto-hide off"), writes);
        assertEquals("BarHost logs it as the sanity bound", BarBydDefer.BY_BOUND, defer.takenBy());

        // Still up: the next write waits again, its own bound.
        apply("margin for com.byd.avc", BarBydDefer.BOUND_MS + 1_000L);
        looksEverySecond(BarBydDefer.BOUND_MS + 2_000L, 2 * BarBydDefer.BOUND_MS, false);
        assertEquals(1, writes.size());
        look(true, false, 2 * BarBydDefer.BOUND_MS + 1_000L);
        runPosted();
        assertEquals("apply: margin for com.byd.avc", writes.get(1));
    }

    @Test
    public void theRestoreCapCountsFromTheRestoreNotFromAnEarlierWrite() {
        look(true, true, 0L);
        apply("steps aside for BYD's screen: reverse", 0L);
        look(true, false, 3_000L); // R -> D, the view up
        restore("launcher died", 30_000L);
        looksEverySecond(31_000L, 89_000L, false);
        assertEquals(Collections.emptyList(), writes);
        look(true, false, 90_000L);
        runPosted();
        assertEquals(Collections.singletonList("restore: launcher died"), writes);
        assertEquals(BarBydDefer.BY_RESTORE_CAP, defer.takenBy());
    }

    @Test
    public void aBarBackUpBeforeTheCapWaitsForTheViewInstead() {
        look(true, false, 0L);
        restore("launcher not answering for 6 s", 0L);
        apply("bar up", 30_000L); // the launcher answers again: the latest is an apply, no cap
        looksEverySecond(31_000L, 400_000L, false);
        assertEquals(Collections.emptyList(), writes);
        restore("launcher died", 401_000L); // and a restore again: its own minute from now
        looksEverySecond(402_000L, 460_000L, false);
        assertEquals(Collections.emptyList(), writes);
        look(true, false, 461_000L);
        runPosted();
        assertEquals(Collections.singletonList("restore: launcher died"), writes);
    }

    @Test
    public void rNeverForcesAWriteBothClocksCountFromTheEndOfR() {
        look(true, true, 0L);
        restore("launcher died", 1_000L);
        looksEverySecond(2_000L, 150_000L, true); // a long R
        assertEquals("never in R", Collections.emptyList(), writes);
        looksEverySecond(151_000L, 209_000L, false); // R ended at 150 s; BYD's view still up
        assertEquals(Collections.emptyList(), writes);
        look(true, false, 210_000L);
        runPosted();
        assertEquals(Collections.singletonList("restore: launcher died"), writes);

        // An apply through an R longer than the bound: its ten minutes count from R's end too.
        apply("bar up", 211_000L);
        looksEverySecond(212_000L, 212_000L + BarBydDefer.BOUND_MS, true);
        looksEverySecond(213_000L + BarBydDefer.BOUND_MS, 211_000L + 2 * BarBydDefer.BOUND_MS, false);
        assertEquals(1, writes.size());
        look(true, false, 212_000L + 2 * BarBydDefer.BOUND_MS);
        runPosted();
        assertEquals("apply: bar up", writes.get(1));
    }

    @Test
    public void aWriteALimitLetThroughIsNotRepeatedWhenAnotherWentFirst() {
        look(true, false, 0L);
        restore("launcher died", 0L);
        look(true, false, BarBydDefer.RESTORE_CAP_MS);
        assertTrue(flushPosted);
        restore("turned off", BarBydDefer.RESTORE_CAP_MS); // goes: the cap lets writes through until the flush runs
        runPosted();
        assertEquals(Collections.singletonList("restore: turned off"), writes);
    }

    @Test
    public void aStaleRDoesNotCountOnlyAFreshReading() {
        int unavailable = Integer.MIN_VALUE;
        assertTrue(BarNativeScreens.freshReverse(-1, GearMonitor.GEAR_R));
        assertFalse("the monitor's reading went stale", BarNativeScreens.freshReverse(-1, unavailable));
        assertFalse(BarNativeScreens.freshReverse(-1, GearMonitor.GEAR_D));
        assertTrue("a debug build's scripted gear first", BarNativeScreens.freshReverse(GearMonitor.GEAR_R,
                GearMonitor.GEAR_D));
        assertFalse(BarNativeScreens.freshReverse(GearMonitor.GEAR_P, GearMonitor.GEAR_R));
    }

    // ── The log ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void eachReasonIsSaidOncePerHold() {
        look(true, true, 0L);
        apply("steps aside for BYD's screen: reverse", 0L);
        apply("auto-hide off", 100L);
        apply("auto-hide off", 200L);
        apply("auto-hide on", 300L);
        apply("auto-hide off", 400L); // another reason came between: said again
        assertEquals(java.util.Arrays.asList("steps aside for BYD's screen: reverse", "auto-hide off",
                "auto-hide on", "auto-hide off"), said);
        look(false, false, 5_000L);
        runPosted();
        said.clear();
        look(true, false, 6_000L);
        apply("auto-hide off", 6_000L);
        assertEquals("a new hold says it again", Collections.singletonList("auto-hide off"), said);
    }
}
