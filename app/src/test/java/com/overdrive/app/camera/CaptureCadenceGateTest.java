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
}
