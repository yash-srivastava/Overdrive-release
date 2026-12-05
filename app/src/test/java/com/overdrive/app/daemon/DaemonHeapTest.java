package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

public class DaemonHeapTest {

    @Before
    public void reset() {
        DaemonHeap.resetIntervalForTest();
    }

    @Test
    public void intervalNeedsAPreviousSample() {
        assertEquals("", DaemonHeap.interval(1_000L, 100L, 10L << 20));
        assertEquals(", alloc=60MB/5min, gcShare=1.0%",
                DaemonHeap.interval(301_000L, 3_100L, 70L << 20));
    }

    @Test
    public void intervalSkipsMissingOrResetCounters() {
        DaemonHeap.interval(1_000L, -1L, -1L);
        assertEquals("", DaemonHeap.interval(301_000L, 500L, 10L << 20));
        // A counter that went backwards (runtime reset) is not reported as a negative rate.
        assertEquals("", DaemonHeap.interval(601_000L, 100L, 20L << 20));
        assertEquals(", alloc=5MB/5min, gcShare=0.1%",
                DaemonHeap.interval(901_000L, 400L, 25L << 20));
    }
}
