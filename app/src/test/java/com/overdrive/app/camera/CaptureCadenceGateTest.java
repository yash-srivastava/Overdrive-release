package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class CaptureCadenceGateTest {

    private static final long SRC_NS = 33_333_333L;  // 30 fps camera

    /** Gaps (ms, rounded) between admitted frames over {@code frames} camera frames. */
    private static List<Long> gaps(CaptureCadenceGate gate, int fps, int frames, long jitterNs) {
        List<Long> out = new ArrayList<>();
        long last = -1;
        for (int i = 0; i < frames; i++) {
            long t = 1_000_000_000L + i * SRC_NS + ((i % 2 == 0) ? jitterNs : -jitterNs);
            if (gate.admit(t, fps)) {
                if (last >= 0) out.add(Math.round((t - last) / 1e6));
                last = t;
            }
        }
        return out;
    }

    @Test
    public void fifteenFromThirtyKeepsEverySecondFrame() {
        for (long gap : gaps(new CaptureCadenceGate(), 15, 300, 0)) {
            assertEquals(67, gap);
        }
    }

    @Test
    public void fifteenStaysEvenWithPickupJitter() {
        for (long gap : gaps(new CaptureCadenceGate(), 15, 300, 8_000_000L)) {
            assertTrue("gap " + gap, gap >= 51 && gap <= 83);
        }
    }

    @Test
    public void eightFromThirtyOnlyUsesThreeAndFourFrameGaps() {
        List<Long> g = gaps(new CaptureCadenceGate(), 8, 600, 0);
        for (long gap : g) {
            assertTrue("gap " + gap, gap == 100 || gap == 133);
        }
        double avg = g.stream().mapToLong(Long::longValue).average().orElse(0);
        assertEquals(125.0, avg, 2.0);
    }

    @Test
    public void twentyFiveDropsOneInSix() {
        CaptureCadenceGate gate = new CaptureCadenceGate();
        List<Long> g = gaps(gate, 25, 600, 0);
        for (long gap : g) {
            assertTrue("gap " + gap, gap == 33 || gap == 67);
        }
        assertEquals(500, g.size() + 1, 2);
    }

    @Test
    public void ratesOutsideTheWindowPassThrough() {
        CaptureCadenceGate gate = new CaptureCadenceGate();
        assertFalse(CaptureCadenceGate.handles(5));
        assertFalse(CaptureCadenceGate.handles(30));
        assertTrue(CaptureCadenceGate.handles(8));
        assertEquals(299, gaps(gate, 5, 300, 0).size());
        assertEquals(299, gaps(gate, 30, 300, 0).size());
    }

    @Test
    public void missingCameraFramesResyncWithoutABurst() {
        CaptureCadenceGate gate = new CaptureCadenceGate();
        long t = 1_000_000_000L;
        assertTrue(gate.admit(t, 15));
        // 600 ms with no frames, then the stream resumes.
        t += 18 * SRC_NS;
        assertTrue(gate.admit(t, 15));
        assertFalse(gate.admit(t + SRC_NS, 15));
        assertTrue(gate.admit(t + 2 * SRC_NS, 15));
    }

    @Test
    public void skippedDueFrameCostsOneLongGapNotABurst() {
        CaptureCadenceGate gate = new CaptureCadenceGate();
        List<Long> g = new ArrayList<>();
        long last = -1;
        for (int i = 0; i < 300; i++) {
            if (i % 10 == 4) continue;  // the camera skips a frame that was due
            long t = 1_000_000_000L + i * SRC_NS;
            if (gate.admit(t, 15)) {
                if (last >= 0) g.add(Math.round((t - last) / 1e6));
                last = t;
            }
        }
        for (long gap : g) {
            assertTrue("gap " + gap, gap == 67 || gap == 100);
        }
        assertTrue(g.contains(100L));
    }

    @Test
    public void backwardsStampRestartsTheCadence() {
        CaptureCadenceGate gate = new CaptureCadenceGate();
        assertTrue(gate.admit(5_000_000_000L, 15));
        assertTrue(gate.admit(1_000_000_000L, 15));
        assertFalse(gate.admit(1_000_000_000L + SRC_NS, 15));
    }

    // ── camcadence: the grid stays through late frames where later ones can repay them ──────────────────────────

    /** A camera as BYD's HAL runs while driving: about 17 of 30 fps, gaps of one to five periods and a few stalls. */
    private static long[] lossyStream(long seed, int seconds) {
        java.util.Random r = new java.util.Random(seed);
        List<Long> out = new ArrayList<>();
        long tick = 0;
        while (tick < seconds * 30L) {
            double u = r.nextDouble();
            tick += u < 0.62 ? 1 : u < 0.82 ? 2 : u < 0.91 ? 3 : u < 0.96 ? 4 : u < 0.99 ? 5 : 9;
            out.add(1_000_000_000L + tick * SRC_NS + (r.nextInt(2001) - 1000) * 1000L);
        }
        long[] a = new long[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    /** {kept, shortest gap ms, longest gap ms} over {@code frames}. */
    private static long[] kept(CaptureCadenceGate gate, long[] frames, int fps) {
        long last = -1, min = Long.MAX_VALUE, max = 0, n = 0;
        for (long t : frames) {
            if (!gate.admit(t, fps)) continue;
            if (last >= 0) {
                min = Math.min(min, t - last);
                max = Math.max(max, t - last);
            }
            last = t;
            n++;
        }
        return new long[] {n, min / 1_000_000L, max / 1_000_000L};
    }

    @Test
    public void eightFpsFromALossyCameraKeepsItsGridAndNeverBunches() {
        // #1782 restarted the cadence from every late frame: about 6.8 fps from such a camera
        for (long seed : new long[] {1, 2, 3, 7, 42}) {
            CaptureCadenceGate gate = new CaptureCadenceGate();
            long[] k = kept(gate, lossyStream(seed, 60), 8);
            assertTrue("seed " + seed + ": " + k[0] + " frames", k[0] >= 7.4 * 60);
            assertTrue("seed " + seed + ": shortest " + k[1] + " ms", k[1] >= 93);
            assertTrue("seed " + seed + ": longest " + k[2] + " ms", k[2] <= 405);
            assertTrue(gate.drainCounts()[2] > 0);
        }
    }

    @Test
    public void fifteenFpsFromALossyCameraStaysAsBefore() {
        // the floor is a whole interval there: catching up would mean 33 ms gaps, so the cadence restarts as before
        for (long seed : new long[] {1, 2, 3, 7, 42}) {
            CaptureCadenceGate gate = new CaptureCadenceGate();
            long[] k = kept(gate, lossyStream(seed, 60), 15);
            assertTrue("seed " + seed + ": shortest " + k[1] + " ms", k[1] >= 50);
            assertTrue("seed " + seed + ": " + k[0] + " frames", k[0] >= 10.4 * 60);
            assertEquals(0L, gate.drainCounts()[2]);
        }
    }

    @Test
    public void onlyRatesWhereFramesAtTheFloorRepayLatenessKeepTheGrid() {
        assertTrue(CaptureCadenceGate.keepsGrid(8));   // a 100 ms gap where 125 is due repays 25 ms
        assertTrue(CaptureCadenceGate.keepsGrid(12));
        assertFalse(CaptureCadenceGate.keepsGrid(10)); // the floor rounds up to a whole interval
        assertFalse(CaptureCadenceGate.keepsGrid(15));
        assertFalse(CaptureCadenceGate.keepsGrid(20));
    }

    @Test
    public void aSkipAtEightFpsIsRepaidOnTarget() {
        // every 7th frame missing (a parked camera's single skips): 8 fps exactly, nothing under 100 ms
        CaptureCadenceGate gate = new CaptureCadenceGate();
        List<Long> g = new ArrayList<>();
        long last = -1;
        int n = 0;
        for (int i = 0; i < 300; i++) {
            if (i % 7 == 3) continue;
            long t = 1_000_000_000L + i * SRC_NS;
            if (!gate.admit(t, 8)) continue;
            if (last >= 0) g.add(Math.round((t - last) / 1e6));
            last = t;
            n++;
        }
        assertEquals(80, n);
        for (long gap : g) assertTrue("gap " + gap, gap >= 100 && gap <= 167);
    }

    @Test
    public void aStallAtEightFpsBringsNoBurst() {
        CaptureCadenceGate gate = new CaptureCadenceGate();
        long last = -1;
        for (int i = 0; i < 150; i++) {
            if (i >= 30 && i < 60) continue; // a second with no frames
            long t = 1_000_000_000L + i * SRC_NS;
            if (!gate.admit(t, 8)) continue;
            if (last >= 0) assertTrue("gap " + (t - last) / 1_000_000L, t - last >= 99_000_000L);
            last = t;
        }
    }

    // ── parked idle: under 8 fps the HAL limiter paces the camera, the recorder takes its frames here ──

    @Test
    public void theEarlyAllowanceNeverReachesAWholeCameraFrame() {
        for (int fps = 1; fps < CaptureCadenceGate.NATIVE_FPS; fps++) {
            long intervalNs = 1_000_000_000L / fps;
            long earlyNs = CaptureCadenceGate.earlyNs(intervalNs);
            assertTrue("fps " + fps, earlyNs < SRC_NS);
            if (fps >= CaptureCadenceGate.MIN_FPS) {
                // where the gate already ran (8-29 fps) the quarter interval is unchanged
                assertEquals("fps " + fps, intervalNs / 4L, earlyNs);
            } else {
                // a quarter is a camera frame or more here: capped a stamp wobble short of one
                assertTrue("fps " + fps, intervalNs / 4L >= SRC_NS);
                assertEquals("fps " + fps, SRC_NS - SRC_NS / 8L, earlyNs);
            }
        }
    }

    @Test
    public void fiveFromThirtyTakesNoFrameOneCameraFrameEarly() {
        // a quarter interval at 5 fps is 50 ms, more than a camera frame: the 167 ms frame used to pass
        CaptureCadenceGate gate = new CaptureCadenceGate();
        List<Long> g = new ArrayList<>();
        long last = -1;
        for (int i = 0; i < 300; i++) {
            long t = 1_000_000_000L + i * SRC_NS + ((i % 2 == 0) ? 1_500_000L : -1_500_000L);
            if (!gate.admitAnyRate(t, 5)) continue;
            if (last >= 0) g.add(Math.round((t - last) / 1e6));
            last = t;
        }
        assertEquals(49, g.size());
        for (long gap : g) assertEquals(200L, gap);
    }

    /**
     * BYD's limiter at a 5 fps ask, as a parked car logged it with the camera idle for two minutes:
     * frames 4, 5 or 6 camera periods apart (133:130, 167:446, 200:124), now and then 7 or 10
     * (233:5, 333:1), so about 6 fps, with a millisecond of stamp wobble.
     */
    private static long[] hal5Stream(long seed, int seconds) {
        java.util.Random r = new java.util.Random(seed);
        List<Long> out = new ArrayList<>();
        long tick = 0;
        while (tick < seconds * 30L) {
            int u = r.nextInt(706);
            tick += u < 130 ? 4 : u < 576 ? 5 : u < 700 ? 6 : u < 705 ? 7 : 10;
            out.add(1_000_000_000L + tick * SRC_NS + (r.nextInt(2001) - 1000) * 1000L);
        }
        long[] a = new long[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    @Test
    public void theParkedIdleRecorderKeepsItsFiveFpsSpacingOnTheHalFiveGaps() {
        for (long seed : new long[] {1, 2, 3, 7, 42}) {
            long[] frames = hal5Stream(seed, 120);
            long halMax = 0;
            for (int i = 1; i < frames.length; i++) halMax = Math.max(halMax, frames[i] - frames[i - 1]);
            CaptureCadenceGate gate = new CaptureCadenceGate();
            long last = -1, min = Long.MAX_VALUE, max = 0, n = 0;
            for (long t : frames) {
                if (!gate.admitAnyRate(t, 5)) continue;
                if (last >= 0) {
                    min = Math.min(min, t - last);
                    max = Math.max(max, t - last);
                }
                last = t;
                n++;
            }
            String tag = "seed " + seed + ": " + n + " of " + frames.length + " frames, gaps "
                    + min / 1_000_000L + ".." + max / 1_000_000L + " ms";
            // about 6 fps in, 5 out, never two frames closer than the floor (no 133 ms pair)
            assertTrue(tag, min >= CaptureCadenceGate.floorNs(200_000_000L));
            assertTrue(tag, min >= 160_000_000L);
            assertTrue(tag, n >= 4.8 * 120 && n <= 5.05 * 120);
            // a hole is at most the HAL's own longest gap plus one 5 fps interval
            assertTrue(tag, max <= halMax + 200_000_000L + 2_000_000L);

            // the pickup-time pacer it replaces on that path let 133 ms gaps into the idle clip
            RecorderFramePacer pacer = new RecorderFramePacer();
            long lastP = -1, shortP = 0;
            for (long t : frames) {
                if (!pacer.admit(t, 5)) continue;
                if (lastP >= 0 && t - lastP < 150_000_000L) shortP++;
                lastP = t;
            }
            assertTrue(tag + ", pacer short gaps " + shortP, shortP > 0);
        }
    }

    @Test
    public void underEightFpsTheCameraItselfStillPassesEveryFrame() {
        // the pickup gate stays off at the idle rate: the AI lane and live view see every HAL frame
        CaptureCadenceGate gate = new CaptureCadenceGate();
        long[] frames = hal5Stream(5, 30);
        for (long t : frames) assertTrue(gate.admit(t, 5));
        assertEquals(frames.length, gate.drainCounts()[0]);
    }

    @Test
    public void theSwitchOffAsksNativeForTheGatesTargetsOnly() {
        // debug.od.opt.hal_target 0: native for 8-29 fps targets (the gate keeps the target), the others as they are.
        assertEquals(CaptureCadenceGate.NATIVE_FPS, CaptureCadenceGate.halFps(true, 15));
        assertEquals(CaptureCadenceGate.NATIVE_FPS, CaptureCadenceGate.halFps(true, 8));
        assertEquals(5, CaptureCadenceGate.halFps(true, 5));
        assertEquals(30, CaptureCadenceGate.halFps(true, 30));
        // Switched on: the target itself.
        assertEquals(15, CaptureCadenceGate.halFps(false, 15));
        assertEquals(8, CaptureCadenceGate.halFps(false, 8));
    }

    /** Feeds {@code seconds} of frames at {@code fps} from {@code startNs} with the rate {@code asked}; returns the last non-NONE verdict. */
    private static HalRateCheck.Verdict feed(HalRateCheck check, Object camera, long[] clockNs, double fps, double seconds, int asked) {
        HalRateCheck.Verdict last = HalRateCheck.Verdict.NONE;
        long stepNs = (long) (1e9 / fps);
        long endNs = clockNs[0] + (long) (seconds * 1e9);
        while (clockNs[0] < endNs) {
            clockNs[0] += stepNs;
            HalRateCheck.Verdict v = check.frame(camera, clockNs[0], asked);
            if (v != HalRateCheck.Verdict.NONE) last = v;
        }
        return last;
    }

    @Test
    public void halRateJudgedByDeliveredFramesNotTheAsk() {
        // Applied: on target, or moved toward it under load (13-23 fps at a 30 ask while driving).
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(30, 15, 30, 15.2));
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(30, 15, 20, 14));
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(15, 30, 14, 19));
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(1, 15, 1, 14));
        // Refused: a lower rate asked, the delivered rate well off it and not down toward it.
        assertEquals(HalRateCheck.Verdict.REFUSED, HalRateCheck.judge(30, 15, 30, 29.5));
        assertEquals(HalRateCheck.Verdict.REFUSED, HalRateCheck.judge(30, 15, 20, 20));
        assertEquals(HalRateCheck.Verdict.REFUSED, HalRateCheck.judge(30, 8, 26, 26));
        assertEquals(HalRateCheck.Verdict.REFUSED, HalRateCheck.judge(30, 1, 26, 26));
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(30, 8, 26, 9.4));
        // Nothing to judge: no change, no frames, or no baseline for an off rate.
        assertEquals(HalRateCheck.Verdict.NONE, HalRateCheck.judge(15, 15, 15, 15));
        assertEquals(HalRateCheck.Verdict.NONE, HalRateCheck.judge(30, 15, 30, 0));
        assertEquals(HalRateCheck.Verdict.NONE, HalRateCheck.judge(30, 15, 0, 30));
        // Low rates: two frames a second of slack (6 fps delivered at a 5 ask is the HAL limiter, not a refusal).
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(15, 5, 15, 6.5));
    }

    @Test
    public void aBusyCameraShortOfAFasterAskIsSlowNeverRefused() {
        // Under the car-on CPU load BYD delivers less than asked (13.9 fps at a 30 ask, 2026-12-16 drive), so a
        // faster ask that falls short is not a refusal, and nothing a refusal does (asking native) could speed it up.
        assertEquals(HalRateCheck.Verdict.SLOW, HalRateCheck.judge(1, 30, 2.0, 13.9));
        assertEquals(HalRateCheck.Verdict.SLOW, HalRateCheck.judge(8, 15, 8.5, 10));
        assertEquals(HalRateCheck.Verdict.SLOW, HalRateCheck.judge(15, 30, 15, 15));
        assertEquals(HalRateCheck.Verdict.SLOW, HalRateCheck.judge(1, 15, 1, 1));
        // Far enough toward the ask still counts as applied.
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(8, 15, 8.5, 12));
        assertEquals(HalRateCheck.Verdict.VERIFIED, HalRateCheck.judge(5, 15, 6, 13));
    }

    @Test
    public void refusedLiveChangeHoldsForTheSession() {
        HalRateCheck check = new HalRateCheck();
        Object camera = new Object();
        long[] clock = {1_000_000_000L};
        // The camera opens at 30 (first ask: never judged), runs a while, then recording stops and 15 is asked.
        assertEquals(HalRateCheck.Verdict.NONE, feed(check, camera, clock, 30, 3, 30));
        // The HAL ignores it and keeps delivering 30.
        assertEquals(HalRateCheck.Verdict.REFUSED, feed(check, camera, clock, 30, 3, 15));
        assertTrue(check.refused());
        assertEquals(15, check.askedFps());
        // Refused for the session: the gate picks evenly spaced frames out of the faster delivery.
        // A later higher ask the HAL meets (it was there all along) is verified and never clears the refusal.
        assertEquals(HalRateCheck.Verdict.VERIFIED, feed(check, camera, clock, 30, 3, 30));
        assertTrue(check.refused());
        // The next camera open tries again.
        Object reopened = new Object();
        assertEquals(HalRateCheck.Verdict.NONE, feed(check, reopened, clock, 15, 1, 15));
        assertFalse(check.refused());
    }

    @Test
    public void appliedLiveChangeIsVerifiedOnceAndKeepsTheSaving() {
        HalRateCheck check = new HalRateCheck();
        Object camera = new Object();
        long[] clock = {5_000_000_000L};
        assertEquals(HalRateCheck.Verdict.NONE, feed(check, camera, clock, 30, 3, 30));
        // Recording stops, 15 is asked and the HAL follows: one verified verdict, then nothing more.
        assertEquals(HalRateCheck.Verdict.VERIFIED, feed(check, camera, clock, 15, 3, 15));
        assertFalse(check.refused());
        assertEquals(HalRateCheck.Verdict.NONE, feed(check, camera, clock, 15, 3, 15));
        // Recording starts under load: 30 asked, only 19 delivered, but up from 15: applied.
        assertEquals(HalRateCheck.Verdict.VERIFIED, feed(check, camera, clock, 19, 3, 30));
        assertFalse(check.refused());
    }

    @Test
    public void slowCameraStillGetsAVerdictAndARestartMeasuresAfresh() {
        HalRateCheck check = new HalRateCheck();
        Object camera = new Object();
        long[] clock = {9_000_000_000L};
        // Parked keep-warm at 1 fps, then the blind spot asks 15 and the HAL stays at 1: judged from the frames
        // there are. Short of a faster ask is slow, never a refusal.
        assertEquals(HalRateCheck.Verdict.NONE, feed(check, camera, clock, 1, 5, 1));
        assertEquals(HalRateCheck.Verdict.SLOW, feed(check, camera, clock, 1, 10, 15));
        assertFalse(check.refused());
        // A stamp going backwards (camera restart underneath) drops any pending measurement without a verdict.
        HalRateCheck fresh = new HalRateCheck();
        long[] c2 = {2_000_000_000L};
        feed(fresh, camera, c2, 30, 3, 30);
        c2[0] = 1_000L;
        assertEquals(HalRateCheck.Verdict.NONE, feed(fresh, camera, c2, 30, 1, 15));
    }
}
