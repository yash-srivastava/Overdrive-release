package com.overdrive.app.keygrab;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.keygrab.KeyFlow.Verdict;

import org.junit.Test;

public class KeyFlowTest {

    private static final int RAW = 115;
    private static final long GRAB = 1_000;

    /** decide + done, as the loop does; {@code appConsumes} is the app's answer for ASK. */
    private static Verdict step(KeyFlow f, int value, long t, long now, boolean bound, boolean appConsumes) {
        Verdict v = f.decide(RAW, value, t, now, bound);
        boolean forwarded = v == Verdict.FORWARD || v == Verdict.TELL_AND_FORWARD
                || (v == Verdict.ASK && !appConsumes);
        f.done(RAW, value, v, forwarded);
        return v;
    }

    @Test
    public void eventsBeforeTheGrabAreDropped() {
        KeyFlow f = new KeyFlow(GRAB);
        assertEquals(Verdict.DROP, f.decide(RAW, 1, GRAB - 1, GRAB + 10, true));
        assertEquals(Verdict.DROP, f.decide(RAW, 0, GRAB - 1, GRAB + 10, false));
    }

    @Test
    public void unboundKeysPassWithoutAskingTheApp() {
        KeyFlow f = new KeyFlow(GRAB);
        assertEquals(Verdict.FORWARD, step(f, 1, 2_000, 2_010, false, false));
        assertEquals(Verdict.FORWARD, step(f, 0, 2_100, 2_110, false, false));
    }

    @Test
    public void upOfAForwardedDownIsAlwaysForwarded() {
        KeyFlow f = new KeyFlow(GRAB);
        // The app passed the DOWN (or its answer came too late and the daemon passed it).
        assertEquals(Verdict.ASK, step(f, 1, 2_000, 2_010, true, false));
        // Repeats and the UP go out whatever the app would answer; the app is only told.
        assertEquals(Verdict.TELL_AND_FORWARD, step(f, 2, 2_400, 2_410, true, true));
        assertEquals(Verdict.TELL_AND_FORWARD, step(f, 0, 2_600, 5_000, true, true));
    }

    @Test
    public void consumedDownKeepsItsRepeatsAndUpFromAndroid() {
        KeyFlow f = new KeyFlow(GRAB);
        assertEquals(Verdict.ASK, step(f, 1, 2_000, 2_010, true, true));
        // Whatever the app answers (or a late answer read as pass), the UP is only told.
        assertEquals(Verdict.TELL, step(f, 2, 2_400, 2_410, true, false));
        assertEquals(Verdict.TELL, step(f, 0, 2_500, 2_510, true, false));
        // A fresh press starts over.
        assertEquals(Verdict.FORWARD, step(f, 1, 3_000, 3_010, false, false));
    }

    @Test
    public void staleDownIsDroppedWithItsUp() {
        KeyFlow f = new KeyFlow(GRAB);
        long late = 2_000 + KeyFlow.MAX_AGE_MS + 1;
        assertEquals(Verdict.DROP, step(f, 1, 2_000, late, true, false));
        assertEquals(Verdict.DROP, step(f, 2, 2_050, late, true, false));
        assertEquals(Verdict.DROP, step(f, 0, 2_100, late, true, false));
    }

    @Test
    public void downWithinTheAgeLimitIsKept() {
        KeyFlow f = new KeyFlow(GRAB);
        assertEquals(Verdict.FORWARD, step(f, 1, 2_000, 2_000 + KeyFlow.MAX_AGE_MS, false, false));
    }

    @Test
    public void upWithNoDownSeenIsForwarded() {
        // Pressed before the grab, released after it: Android saw the DOWN, so it needs the UP.
        KeyFlow f = new KeyFlow(GRAB);
        assertEquals(Verdict.FORWARD, step(f, 0, 2_000, 2_010, true, true));
    }
}
