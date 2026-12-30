package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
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

    @Test
    public void aDriveSchedulesItsSamplesOnceAndParkingCancelsThem() {
        DaemonHeapProbe.DriveStep schedule = DaemonHeapProbe.DriveStep.SCHEDULE;
        DaemonHeapProbe.DriveStep none = DaemonHeapProbe.DriveStep.NONE;
        for (int gear : new int[] {GearMonitor.GEAR_R, GearMonitor.GEAR_N, GearMonitor.GEAR_D,
                GearMonitor.GEAR_M, GearMonitor.GEAR_S}) {
            assertEquals(schedule, DaemonHeapProbe.driveStep(false, gear, true));
            assertEquals(none, DaemonHeapProbe.driveStep(true, gear, true)); // D after R: the same drive
        }
        assertEquals(DaemonHeapProbe.DriveStep.CANCEL, DaemonHeapProbe.driveStep(true, GearMonitor.GEAR_P, true));
        assertEquals(none, DaemonHeapProbe.driveStep(false, GearMonitor.GEAR_P, true));
        for (int unknown : new int[] {0, -1, 7, 99}) {
            assertEquals(none, DaemonHeapProbe.driveStep(false, unknown, true));
            assertEquals(none, DaemonHeapProbe.driveStep(true, unknown, true));
        }
        assertEquals(5 * 60_000L, DaemonHeapProbe.DRIVE_CAPTURE_DELAYS_MS[0]);
        assertEquals(15 * 60_000L, DaemonHeapProbe.DRIVE_CAPTURE_DELAYS_MS[1]);
    }

    @Test
    public void aDriveIsNeverSampledUnlessArmed() {
        // A sample stalls the whole daemon for seconds: without the arm file no gear ever schedules one.
        for (int gear : new int[] {GearMonitor.GEAR_R, GearMonitor.GEAR_N, GearMonitor.GEAR_D,
                GearMonitor.GEAR_M, GearMonitor.GEAR_S}) {
            assertEquals(DaemonHeapProbe.DriveStep.NONE, DaemonHeapProbe.driveStep(false, gear, false));
        }
        // Samples scheduled while armed are still cancelled by P once the arm is gone.
        assertEquals(DaemonHeapProbe.DriveStep.CANCEL, DaemonHeapProbe.driveStep(true, GearMonitor.GEAR_P, false));
        assertEquals("od_heap_probe.drive", DaemonHeapProbe.DRIVE_ARM);
    }

    @Test
    public void onlyTheNewestThreeDriveSamplesAreKept() {
        String[] names = {
            "od_allocs_drive_1765000000000_5m.bin.gz", "od_allocs_drive_1765000600000_15m.bin.gz",
            "od_allocs_drive_1765100000000_5m.bin.gz", "od_allocs_drive_1765100600000_15m.bin.gz",
            "od_allocs_drive_1765200000000_5m.bin.gz",
            "od_allocs_1765000000000.bin", "od_heap_1765000000000.hprof", "cam.log"};
        assertEquals(Arrays.asList("od_allocs_drive_1765000000000_5m.bin.gz",
                        "od_allocs_drive_1765000600000_15m.bin.gz"),
                DaemonHeapProbe.keepNewest(names, DaemonHeapProbe.DRIVE_PREFIX, 3));
        assertTrue(DaemonHeapProbe.keepNewest(Arrays.copyOf(names, 3), DaemonHeapProbe.DRIVE_PREFIX, 3).isEmpty());
        assertTrue(DaemonHeapProbe.keepNewest(null, DaemonHeapProbe.DRIVE_PREFIX, 3).isEmpty());
    }

    @Test
    public void releaseBuildsNeverSampleADrive() throws Exception {
        String probe = read("app/src/main/java/com/overdrive/app/daemon/DaemonHeapProbe.java");
        int onGear = probe.indexOf("    static void onGear(int gear) {");
        assertTrue(onGear > 0);
        assertTrue(probe.startsWith("    static void onGear(int gear) {\n"
                + "        if (!com.overdrive.app.BuildConfig.DEBUG) return;\n", onGear));
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        assertEquals(1, daemon.split("DaemonHeapProbe\\.onGear\\(", -1).length - 1);
        // The request path is polled only in debug builds too.
        assertTrue(daemon.contains("if (com.overdrive.app.BuildConfig.DEBUG) {\n"
                + "            // Heap dump / allocation sample on request (see DaemonHeapProbe); a stat() per tick."));
    }

    private static String read(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
