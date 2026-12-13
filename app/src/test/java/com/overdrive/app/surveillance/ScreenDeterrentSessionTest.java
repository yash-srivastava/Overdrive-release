package com.overdrive.app.surveillance;

import static com.overdrive.app.surveillance.ScreenDeterrentSession.EXTENDED;
import static com.overdrive.app.surveillance.ScreenDeterrentSession.OFF;
import static com.overdrive.app.surveillance.ScreenDeterrentSession.STARTED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/** Session transitions of the motion screen warning, driven by a fake clock (ms). */
public class ScreenDeterrentSessionTest {

    private final AtomicBoolean inFlight = new AtomicBoolean();
    private final AtomicLong deadline = new AtomicLong();
    private final ScreenDeterrentSession session = new ScreenDeterrentSession(inFlight, deadline);
    private long tail = 8_000;

    /** One motion call the way ScreenDeterrent makes it; a started session is drawn at once. */
    private int motion(long now) {
        session.noteMotion(now, tail);
        int result = session.request(now, tail);
        if (result == STARTED) session.drawn();
        return result;
    }

    /** One motion call whose session never gets a frame on the screen. */
    private int motionNeverDrawn(long now) {
        session.noteMotion(now, tail);
        return session.request(now, tail);
    }

    /** What the render thread's cleanup does: record the end, then release the claim. */
    private void teardown(long now, boolean natural) {
        session.ended(now, natural);
        deadline.set(0);
        inFlight.set(false);
    }

    private void motionEverySecond(long from, long to, int expected) {
        for (long t = from; t <= to; t += 1_000) assertEquals("at " + t, expected, motion(t));
    }

    @Test
    public void sessionEndedByTheCapStaysBlockedWhileMotionContinues() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(0));
        motionEverySecond(1_000, 9_000, EXTENDED);
        assertEquals(10_000, deadline.get());
        teardown(10_000, true);
        motionEverySecond(10_000, 60_000, OFF);
        assertEquals("motion cleared for the tail", STARTED, motion(80_000));
    }

    @Test
    public void sessionThatEndsBeforeTheCapIsNotCapBlocked() {
        session.configure(60_000, 0);
        assertEquals(STARTED, motion(0));
        assertEquals(EXTENDED, motion(2_000));
        teardown(10_000, true);
        assertEquals(STARTED, motion(10_500));
    }

    @Test
    public void capReachedWithoutAnyFrameDoesNotBlockLaterWarnings() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motionNeverDrawn(0));
        for (long t = 1_000; t <= 9_000; t += 1_000) assertEquals(EXTENDED, motionNeverDrawn(t));
        // Input capture timed out: the session ends and nothing was ever shown.
        teardown(10_000, false);
        assertEquals(STARTED, motion(10_500));
    }

    @Test
    public void capReachedByANeverDrawnSessionThatEndsNaturallyDoesNotBlock() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motionNeverDrawn(0));
        motionEverySecond(1_000, 9_000, EXTENDED);
        teardown(10_000, true);
        assertEquals(STARTED, motion(10_500));
    }

    @Test
    public void dismissedSessionDoesNotBlockAfterTheCapWasApproached() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(0));
        motionEverySecond(1_000, 9_000, EXTENDED);
        teardown(9_800, false); // tap, force stop or ACC on
        assertEquals(STARTED, motion(10_000));
    }

    @Test
    public void sessionIsLiveFromStartUntilTeardown() {
        session.configure(60_000, 0);
        assertFalse("nothing claimed yet", session.isSessionLive(1_000));
        assertEquals(STARTED, motion(0));
        // Extension ticks keep the session live for as long as its deadline runs.
        for (long t = 1_000; t <= 7_000; t += 1_000) {
            assertEquals(EXTENDED, motion(t));
            assertTrue("live at " + t, session.isSessionLive(t));
        }
        // Motion stopped at 7 s: the tail keeps the warning (and the session) up
        // until the deadline, then it is no longer live.
        assertTrue(session.isSessionLive(9_000));
        assertFalse(session.isSessionLive(15_001));
        teardown(15_001, true);
        assertFalse(session.isSessionLive(15_001));
    }

    @Test
    public void manualPreviewSessionIsLiveToo() {
        session.configure(60_000, 0);
        session.beginPreview();
        inFlight.set(true);
        deadline.set(20_000);
        assertTrue("a preview lights the screen the same way", session.isSessionLive(1_000));
        teardown(20_000, false);
        assertFalse(session.isSessionLive(20_000));
    }

    @Test
    public void sessionStartingWithItsDeadlineAlreadyCappedStillBlocksTheRestart() {
        tail = 30_000;
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(1_000));
        assertEquals(11_000, deadline.get());
        teardown(11_000, true);
        motionEverySecond(12_000, 41_000, OFF);
        assertEquals(STARTED, motion(81_000));
    }

    @Test
    public void teardownRacingAMotionCallDoesNotBypassTheCooldown() {
        session.configure(0, 30_000);
        assertEquals(STARTED, motion(0));
        // The call saw the session open, then the render thread ended it and released the claim.
        session.afterSnapshot = () -> {
            session.afterSnapshot = null;
            teardown(20_100, true);
        };
        assertEquals(OFF, motion(20_000));
        assertFalse("claim released", inFlight.get());
        assertEquals("deadline cleared", 0, deadline.get());
        assertEquals(OFF, motion(30_000));
        assertEquals(STARTED, motion(51_000));
    }

    @Test
    public void teardownRacingAMotionCallDoesNotRestartACappedSession() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(0));
        motionEverySecond(1_000, 8_000, EXTENDED);
        session.afterSnapshot = () -> {
            session.afterSnapshot = null;
            teardown(10_000, true);
        };
        assertEquals(OFF, motion(9_500));
        assertFalse(inFlight.get());
        assertEquals(OFF, motion(10_500));
    }

    @Test
    public void switchingTheCapOffReleasesTheRestartBlock() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(0));
        motionEverySecond(1_000, 9_000, EXTENDED);
        teardown(10_000, true);
        assertEquals(OFF, motion(11_000));
        session.configure(0, 0);
        assertEquals(STARTED, motion(12_000));
    }

    @Test
    public void resetReleasesTheRestartBlock() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(0));
        motionEverySecond(1_000, 9_000, EXTENDED);
        teardown(10_000, true);
        assertEquals(OFF, motion(11_000));
        session.clearCapBlock();
        assertEquals(STARTED, motion(12_000));
    }

    @Test
    public void resetWhileACappedSessionIsEndingLeavesNoBlock() {
        session.configure(10_000, 0);
        assertEquals(STARTED, motion(0));
        motionEverySecond(1_000, 9_000, EXTENDED);
        session.clearCapBlock();
        teardown(10_000, true);
        assertEquals(STARTED, motion(11_000));
    }

    @Test
    public void motionDuringAPreviewNeverBlocksTheWarningAfterIt() {
        session.configure(10_000, 30_000);
        inFlight.set(true); // a manual preview holds the claim
        session.beginPreview();
        assertEquals(EXTENDED, motion(5_000));
        teardown(6_000, true);
        assertEquals("no pause and no block from a preview", STARTED, motion(6_100));
    }

    @Test
    public void motionDuringAPreviewIsBoundedFromNowNotFromAnOldSession() {
        tail = 30_000;
        session.configure(10_000, 0);
        inFlight.set(true);
        session.beginPreview();
        assertEquals(EXTENDED, motion(5_000));
        assertEquals(15_000, deadline.get());
    }

    @Test
    public void cooldownStartsWhenAShownWarningEnds() {
        session.configure(0, 30_000);
        assertEquals(STARTED, motion(0));
        teardown(8_000, true);
        assertEquals(OFF, motion(20_000));
        assertEquals(STARTED, motion(38_000));
    }

    @Test
    public void warningThatWasNeverShownStartsNoPause() {
        session.configure(0, 30_000);
        assertEquals(STARTED, motionNeverDrawn(0));
        teardown(1_000, false);
        assertEquals(STARTED, motion(1_500));
    }
}
