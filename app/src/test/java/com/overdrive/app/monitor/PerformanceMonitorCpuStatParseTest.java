package com.overdrive.app.monitor;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Aggregate {@code cpu } line parsing used by {@link PerformanceMonitor}'s system CPU sampler. */
public class PerformanceMonitorCpuStatParseTest {

    @Test
    public void cpuSysfsSamplingIsNotInsideTheProcfsErrorBoundary() throws Exception {
        Path source = Paths.get("src/main/java/com/overdrive/app/monitor/PerformanceMonitor.java");
        if (!Files.exists(source)) source = Paths.get("app").resolve(source);
        String text = new String(Files.readAllBytes(source), StandardCharsets.UTF_8);
        int start = text.indexOf("private void collectCpuMetrics(");
        int end = text.indexOf("static double appCpuUsageForDeltas(", start);
        assertTrue(start >= 0 && end > start);
        String body = text.substring(start, end);
        int procfsError = body.indexOf("CPU metrics error:");
        int sysfs = body.indexOf("snapshot.cpuFreqMhz = readCpuFrequency()");
        int sysfsError = body.indexOf("CPU sysfs metrics error:");
        assertTrue(procfsError >= 0 && sysfs > procfsError && sysfsError > sysfs);
        assertTrue(body.indexOf("snapshot.cpuTempCelsius = readCpuTemperature()") > sysfs);
    }

    @Test
    public void cpuUsageIsBoundedWhenIdleCountersRegressOrJump() {
        assertEquals(75.0, PerformanceMonitor.cpuUsageForDelta(100, 25), 0.0);
        assertEquals(100.0, PerformanceMonitor.cpuUsageForDelta(100, 0), 0.0);
        assertEquals(0.0, PerformanceMonitor.cpuUsageForDelta(100, 100), 0.0);
        assertEquals(100.0, PerformanceMonitor.cpuUsageForDelta(100, -20), 0.0);
        assertEquals(0.0, PerformanceMonitor.cpuUsageForDelta(100, 120), 0.0);
        assertEquals(0.0, PerformanceMonitor.cpuUsageForDelta(0, 10), 0.0);
        assertEquals(0.0, PerformanceMonitor.cpuUsageForDelta(-100, -50), 0.0);
    }

    @Test
    public void appCpuClampUsesTheWholeProcessSamplingInterval() {
        // Two system intervals, but only one successful process sample at the end.
        // The first interval was busy; the second was idle. A clamp against only
        // the second interval would incorrectly report zero process CPU.
        assertEquals(80.0, PerformanceMonitor.appCpuUsageForDeltas(40, 200, 100, 4), 0.001);
        assertEquals(200.0, PerformanceMonitor.appCpuUsageForDeltas(180, 200, 100, 4), 0.001);
        assertEquals(0.0, PerformanceMonitor.appCpuUsageForDeltas(-1, 200, 100, 4), 0.0);
        assertEquals(0.0, PerformanceMonitor.appCpuUsageForDeltas(10, 0, 0, 4), 0.0);
    }

    @Test
    public void parsesTypicalAggregateLine() {
        long[] out = new long[2];
        // user nice system idle iowait irq softirq steal guest guest_nice
        assertTrue(PerformanceMonitor.parseAggregateCpuTimes(
                "cpu  100 20 30 400 50 6 7 8 0 0", out));
        // total = 100+20+30+400+50+6+7 (steal excluded), idle = 400+50
        assertArrayEquals(new long[] {613L, 450L}, out);
    }

    @Test
    public void acceptsExactlySevenCounters() {
        long[] out = new long[2];
        assertTrue(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 3 4 5 6 7", out));
        assertArrayEquals(new long[] {28L, 9L}, out);
    }

    @Test
    public void toleratesSingleAndRepeatedSpaces() {
        long[] out = new long[2];
        assertTrue(PerformanceMonitor.parseAggregateCpuTimes("cpu 1  2   3 4 5 6 7 8", out));
        assertArrayEquals(new long[] {28L, 9L}, out);
    }

    @Test
    public void rejectsPerCoreAndNonCpuLines() {
        long[] out = {-1L, -1L};
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu0 1 2 3 4 5 6 7", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("intr 1 2 3 4 5 6 7", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes(null, out));
        assertArrayEquals(new long[] {-1L, -1L}, out);
    }

    @Test
    public void rejectsTruncatedLineWithoutTouchingOutput() {
        long[] out = {-1L, -1L};
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 3 4 5 6", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu ", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu", out));
        assertArrayEquals(new long[] {-1L, -1L}, out);
    }

    @Test
    public void rejectsNonNumericOrNegativeCounters() {
        long[] out = {-1L, -1L};
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 x 4 5 6 7", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 3 -4 5 6 7", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 3 4 5 6 7x", out));
        assertArrayEquals(new long[] {-1L, -1L}, out);
    }

    @Test
    public void rejectsOversizedCounterInsteadOfOverflowing() {
        long[] out = {-1L, -1L};
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes(
                "cpu 1 2 3 4 5 6 99999999999999999999", out));
        assertArrayEquals(new long[] {-1L, -1L}, out);
    }

    @Test
    public void rejectsUndersizedOutputArray() {
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 3 4 5 6 7", new long[1]));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes("cpu 1 2 3 4 5 6 7", null));
    }
    @Test
    public void aggregateCountersAcceptLongRangeButRejectOverflowingSum() {
        long[] out = {-1L, -1L};
        assertTrue(PerformanceMonitor.parseAggregateCpuTimes(
                "cpu 9223372036854775800 1 1 1 1 1 2", out));
        assertArrayEquals(new long[]{Long.MAX_VALUE, 2L}, out);
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes(
                "cpu 9223372036854775807 1 0 0 0 0 0", out));
        assertFalse(PerformanceMonitor.parseAggregateCpuTimes(
                "cpu 9223372036854775808 0 0 0 0 0 0", out));
        assertArrayEquals(new long[]{Long.MAX_VALUE, 2L}, out);
    }
}
