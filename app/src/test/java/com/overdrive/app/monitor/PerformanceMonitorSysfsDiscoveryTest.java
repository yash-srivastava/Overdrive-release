package com.overdrive.app.monitor;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Regression coverage for Qualcomm/BYD kernels with more than 30 thermal zones. */
public class PerformanceMonitorSysfsDiscoveryTest {

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void identifiesRamThermalZonesWithoutMatchingOtherComponents() {
        assertTrue(PerformanceMonitor.isMemoryThermalZoneType("ddr-usr"));
        assertTrue(PerformanceMonitor.isMemoryThermalZoneType("dram-thermal"));
        assertTrue(PerformanceMonitor.isMemoryThermalZoneType("memory"));
        assertTrue(PerformanceMonitor.isMemoryThermalZoneType("mem-therm"));
        assertFalse(PerformanceMonitor.isMemoryThermalZoneType("cpuss-0-usr"));
        assertFalse(PerformanceMonitor.isMemoryThermalZoneType("gpu-usr"));
        assertFalse(PerformanceMonitor.isMemoryThermalZoneType("wlan-step"));
        assertFalse(PerformanceMonitor.isMemoryThermalZoneType(null));
    }

    @Test
    public void meminfoDistinguishesMissingOrMalformedValuesFromRealZero() {
        assertEquals(12345L, PerformanceMonitor.parseMemInfoValueKb("MemTotal:  12345 kB"));
        assertEquals(0L, PerformanceMonitor.parseMemInfoValueKb("MemAvailable: 0 kB"));
        assertEquals(-1L, PerformanceMonitor.parseMemInfoValueKb("MemAvailable:"));
        assertEquals(-1L, PerformanceMonitor.parseMemInfoValueKb("MemAvailable: -1 kB"));
        assertEquals(-1L, PerformanceMonitor.parseMemInfoValueKb("MemAvailable: 12oops"));
        assertEquals(-1L, PerformanceMonitor.parseMemInfoValueKb("MemAvailable: 9223372036854775808 kB"));
        assertEquals(-1L, PerformanceMonitor.parseMemInfoValueKb("MemAvailable: 123"));
    }

    @Test
    public void appMemorySamplingSurvivesSystemMeminfoOrPssFailure() throws Exception {
        Path source = Paths.get("src/main/java/com/overdrive/app/monitor/PerformanceMonitor.java");
        if (!Files.exists(source)) source = Paths.get("app").resolve(source);
        String text = new String(Files.readAllBytes(source), StandardCharsets.UTF_8);
        int start = text.indexOf("private void collectMemoryMetrics(");
        int end = text.indexOf("static long parseMemInfoValueKb(", start);
        assertTrue(start >= 0 && end > start);
        String body = text.substring(start, end);
        int systemError = body.indexOf("Memory metrics error:");
        int pss = body.indexOf("Debug.getMemoryInfo(memInfo)");
        int pssError = body.indexOf("App PSS metrics error:");
        int nativeHeap = body.indexOf("Debug.getNativeHeapAllocatedSize()");
        int nativeError = body.indexOf("Native heap metrics error:");
        int javaHeap = body.indexOf("snapshot.appJavaHeapMb =");
        assertTrue(systemError >= 0 && pss > systemError && pssError > pss);
        assertTrue(nativeHeap > pssError && nativeError > nativeHeap && javaHeap > nativeError);
    }

    @Test
    public void discoversAllPresentZonesIncludingIdsAboveLegacyScanLimit() throws Exception {
        File zones = temp.newFolder("thermal");
        createZone(zones, 0);
        createZone(zones, 12);
        createZone(zones, 21);
        createZone(zones, 41);
        createZone(zones, 47);
        new File(zones, "thermal_zone-not-a-number").mkdir();
        new File(zones, "thermal_zone-1").mkdir();
        new File(zones, "thermal_zone+2").mkdir();
        new File(zones, "thermal_zone2147483648").mkdir();
        new File(zones, "thermal_zone3invalid").mkdir();
        new File(zones, "not-a-thermal-zone").mkdir();

        assertArrayEquals(new int[] {0, 12, 21, 41, 47},
                PerformanceMonitor.discoverThermalZoneIndices(zones));
    }

    @Test
    public void malformedZonesDoNotInventZoneZero() throws Exception {
        File zones = temp.newFolder("thermal-without-zero");
        createZone(zones, 19);
        createZone(zones, 47);
        assertTrue(new File(zones, "thermal_zone-bogus").mkdir());
        assertTrue(new File(zones, "thermal_zone2147483648").mkdir());
        assertArrayEquals(new int[] {19, 47},
                PerformanceMonitor.discoverThermalZoneIndices(zones));
    }

    @Test
    public void returnsEmptyArrayWhenThermalSysfsIsUnavailable() throws Exception {
        File zones = temp.newFolder("missing-thermal");
        assertArrayEquals(new int[0],
                PerformanceMonitor.discoverThermalZoneIndices(zones));
    }

    @Test
    public void keepsIdentifiedZonesWithUnavailableTemperatures() throws Exception {
        File zones = temp.newFolder("thermal-readings");
        writeZone(zones, 4, "conn-therm-adc", null);
        writeZone(zones, 5, "skin-therm-adc", "");
        writeZone(zones, 12, "cpuss-0-usr", "56700");
        writeZone(zones, 21, "gpu-usr", "53500");
        writeZone(zones, 40, "display-lowf", "invalid");
        writeZone(zones, 41, "gpu-lowf", "NaN");
        writeZone(zones, 42, "cdsp-step", "Infinity");
        writeZone(zones, 43, "wlan-step", "0");
        writeZone(zones, 47, "quiet-therm-step", "47.341");
        createZone(zones, 48); // No type: not an identified sensor.

        JSONArray result = PerformanceMonitor.discoverThermalZones(
                zones, PerformanceMonitor.discoverThermalZoneIndices(zones));

        assertEquals(9, result.length());
        assertUnavailableZone(result.getJSONObject(0), 4, "conn-therm-adc");
        assertUnavailableZone(result.getJSONObject(1), 5, "skin-therm-adc");
        assertEquals(56.7, result.getJSONObject(2).getDouble("temp"), 0.001);
        assertEquals(53.5, result.getJSONObject(3).getDouble("temp"), 0.001);
        assertUnavailableZone(result.getJSONObject(4), 40, "display-lowf");
        assertUnavailableZone(result.getJSONObject(5), 41, "gpu-lowf");
        assertUnavailableZone(result.getJSONObject(6), 42, "cdsp-step");
        assertEquals(0.0, result.getJSONObject(7).getDouble("temp"), 0.001);
        assertEquals(47, result.getJSONObject(8).getInt("zone"));
        assertEquals(47.341, result.getJSONObject(8).getDouble("temp"), 0.001);
    }

    @Test
    public void devfreqPrefersMeasuredLoadOverEarlierFrequencyOnlyDevice() throws Exception {
        File gpuClock = temp.newFolder("gpu-clock");
        File gpuLoad = temp.newFolder("mali-load");
        Files.write(new File(gpuClock, "cur_freq").toPath(), "300000000\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(gpuLoad, "cur_freq").toPath(), "500000000\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(gpuLoad, "gpu_busy_percentage").toPath(), "0\n".getBytes(StandardCharsets.UTF_8));
        PerformanceMonitor.PerformanceSnapshot snapshot = new PerformanceMonitor.PerformanceSnapshot();
        PerformanceMonitor.collectDevfreqMetrics(new File[]{gpuClock, gpuLoad}, snapshot);
        assertEquals("devfreq_load", snapshot.gpuUsageSource);
        assertEquals(0.0, snapshot.gpuUsagePercent, 0.0);
        assertEquals(500.0, snapshot.gpuFreqMhz, 0.0);
        PerformanceMonitor.PerformanceSnapshot frequencyOnly = new PerformanceMonitor.PerformanceSnapshot();
        PerformanceMonitor.collectDevfreqMetrics(new File[]{gpuClock}, frequencyOnly);
        assertEquals("unavailable", frequencyOnly.gpuUsageSource);
        assertEquals(300.0, frequencyOnly.gpuFreqMhz, 0.0);
    }

    private static void assertUnavailableZone(JSONObject zone, int index, String type)
            throws Exception {
        assertEquals(index, zone.getInt("zone"));
        assertEquals(type, zone.getString("type"));
        assertTrue(zone.has("temp"));
        assertTrue(zone.isNull("temp"));
    }

    private static void writeZone(File root, int index, String type, String temperature)
            throws Exception {
        createZone(root, index);
        File zone = new File(root, "thermal_zone" + index);
        Files.write(new File(zone, "type").toPath(), type.getBytes(StandardCharsets.UTF_8));
        if (temperature != null) {
            Files.write(new File(zone, "temp").toPath(), temperature.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void createZone(File root, int index) throws Exception {
        File zone = new File(root, "thermal_zone" + index);
        if (!zone.mkdir()) throw new AssertionError("Could not create " + zone);
    }
}
