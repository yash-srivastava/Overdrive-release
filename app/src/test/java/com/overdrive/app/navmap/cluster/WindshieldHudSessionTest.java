package com.overdrive.app.navmap.cluster;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.Assert.*;

public class WindshieldHudSessionTest {
    private static final class FakeHud implements WindshieldHudSession.Hud {
        final List<String> calls = new ArrayList<>();
        boolean failConnect, failStop, failTurn;
        int focus;

        @Override public void connect() throws Exception {
            calls.add("connect");
            if (failConnect) throw new IllegalStateException("no HUD");
        }
        @Override public void naviState(int state) throws Exception {
            if (failStop && state == 4) { failStop = false; throw new IllegalStateException("transient"); }
            calls.add("navi:" + state);
        }
        @Override public void supplier(int supplier) { calls.add("supplier:" + supplier); }
        @Override public void distance(String text) { calls.add("dist:" + text); }
        @Override public void road(String name) { calls.add("road:" + name); }
        @Override public void turn(int icon, long metres) throws Exception {
            if (failTurn) throw new IllegalStateException("transient");
            calls.add("turn:" + icon + ":" + metres);
        }
        @Override public int mapFocus() { return focus; }

        int count(String call) {
            int found = 0;
            for (String value : calls) if (value.equals(call)) found++;
            return found;
        }

        String last() { return calls.get(calls.size() - 1); }
    }

    private static final class Task {
        final long at;
        final Runnable runnable;
        Task(long at, Runnable runnable) { this.at = at; this.runnable = runnable; }
    }

    private static final class FakeScheduler implements WindshieldHudSession.Scheduler {
        private final List<Task> tasks = new ArrayList<>();
        private long now;

        @Override public long now() { return now; }
        @Override public void later(Runnable task, long delayMs) { tasks.add(new Task(now + delayMs, task)); }
        @Override public void cancel(Runnable task) { tasks.removeIf(entry -> entry.runnable == task); }

        void advance(long millis) {
            long until = now + millis;
            while (true) {
                Task next = null;
                for (Iterator<Task> it = tasks.iterator(); it.hasNext(); ) {
                    Task entry = it.next();
                    if (entry.at <= until && (next == null || entry.at < next.at)) next = entry;
                }
                if (next == null) break;
                tasks.remove(next);
                now = next.at;
                next.runnable.run();
            }
            now = until;
        }
    }

    private static final class FakeMemory implements WindshieldHudSession.Memory {
        boolean shown;
        @Override public boolean shown() { return shown; }
        @Override public void shown(boolean value) { shown = value; }
    }

    private final FakeHud hud = new FakeHud();
    private final FakeScheduler scheduler = new FakeScheduler();
    private final FakeMemory memory = new FakeMemory();
    private final WindshieldHudSession session = new WindshieldHudSession(hud, scheduler, memory);

    /** The first turn of a trip, before any connect wait has elapsed. */
    private void showMain() { session.show(3, 350, "Main St"); }

    /** The same turn after the connect wait and the start gap. */
    private void openMain() { showMain(); scheduler.advance(3_220); }

    @Test public void nothingSentBeforeTheConnectWait() {
        assertTrue(session.show(3, 350, "Main St"));
        assertEquals("connect", hud.calls.get(0));
        scheduler.advance(2_999);
        assertEquals(1, hud.calls.size());
        scheduler.advance(1);
        assertEquals("navi:2", hud.calls.get(1));
        assertEquals("supplier:10", hud.calls.get(2));
    }

    @Test public void startCallsThenTheUpdateAfterTheGap() {
        showMain();
        scheduler.advance(3_000);
        assertEquals(3, hud.calls.size());
        scheduler.advance(219);
        assertEquals(3, hud.calls.size());
        scheduler.advance(1);
        assertEquals("dist:350 m", hud.calls.get(3));
        assertEquals("road:Main St", hud.calls.get(4));
        assertEquals("turn:3:350", hud.calls.get(5));
    }

    @Test public void latestTurnWinsWhileConnecting() {
        showMain();
        scheduler.advance(1_000);
        session.show(5, 120, "Second St");
        scheduler.advance(2_220);
        assertEquals(1, hud.count("connect"));
        assertFalse(hud.calls.contains("turn:3:350"));
        assertEquals("turn:5:120", hud.last());
    }

    @Test public void resendsTheLastTurnEveryTwoSeconds() {
        openMain();
        assertEquals(1, hud.count("turn:3:350"));
        scheduler.advance(2_000);
        assertEquals(2, hud.count("turn:3:350"));
        scheduler.advance(2_000);
        assertEquals(3, hud.count("turn:3:350"));
    }

    @Test public void clearsItselfAfterTwoHundredSecondsWithoutATurn() {
        showMain();
        scheduler.advance(199_999);
        assertEquals(0, hud.count("navi:4"));
        scheduler.advance(1);
        assertEquals(1, hud.count("navi:4"));
        assertTrue(hud.calls.contains("supplier:0"));
    }

    @Test public void clearWhileConnectingSendsNoTurn() {
        showMain();
        scheduler.advance(1_000);
        session.clear();
        scheduler.advance(205_000);
        assertEquals(0, hud.count("navi:2"));
        assertEquals(0, hud.count("turn:3:350"));
        assertEquals(1, hud.count("navi:4"));
    }

    @Test public void clearInAFreshSessionStillStopsTheHud() {
        session.clear();
        assertEquals("connect", hud.calls.get(0));
        scheduler.advance(2_999);
        assertEquals(0, hud.count("navi:4"));
        scheduler.advance(1);
        assertEquals(1, hud.count("navi:4"));
        assertEquals(1, hud.count("supplier:0"));
    }

    @Test public void showAfterAnEarlyClearShowsTheTurn() {
        session.clear();
        session.show(4, 90, "Old Rd");
        scheduler.advance(3_220);
        assertFalse(hud.calls.contains("navi:4"));
        assertEquals("turn:4:90", hud.last());
    }

    @Test public void secondStopCallIsSentWhenTheFirstThrows() {
        hud.failStop = true;
        session.clear();
        scheduler.advance(3_000);
        assertEquals(1, hud.count("supplier:0"));
    }

    @Test public void connectFailureReturnsFalseAndWaitsSixtySeconds() {
        hud.failConnect = true;
        assertFalse(session.show(3, 350, "Main St"));
        scheduler.advance(59_999);
        assertFalse(session.show(3, 350, "Main St"));
        assertEquals(1, hud.count("connect"));
        scheduler.advance(1);
        hud.failConnect = false;
        assertTrue(session.show(3, 350, "Main St"));
        assertEquals(2, hud.count("connect"));
    }

    @Test public void distanceTextUsesMetresBelowAKilometre() {
        assertEquals("0 m", WindshieldHudSession.distanceText(0));
        assertEquals("999 m", WindshieldHudSession.distanceText(999));
        assertEquals("1.0 km", WindshieldHudSession.distanceText(1000));
        assertEquals("12.3 km", WindshieldHudSession.distanceText(12340));
    }

    @Test public void hudIconMapsEachCanIconFamily() {
        assertEquals(1, icon(1));
        assertEquals(2, icon(2));
        assertEquals(3, icon(3));   // slight left
        assertEquals(59, icon(4));  // keep left
        assertEquals(4, icon(5));   // slight right
        assertEquals(60, icon(6));  // keep right
        assertEquals(5, icon(7));   // sharp left
        assertEquals(6, icon(8));   // sharp right
        assertEquals(7, icon(9));   // U-turn left
        assertEquals(14, icon(10)); // U-turn right
        assertEquals(53, icon(13)); // exit right
        assertEquals(51, icon(14)); // exit left
        assertEquals(12, icon(48)); // arrival
        assertEquals(18, icon(27)); // roundabout exit
        assertEquals(8, icon(0));   // straight on
    }

    @Test public void hudIconPrefersTheNavigatorOverride() {
        ClusterGuidanceFrame frame = new ClusterGuidanceFrame(
                "roadsense", 15, 100, "", 100, 10, 0, 0, 47);
        assertEquals(47, frame.hudIcon());
    }

    @Test public void hudIconCallsAFerryAFerry() {
        assertEquals(58, new ClusterGuidanceFrame("roadsense", 28, 100, "", 100, 10, 0).hudIcon());
        // An explicit CAN icon still wins over the ferry picture.
        assertEquals(4, new ClusterGuidanceFrame("roadsense", 28, 100, "", 100, 10, 0, 5).hudIcon());
    }

    @Test public void hudIconRejectsAnImpossibleOverride() {
        try {
            new ClusterGuidanceFrame("roadsense", 15, 100, "", 100, 10, 0, 0, -1);
            fail("accepted -1");
        } catch (IllegalArgumentException expected) { }
        try {
            new ClusterGuidanceFrame("roadsense", 15, 100, "", 100, 10, 0, 0, 63);
            fail("accepted 63");
        } catch (IllegalArgumentException expected) { }
    }

    @Test public void hudRoundaboutIconBucketsEveryTurnBothSides() {
        // Traffic on the left (clockwise): left turns are the short way round.
        assertEquals(22, ClusterGuidanceFrame.hudRoundaboutIcon(0f, true));
        assertEquals(45, ClusterGuidanceFrame.hudRoundaboutIcon(-40f, true));
        assertEquals(47, ClusterGuidanceFrame.hudRoundaboutIcon(40f, true));
        assertEquals(20, ClusterGuidanceFrame.hudRoundaboutIcon(-90f, true));
        assertEquals(21, ClusterGuidanceFrame.hudRoundaboutIcon(90f, true));
        assertEquals(44, ClusterGuidanceFrame.hudRoundaboutIcon(-135f, true));
        assertEquals(46, ClusterGuidanceFrame.hudRoundaboutIcon(135f, true));
        assertEquals(23, ClusterGuidanceFrame.hudRoundaboutIcon(-180f, true));
        assertEquals(23, ClusterGuidanceFrame.hudRoundaboutIcon(180f, true));
        // Traffic on the right (counter-clockwise).
        assertEquals(18, ClusterGuidanceFrame.hudRoundaboutIcon(0f, false));
        assertEquals(62, ClusterGuidanceFrame.hudRoundaboutIcon(40f, false));
        assertEquals(16, ClusterGuidanceFrame.hudRoundaboutIcon(-40f, false));
        assertEquals(17, ClusterGuidanceFrame.hudRoundaboutIcon(90f, false));
        assertEquals(16, ClusterGuidanceFrame.hudRoundaboutIcon(-90f, false));
        assertEquals(61, ClusterGuidanceFrame.hudRoundaboutIcon(135f, false));
        assertEquals(16, ClusterGuidanceFrame.hudRoundaboutIcon(-135f, false));
        assertEquals(19, ClusterGuidanceFrame.hudRoundaboutIcon(180f, false));
        assertEquals(19, ClusterGuidanceFrame.hudRoundaboutIcon(-180f, false));
        assertEquals(18, ClusterGuidanceFrame.hudRoundaboutIcon(Float.NaN, false));
        assertEquals(22, ClusterGuidanceFrame.hudRoundaboutIcon(Float.NaN, true));
    }

    @Test public void roundaboutExitAngleGuessesFromTheExitNumber() {
        assertEquals(20, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(1, true), true));
        assertEquals(22, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(2, true), true));
        assertEquals(21, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(3, true), true));
        assertEquals(17, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(1, false), false));
        assertEquals(18, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(2, false), false));
        assertEquals(16, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(3, false), false));
        assertEquals(22, ClusterGuidanceFrame.hudRoundaboutIcon(
                ClusterGuidanceFrame.roundaboutExitAngle(0, true), true));
    }

    @Test public void framesInsideTheStartGapStillShowAndOpenOnce() {
        showMain();
        scheduler.advance(3_050);
        session.show(5, 120, "Second St");
        scheduler.advance(50);
        session.show(6, 80, "Third St");
        scheduler.advance(120);
        assertEquals(1, hud.count("navi:2"));
        assertEquals(1, hud.count("connect"));
        assertEquals("turn:6:80", hud.last());
        assertFalse(hud.calls.contains("turn:3:350"));
    }

    @Test public void idleClearStillRunsAfterAnUpdateThrew() {
        hud.failTurn = true;
        showMain();
        scheduler.advance(3_220);
        assertFalse(hud.calls.contains("turn:3:350"));
        scheduler.advance(199_999);
        assertEquals(0, hud.count("navi:4"));
        scheduler.advance(1);
        assertEquals(1, hud.count("navi:4"));
        assertFalse(memory.shown);
    }

    @Test public void restoreStopsWhenTheFlagSaysAShowWasLeftBehind() {
        memory.shown = true;
        session.restore();
        assertEquals("connect", hud.calls.get(0));
        scheduler.advance(3_000);
        assertEquals(1, hud.count("navi:4"));
        assertFalse(memory.shown);
    }

    @Test public void restoreSendsNothingWhenNothingWasShown() {
        session.restore();
        scheduler.advance(5_000);
        assertTrue(hud.calls.isEmpty());
    }

    @Test public void aShowRightAfterRestoreCancelsTheStop() {
        memory.shown = true;
        session.restore();
        session.show(4, 90, "Old Rd");
        scheduler.advance(3_220);
        assertEquals(0, hud.count("navi:4"));
        assertEquals("turn:4:90", hud.last());
    }

    @Test public void theShownFlagFollowsTheHud() {
        showMain();
        scheduler.advance(3_000);
        assertTrue(memory.shown);
        session.clear();
        assertFalse(memory.shown);
    }

    // The car drops the HUD arrow when the cluster map comes up; stop and start gets it back.

    @Test public void aMapComingUpOpensTheHudAgain() {
        openMain();
        hud.focus = 1;
        scheduler.advance(2_000); // the resend reads the setting
        scheduler.advance(2_000); // the settle wait
        assertEquals(1, hud.count("navi:4"));
        assertEquals(1, hud.count("navi:2"));
        scheduler.advance(1_000);
        assertEquals(2, hud.count("navi:2"));
        scheduler.advance(220);
        assertEquals("turn:3:350", hud.last());
    }

    @Test public void aMapAlreadyUpDoesNotReopen() {
        hud.focus = 1;
        openMain();
        scheduler.advance(60_000);
        assertEquals(0, hud.count("navi:4"));
    }

    @Test public void aMapGoingAwayDoesNotReopen() {
        hud.focus = 1;
        openMain();
        hud.focus = 0;
        scheduler.advance(60_000);
        assertEquals(0, hud.count("navi:4"));
    }

    @Test public void aTurnDuringThePauseIsTheOneShown() {
        openMain();
        hud.focus = 1;
        scheduler.advance(2_000);
        scheduler.advance(2_000); // the stop is out, the start waits a further second
        session.show(5, 120, "Second St");
        assertFalse(hud.calls.contains("turn:5:120"));
        assertEquals("supplier:0", hud.last());
        scheduler.advance(1_000); // the pause ends, but the start gap is still to come
        assertEquals(2, hud.count("navi:2"));
        assertFalse(hud.calls.contains("turn:5:120"));
        scheduler.advance(220);
        assertEquals("turn:5:120", hud.last());
    }

    @Test public void clearBeforeTheReopenStaysCleared() {
        openMain();
        hud.focus = 1;
        scheduler.advance(2_000); // detected, the reopen is pending
        session.clear();
        scheduler.advance(60_000);
        assertEquals(1, hud.count("navi:2"));
        assertEquals(1, hud.count("navi:4"));
    }

    @Test public void aFlickeringMapReopensAtMostEveryThirtySeconds() {
        openMain();
        for (int step = 0; step < 30; step++) {
            hud.focus = step % 2 == 0 ? 1 : 0;
            scheduler.advance(2_000);
        }
        int stops = hud.count("navi:4");
        assertTrue("stops: " + stops, stops >= 1 && stops <= 3);
    }

    private static int icon(int override) {
        return new ClusterGuidanceFrame("roadsense", 30, 100, "", 100, 10, 0, override).hudIcon();
    }
}
