package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** panehealth: a shown pane that draws nothing of its app gets it back, one bounded step at a time. */
public class PaneHealTest {
    private static final long T0 = 100_000L;

    // ── The ladder ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void aBlankPaneGoesThroughEachStepInTurnThenStopsTrying() {
        PaneHeal h = new PaneHeal();
        assertFalse(h.active());
        // its window isn't even shown (Android stopped it behind the camera view): a short wait first
        long first = h.begin(T0, false, true);
        assertTrue(h.active());
        assertEquals(T0 + PaneHeal.WAIT_MS, first);
        assertEquals(PaneHeal.NONE, h.due(first - 1));
        assertEquals(PaneHeal.REWAKE, h.due(first));
        long t = first + PaneHeal.REWAKE_OFF_MS + PaneHeal.REWAKE_WAIT_MS;
        assertEquals(t, h.nextAt());
        assertEquals(PaneHeal.NONE, h.due(t - 1));
        assertEquals(PaneHeal.RESTART, h.due(t));
        t += PaneHeal.RESTART_WAIT_MS;
        assertEquals(PaneHeal.RELAUNCH, h.due(t));
        t += PaneHeal.RELAUNCH_WAIT_MS;
        assertEquals(PaneHeal.GIVE_UP, h.due(t));
        // nothing more: covered until it draws, no timer left
        assertEquals(-1L, h.nextAt());
        assertEquals(PaneHeal.NONE, h.due(t + 3_600_000L));
        assertTrue(h.active());
        assertEquals(PaneHeal.GIVE_UP, h.step());
        // the whole ladder is bounded: under a minute from the first blank look to the last step
        assertTrue(t - T0 < 60_000L);
    }

    @Test
    public void anAppWhoseWindowShowsButDrawsNothingYetGetsLongerAndTheGentleStepFirst() {
        // a map building its first picture after the view closed: not stopped and started again at once, which would
        // set that picture back to its beginning; its start again (no stop) comes first
        PaneHeal h = new PaneHeal();
        assertEquals(T0 + PaneHeal.WAIT_DRAWN_MS, h.begin(T0, true, true));
        assertTrue(PaneHeal.WAIT_DRAWN_MS > PaneHeal.WAIT_MS);
        assertEquals(PaneHeal.NONE, h.due(T0 + PaneHeal.WAIT_MS));
        assertEquals(PaneHeal.RESTART, h.due(T0 + PaneHeal.WAIT_DRAWN_MS));
        assertEquals(PaneHeal.REWAKE, h.due(h.nextAt()));
        assertEquals(PaneHeal.RELAUNCH, h.due(h.nextAt()));
        assertEquals(PaneHeal.GIVE_UP, h.due(h.nextAt()));
        // the next episode goes by its own window again
        h.end();
        h.begin(T0 + 3_600_000L, false, true);
        assertEquals(PaneHeal.REWAKE, h.due(h.nextAt()));
    }

    @Test
    public void aPhoneProjectionScreenIsOnlyWokenNeverStartedOrRelaunched() {
        PaneHeal h = new PaneHeal();
        long first = h.begin(T0, false, false);
        assertEquals(PaneHeal.REWAKE, h.due(first));
        assertEquals(PaneHeal.GIVE_UP, h.due(h.nextAt()));
        assertEquals(-1L, h.nextAt());
        h.end();
        h.begin(T0 + 60_000L, true, false);
        assertEquals(PaneHeal.REWAKE, h.due(h.nextAt()));
        assertEquals(PaneHeal.GIVE_UP, h.due(h.nextAt()));
    }

    @Test
    public void anAppIsRelaunchedAtMostOnceAWhile() {
        PaneHeal h = new PaneHeal();
        long t = climbToRelaunch(h, T0);
        assertEquals(PaneHeal.RELAUNCH, h.step());
        // it never drew; the pane hid and showed again: a new episode skips the relaunch
        h.end();
        long again = t + 60_000L;
        h.begin(again, false, true);
        assertEquals(PaneHeal.REWAKE, h.due(h.nextAt()));
        assertEquals(PaneHeal.RESTART, h.due(h.nextAt()));
        assertEquals(PaneHeal.GIVE_UP, h.due(h.nextAt()));
        // ten minutes on, it may be relaunched again
        h.end();
        long later = t + PaneHeal.RELAUNCH_EVERY_MS;
        h.begin(later, false, true);
        h.due(h.nextAt());
        h.due(h.nextAt());
        assertEquals(PaneHeal.RELAUNCH, h.due(h.nextAt()));
        // a new app put in the pane has its own budget
        h.forget();
        climbToRelaunch(h, later + 1_000L);
        assertEquals(PaneHeal.RELAUNCH, h.step());
    }

    /** Takes {@code h} from a blank look at {@code at} to its relaunch; returns when that was. */
    private static long climbToRelaunch(PaneHeal h, long at) {
        h.begin(at, false, true);
        assertEquals(PaneHeal.REWAKE, h.due(h.nextAt()));
        assertEquals(PaneHeal.RESTART, h.due(h.nextAt()));
        long t = h.nextAt();
        assertEquals(PaneHeal.RELAUNCH, h.due(t));
        return t;
    }

    @Test
    public void aFrameOfTheAppEndsTheEpisodeAtOnceAndSaysHowLongItRan() {
        PaneHeal h = new PaneHeal();
        h.begin(T0, false, true);
        h.due(h.nextAt()); // re-wake
        assertEquals(PaneHeal.REWAKE, h.step());
        assertEquals(4_200L, h.drew(T0 + 4_200L));
        assertFalse(h.active());
        assertEquals(-1L, h.nextAt());
        assertEquals(PaneHeal.NONE, h.step());
        // a frame with no episode running says nothing ran
        assertEquals(-1L, h.drew(T0 + 5_000L));
        assertEquals(PaneHeal.NONE, h.due(T0 + 99_000L));
    }

    @Test
    public void aSecondBlankLookWhileOneRunsChangesNothing() {
        PaneHeal h = new PaneHeal();
        long first = h.begin(T0, false, true);
        assertEquals(first, h.begin(T0 + 500L, true, true));
        assertEquals(T0, h.since());
    }

    @Test
    public void aPaneThatHidesStartsOverWhenItShows() {
        PaneHeal h = new PaneHeal();
        h.begin(T0, false, true);
        h.due(h.nextAt());
        h.end();
        assertFalse(h.active());
        assertEquals(PaneHeal.NONE, h.due(T0 + 60_000L));
        // shown again: from the first wait
        long first = h.begin(T0 + 70_000L, false, true);
        assertEquals(T0 + 70_000L + PaneHeal.WAIT_MS, first);
        assertEquals(PaneHeal.REWAKE, h.due(first));
    }

    @Test
    public void theStepsFollowEachOtherInOrder() {
        // its window not shown (Android stopped or hid it): the re-wake first
        assertEquals(PaneHeal.REWAKE, PaneHeal.following(PaneHeal.NONE, true, false, -1L, T0));
        assertEquals(PaneHeal.RESTART, PaneHeal.following(PaneHeal.REWAKE, true, false, -1L, T0));
        assertEquals(PaneHeal.RELAUNCH, PaneHeal.following(PaneHeal.RESTART, true, false, -1L, T0));
        assertEquals(PaneHeal.GIVE_UP, PaneHeal.following(PaneHeal.RESTART, true, false, T0 - 1_000L, T0));
        assertEquals(PaneHeal.GIVE_UP, PaneHeal.following(PaneHeal.RELAUNCH, true, false, -1L, T0));
        assertEquals(PaneHeal.GIVE_UP, PaneHeal.following(PaneHeal.GIVE_UP, true, false, -1L, T0));
        // its window shown, drawn empty: the gentle start first
        assertEquals(PaneHeal.RESTART, PaneHeal.following(PaneHeal.NONE, true, true, -1L, T0));
        assertEquals(PaneHeal.REWAKE, PaneHeal.following(PaneHeal.RESTART, true, true, -1L, T0));
        assertEquals(PaneHeal.RELAUNCH, PaneHeal.following(PaneHeal.REWAKE, true, true, -1L, T0));
        assertEquals(PaneHeal.GIVE_UP, PaneHeal.following(PaneHeal.REWAKE, true, true, T0 - 1_000L, T0));
        // a phone projection screen only wakes, whatever its window
        assertEquals(PaneHeal.REWAKE, PaneHeal.following(PaneHeal.NONE, false, true, -1L, T0));
        assertEquals(PaneHeal.GIVE_UP, PaneHeal.following(PaneHeal.REWAKE, false, false, -1L, T0));
        assertEquals("re-wake", PaneHeal.name(PaneHeal.REWAKE));
        assertEquals("start again", PaneHeal.name(PaneHeal.RESTART));
        assertEquals("relaunch", PaneHeal.name(PaneHeal.RELAUNCH));
        assertEquals("gave up", PaneHeal.name(PaneHeal.GIVE_UP));
        assertEquals("wait", PaneHeal.name(PaneHeal.NONE));
    }

    // ── Which showings are looked at ─────────────────────────────────────────────────────────────────────────────

    @Test
    public void aPaneBackAfterAWhileAwayIsLookedAt() {
        // a reverse manoeuvre, another app: what it draws may have changed meanwhile
        assertTrue(PaneHeal.checkOnShow(PaneHeal.CHECK_HIDDEN_MS, false));
        assertTrue(PaneHeal.checkOnShow(45_000L, false));
        // a layout switching, a theme change: no look
        assertFalse(PaneHeal.checkOnShow(PaneHeal.CHECK_HIDDEN_MS - 1, false));
        assertFalse(PaneHeal.checkOnShow(0L, false));
        // still covered (its last picture the backdrop alone), or a fresh output since the launcher left: always
        assertTrue(PaneHeal.checkOnShow(0L, true));
    }

    @Test
    public void aPaneComingBackIsOnlyWatchedAndLookedAtOnlyWhenItShowsTheBackdropAlone() {
        // a frame of its app at any point of the watch: all is well, at once, and nothing on screen changes
        assertEquals(PaneHeal.WATCH_PICTURE, PaneHeal.watchVerdict(1, true, 4L));
        assertEquals(PaneHeal.WATCH_PICTURE, PaneHeal.watchVerdict(9, true, PaneHeal.WATCH_MS + 50L));
        // the backdrop alone so far, or no frame yet: watched on through the moment
        assertEquals(PaneHeal.WATCH_MORE, PaneHeal.watchVerdict(3, false, PaneHeal.WATCH_MS - 1));
        assertEquals(PaneHeal.WATCH_MORE, PaneHeal.watchVerdict(0, false, 100L));
        // then looked at (the look with its own probe, which brings the app back); no frame at all: its window decides
        assertEquals(PaneHeal.WATCH_BARE, PaneHeal.watchVerdict(3, false, PaneHeal.WATCH_MS));
        assertEquals(PaneHeal.WATCH_NO_FRAME, PaneHeal.watchVerdict(0, false, PaneHeal.WATCH_MS));
        // a short grace: a healthy app's next frame is milliseconds away, a blank pane waits no longer than this
        assertTrue(PaneHeal.WATCH_MS >= 300L && PaneHeal.WATCH_MS <= 500L);
    }

    @Test
    public void aPaneDrawnInPartIsWatchedAgainThenReWokenOnceOnly() {
        // drawn in part: watched to the end of the moment (a whole frame may still come), then so answered
        assertEquals(PaneHeal.WATCH_MORE, PaneHeal.watchVerdict(1, false, true, PaneHeal.WATCH_MS - 1));
        assertEquals(PaneHeal.WATCH_PARTIAL, PaneHeal.watchVerdict(1, false, true, PaneHeal.WATCH_MS));
        assertEquals(PaneHeal.WATCH_PICTURE, PaneHeal.watchVerdict(2, true, true, 40L));
        // the backdrop alone as before
        assertEquals(PaneHeal.WATCH_BARE, PaneHeal.watchVerdict(3, false, false, PaneHeal.WATCH_MS));
        // watched again first, then one re-wake, then left as drawn
        assertEquals(PaneHeal.PART_LOOK, PaneHeal.partStep(1, false, true));
        assertEquals(PaneHeal.REWAKE, PaneHeal.partStep(2, false, true));
        assertEquals(PaneHeal.NONE, PaneHeal.partStep(3, true, true));
        // OverDrive Map, a phone's screen, or after a re-wake that didn't help: only watched
        assertEquals(PaneHeal.PART_LOOK, PaneHeal.partStep(1, false, false));
        assertEquals(PaneHeal.NONE, PaneHeal.partStep(2, false, false));
        // the second look gives the app a moment to finish drawing, no longer
        assertTrue(PaneHeal.PART_AGAIN_MS >= 1_000L && PaneHeal.PART_AGAIN_MS <= 3_000L);
    }

    @Test
    public void theViewClosingRightAfterTheShowingAddsNoSecondLook() {
        assertTrue(PaneHeal.checkAgain(-1L, T0));
        assertFalse(PaneHeal.checkAgain(T0, T0 + 900L));
        assertFalse(PaneHeal.checkAgain(T0, T0 + PaneHeal.CHECK_AGAIN_MS - 1));
        assertTrue(PaneHeal.checkAgain(T0, T0 + PaneHeal.CHECK_AGAIN_MS));
    }

    // ── panenav: held starts ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void aHeldStartIsAskedEverFurtherApartAndForLongerThanAReverse() {
        assertEquals(5_500L, PaneHeal.heldDelayMs(1));
        assertEquals(8_250L, PaneHeal.heldDelayMs(2));
        assertEquals(12_375L, PaneHeal.heldDelayMs(3));
        assertEquals(PaneHeal.HELD_MAX_MS, PaneHeal.heldDelayMs(4));
        assertEquals(PaneHeal.HELD_MAX_MS, PaneHeal.heldDelayMs(PaneHeal.HELD_TRIES));
        assertEquals(PaneHeal.HELD_MS, PaneHeal.heldDelayMs(0));
        long total = 0L;
        int tries = 0;
        while (PaneHeal.heldAgain(tries)) total += PaneHeal.heldDelayMs(++tries);
        assertEquals(PaneHeal.HELD_TRIES, tries);
        // six asks five seconds apart ran out in 33 s, under a camera view the car kept up for 42-63 s (2026-12-16/17)
        assertTrue(total > 120_000L);
        assertTrue(total < 200_000L);
        assertTrue(PaneHeal.heldAgain(PaneHeal.HELD_TRIES - 1));
        assertFalse(PaneHeal.heldAgain(PaneHeal.HELD_TRIES));
    }

    // ── The probes ───────────────────────────────────────────────────────────────────────────────────────────────

    private static final int CHECK = PaneLayers.PROBE_CHECK;
    private static final int MOVE = PaneLayers.PROBE_MOVE;

    private static int look(int kind, long ageMs, int frames, long lastFrameAgo, long contentAge, boolean bare,
            long awaitEnd) {
        long start = 10_000L;
        long now = start + ageMs;
        return PaneLayers.verdict(kind, now, start, start + PaneLayers.Probe.deadlineMs(kind), frames,
                frames == 0 ? 0L : now - lastFrameAgo, contentAge < 0 ? 0L : now - contentAge, bare,
                awaitEnd < 0 ? start + PaneLayers.AWAIT_MS : awaitEnd);
    }

    @Test
    public void aLookAtAPaneThatDrawsSettlesAtOnce() {
        // the frame composed as the probe took over has the app: one more, or 80 ms of a still app, and it settles
        assertEquals(PaneLayers.LOOK_AGAIN, look(CHECK, 20, 1, 4, 4, false, -1));
        assertEquals(PaneLayers.SETTLE, look(CHECK, 40, 2, 4, 30, false, -1));
        assertEquals(PaneLayers.SETTLE, look(CHECK, 100, 1, 90, 90, false, -1));
        // a dark app is no backdrop: it settles at the deadline as it stands
        assertEquals(PaneLayers.LOOK_AGAIN, look(CHECK, 500, 1, 490, -1, false, -1));
        assertEquals(PaneLayers.SETTLE, look(CHECK, 700, 1, 690, -1, false, -1));
    }

    @Test
    public void aLookThatFindsTheBackdropAloneWaitsAsLongAsTheAppIsBroughtBack() {
        assertEquals(PaneLayers.LOOK_AGAIN, look(CHECK, 600, 1, 590, -1, true, -1));
        assertEquals(PaneLayers.AWAIT_DRAWING, look(CHECK, 700, 1, 690, -1, true, -1));
        // as the pane brings it back, the wait has no end until its app draws
        assertEquals(PaneLayers.AWAIT_DRAWING, look(CHECK, 3_600_000, 1, 3_599_990, -1, true, Long.MAX_VALUE));
        assertEquals(PaneLayers.SETTLE, look(CHECK, 3_600_016, 2, 16, 16, false, Long.MAX_VALUE));
        // hidden meanwhile, the wait is bounded again (so the pane can park)
        assertEquals(PaneLayers.SETTLE, look(CHECK, 30_000, 1, 29_990, -1, true, 10_000L + 29_000L));
    }

    @Test
    public void anAppMovedHereShowsOnceItDrewNotOnItsFirstFrame() {
        // taken back, or a refused screen brought back: Android relaunches it here, the first frames the backdrop
        assertEquals(PaneLayers.LOOK_AGAIN, look(MOVE, 200, 4, 30, -1, true, -1));
        assertEquals(PaneLayers.LOOK_AGAIN, look(MOVE, 3_000, 9, 70, -1, true, -1));
        assertEquals(PaneLayers.SETTLE, look(MOVE, 1_200, 3, 16, 50, false, -1));
        assertEquals(PaneLayers.AWAIT_DRAWING, look(MOVE, 4_000, 9, 70, -1, true, -1));
        // a resize, as before, settles on its first quiet frame whatever it shows
        assertEquals(PaneLayers.SETTLE, look(PaneLayers.PROBE_RESIZE, 200, 4, 70, -1, true, -1));
    }

    @Test
    public void eachProbeLooksForAsLongAsItsKindNeeds() {
        assertEquals(6_000L, PaneLayers.Probe.deadlineMs(PaneLayers.PROBE_LAUNCH));
        assertEquals(4_000L, PaneLayers.Probe.deadlineMs(MOVE));
        assertEquals(1_500L, PaneLayers.Probe.deadlineMs(PaneLayers.PROBE_WAKE));
        assertEquals(700L, PaneLayers.Probe.deadlineMs(PaneLayers.PROBE_RESIZE));
        assertEquals(700L, PaneLayers.Probe.deadlineMs(CHECK));
    }

    // ── Why a pane shows nothing: the app's window ───────────────────────────────────────────────────────────────

    /** One window block as {@code dumpsys window <package>} prints it on Android 10 (the emulator, 2026-12-18). */
    private static String window(int display, boolean visible, boolean surface, String drawState) {
        return "  Window #0 Window{b518b87 u0 com.example.app/com.example.app.Main}:\n"
                + "    mDisplayId=" + display + " stackId=4 mSession=Session{56e4608 4147:u0a10118}\n"
                + "    mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fmt=TRANSPARENT\n"
                + "      fl=LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SPLIT_TOUCH HARDWARE_ACCELERATED\n"
                + "    mViewVisibility=0x0 mHaveFrame=true mObscured=false\n"
                + "    mHasSurface=" + surface + " isReadyForDisplay()=" + visible + " mWindowRemovalAllowed=false\n"
                + "    WindowStateAnimator{774e19e com.example.app/com.example.app.Main}:\n"
                + "      Surface: shown=" + surface + " layer=0 alpha=1.0 rect=(0.0,0.0) 1410 x 840\n"
                + "      mDrawState=" + drawState + "       mLastHidden=false\n"
                + "    isOnScreen=" + visible + "\n"
                + "    isVisible=" + visible + "\n";
    }

    private static final String HEAD = "WINDOW MANAGER WINDOWS (dumpsys window windows)\n";

    @Test
    public void theAppsWindowSaysWhyThePaneShowsNothing() {
        assertEquals(PaneWindows.WINDOW_DRAWN, PaneWindows.stateOn(HEAD + window(1, true, true, "HAS_DRAWN"), 1));
        assertEquals(PaneWindows.WINDOW_UNDRAWN,
                PaneWindows.stateOn(HEAD + window(1, true, true, "DRAW_PENDING"), 1));
        assertEquals(PaneWindows.WINDOW_HIDDEN, PaneWindows.stateOn(HEAD + window(1, false, false, "NO_SURFACE"), 1));
        assertEquals(PaneWindows.WINDOW_HIDDEN, PaneWindows.stateOn(HEAD + window(1, true, false, "NO_SURFACE"), 1));
        // its window on another display (the head unit), or none at all: nothing of it here
        assertEquals(PaneWindows.WINDOW_NONE, PaneWindows.stateOn(HEAD + window(0, true, true, "HAS_DRAWN"), 1));
        assertEquals(PaneWindows.WINDOW_NONE, PaneWindows.stateOn(HEAD, 1));
        // the best of its windows there counts (a dialog over a hidden one, say)
        assertEquals(PaneWindows.WINDOW_DRAWN, PaneWindows.stateOn(HEAD + window(1, false, false, "NO_SURFACE")
                + window(1, true, true, "HAS_DRAWN"), 1));
        // no dump: unknown, never "no window"
        assertEquals(PaneWindows.WINDOW_UNKNOWN, PaneWindows.stateOn(null, 1));
        assertEquals(PaneWindows.WINDOW_UNKNOWN, PaneWindows.stateOn(HEAD, -1));
        // the log names states, never a window's title
        for (int s = PaneWindows.WINDOW_UNKNOWN; s <= PaneWindows.WINDOW_DRAWN; s++) {
            assertFalse(PaneWindows.stateName(s).contains("com."));
        }
    }

    @Test
    public void aSecureWindowIsStillReadAsBefore() {
        String secure = window(1, true, true, "HAS_DRAWN")
                .replace("HARDWARE_ACCELERATED", "HARDWARE_ACCELERATED SECURE");
        assertEquals("com.example.app/com.example.app.Main", PaneWindows.secureOn(HEAD + secure, 1));
        assertEquals(null, PaneWindows.secureOn(HEAD + window(1, true, true, "HAS_DRAWN"), 1));
    }
}
