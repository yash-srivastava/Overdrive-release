package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DaemonHeapProbeTest {

    @Test
    public void allocSamplesShortWindowsSpreadOverTheRequest() {
        DaemonHeapProbe.AllocPlan plan = DaemonHeapProbe.AllocPlan.parse("alloc 60");
        assertEquals(60_000, plan.totalMs);
        assertEquals(1_000, plan.windowMs);
        assertEquals(5_000, plan.everyMs);
        assertEquals(12, plan.windows());
    }

    @Test
    public void spacingCanBeChosenAndIsKeptSane() {
        DaemonHeapProbe.AllocPlan plan = DaemonHeapProbe.AllocPlan.parse("alloc 20 window 500 every 2000");
        assertEquals(500, plan.windowMs);
        assertEquals(2_000, plan.everyMs);
        assertEquals(10, plan.windows());
        // A window never outlasts its period or the request, and the request is capped.
        DaemonHeapProbe.AllocPlan odd = DaemonHeapProbe.AllocPlan.parse("alloc 2 window 9000 every 10");
        assertEquals(2_000, odd.windowMs);
        assertEquals(2_000, odd.everyMs);
        assertEquals(1, odd.windows());
        assertEquals(600_000, DaemonHeapProbe.AllocPlan.parse("alloc 99999").totalMs);
        assertEquals(30_000, DaemonHeapProbe.AllocPlan.parse("alloc").totalMs);
        assertEquals(30_000, DaemonHeapProbe.AllocPlan.parse("alloc x window y").totalMs);
    }

    @Test
    public void recordCountReadsTheChunkHeader() {
        byte[] chunk = new byte[16];
        chunk[3] = (byte) 0xff;
        chunk[4] = (byte) 0xff;
        assertEquals(65_535, DaemonHeapProbe.recordCount(chunk));
        chunk[3] = 0x01;
        chunk[4] = 0x02;
        assertEquals(258, DaemonHeapProbe.recordCount(chunk));
        assertEquals(0, DaemonHeapProbe.recordCount(new byte[2]));
    }
}
