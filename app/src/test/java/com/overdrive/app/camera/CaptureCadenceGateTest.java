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
}
