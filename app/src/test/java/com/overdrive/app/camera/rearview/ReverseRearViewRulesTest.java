package com.overdrive.app.camera.rearview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.camera.rearview.ReverseRearViewRules.Look;
import com.overdrive.app.camera.rearview.ReverseRearViewRules.Verdict;

import org.junit.Test;

/** When the rear view in reverse (#2204) may be on the screen. */
public class ReverseRearViewRulesTest {
    private final ReverseRearViewRules rules = new ReverseRearViewRules();
    private final Look look = new Look();
    private long now = 100_000L;

    public ReverseRearViewRulesTest() {
        look.on = true;
        look.ready = true;
    }

    /** {@code ms} of looks every 150 ms while the camera delivers {@code fps}. */
    private Verdict run(long ms, int fps) {
        Verdict v = null;
        for (long end = now + ms; now < end; ) {
            now += 150L;
            if (fps > 0) {
                long frames = now * fps / 1000L;
                if (frames != look.frames) {
                    look.frames = frames;
                    look.lastFrameAt = now;
                }
            }
            v = rules.decide(now, look);
        }
        return v;
    }

    private void shiftIntoR() {
        rules.gear(true, now);
    }

    @Test
    public void nothingShowsOutsideR() {
        look.bydSince = now;   // BYD's 360 view is up while driving
        assertEquals(Verdict.NOT_IN_R, run(5_000L, 15));
        assertFalse(rules.wantsFrames());
    }

    @Test
    public void bydsViewComesFirst() {
        run(1_000L, 15);
        shiftIntoR();
        assertEquals(Verdict.BYD_FIRST, run(900L, 15));
        look.bydSince = now;
        assertEquals(Verdict.BYD_FIRST, run(300L, 15));
        assertEquals(Verdict.SHOW, run(300L, 15));
    }

    @Test
    public void aViewThatWasUpBeforeRStillGetsItsTime() {
        look.bydSince = now - 60_000L;
        run(1_000L, 15);
        shiftIntoR();
        assertEquals(Verdict.BYD_FIRST, run(300L, 15));
        assertEquals(Verdict.SHOW, run(300L, 15));
    }

    @Test
    public void withoutBydsViewItWaitsLonger() {
        run(1_000L, 15);
        shiftIntoR();
        assertEquals(Verdict.BYD_FIRST, run(2_400L, 15));
        assertEquals(Verdict.SHOW, run(300L, 15));
    }

    @Test
    public void leavingRHidesItAtOnceAndTheNextRStartsOver() {
        shown();
        rules.gear(false, now);
        assertEquals(Verdict.NOT_IN_R, rules.decide(now, look));
        assertFalse(rules.wantsFrames());
        look.bydSince = -1L;
        shiftIntoR();
        assertEquals(Verdict.BYD_FIRST, run(600L, 15));
    }

    @Test
    public void aFrozenPictureGoesAndAMovingOneComesBack() {
        shown();
        assertEquals("a late frame is no reason to blink", Verdict.SHOW, run(750L, 0));
        assertEquals(Verdict.NO_PICTURE, run(300L, 0));
        assertEquals("one frame is not a moving picture yet", Verdict.NO_PICTURE, run(150L, 7));
        assertEquals(Verdict.SHOW, run(900L, 15));
    }

    @Test
    public void aFrameASecondIsNoPicture() {
        run(1_000L, 1);
        shiftIntoR();
        look.bydSince = now;
        assertEquals(Verdict.NO_PICTURE, run(5_000L, 1));
        assertTrue("so the camera is asked for more", rules.wantsFrames());
        assertEquals(Verdict.SHOW, run(1_000L, 15));
    }

    @Test
    public void theMonitoringRateIsEnough() {
        run(1_000L, 8);
        shiftIntoR();
        look.bydSince = now;
        assertEquals(Verdict.SHOW, run(900L, 8));
    }

    @Test
    public void anotherCardOnTheScreenGoesFirst() {
        shown();
        look.covered = true;
        assertEquals(Verdict.COVERED, run(150L, 15));
        look.covered = false;
        assertEquals(Verdict.SHOW, run(600L, 15));
    }

    @Test
    public void turnedOffOrWithoutALayerNothingShows() {
        shown();
        look.on = false;
        assertEquals(Verdict.OFF, run(150L, 15));
        look.on = true;
        look.ready = false;
        assertEquals(Verdict.NO_PICTURE, run(3_000L, 15));
    }

    private void shown() {
        run(1_000L, 15);
        shiftIntoR();
        look.bydSince = now;
        assertEquals(Verdict.SHOW, run(900L, 15));
    }
}
