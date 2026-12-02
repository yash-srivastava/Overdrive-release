package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * #1522: the app process's SDK power level admits a weak DiLink 5 ON only as a fresh rise to ON
 * after the sentry entry, and never forces OFF.
 */
public class SdkPowerLevelHintTest {

    private static final long WALL = 1_800_000_000_000L;

    private static SdkPowerLevelHint.Stamp stamp(long at, int level, long onSince) {
        return new SdkPowerLevelHint.Stamp(at, WALL, level, onSince);
    }

    @Test
    public void freshRiseToOnAfterSentryEntryAdmits() {
        // sentry entered at 1000 s; the car came back on at 1500 s; read 5 s later
        assertTrue(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 2, 1_500_000L), 1_000_000L, 1_505_000L, WALL));
        assertTrue(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 3, 1_490_000L), 1_000_000L, 1_505_000L, WALL));
        // cold start (head-unit-only reboot in READY): no sentry entry in this process
        assertTrue(SdkPowerLevelHint.admitsOn(stamp(40_000L, 2, 35_000L), 0L, 45_000L, WALL));
    }

    @Test
    public void offAccStaleOrPreSentryNeverAdmit() {
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 0, 0L), 1_000_000L, 1_505_000L, WALL));
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 1, 0L), 1_000_000L, 1_505_000L, WALL));
        // the SDK still read ON a few seconds after the switch-off: the rise predates the park
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_003_000L, 2, 900_000L), 1_000_000L, 1_004_000L, WALL));
        // stale
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 2, 1_500_000L), 1_000_000L,
                1_500_000L + SdkPowerLevelHint.MAX_AGE_MS + 1L, WALL));
        // from the future, a previous boot (wall clock far off), or absent
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_600_000L, 2, 1_600_000L), 1_000_000L, 1_500_000L, WALL));
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 2, 1_500_000L), 1_000_000L, 1_505_000L,
                WALL + IgnitionBroadcastHint.WALL_SANITY_MS + 1L));
        assertFalse(SdkPowerLevelHint.admitsOn(null, 0L, 1L, WALL));
        assertFalse(SdkPowerLevelHint.admitsOn(stamp(1_500_000L, 7, 1_500_000L), 0L, 1_505_000L, WALL));
    }

    @Test
    public void trackerMarksTheRiseAndAGapAsAnEdge() {
        SdkPowerLevelHint.Tracker t = new SdkPowerLevelHint.Tracker();
        assertTrue(t.observe(2, 10_000L));
        assertEquals(10_000L, t.onSinceMs);
        assertFalse(t.observe(2, 11_000L));          // unchanged, not yet due
        assertEquals(10_000L, t.onSinceMs);
        assertTrue(t.observe(0, 12_000L));           // switched off
        assertEquals(0L, t.onSinceMs);
        assertTrue(t.observe(2, 13_000L));           // back on: new edge
        assertEquals(13_000L, t.onSinceMs);
        assertTrue(t.observe(2, 13_000L + SdkPowerLevelHint.REPUBLISH_MS)); // republished
        assertEquals(13_000L, t.onSinceMs);
        // head unit slept (no readings), woke with the car already on: a new edge
        long later = 13_000L + SdkPowerLevelHint.REPUBLISH_MS + SdkPowerLevelHint.GAP_RESET_MS + 1L;
        t.observe(2, later);
        assertEquals(later, t.onSinceMs);
        assertFalse(t.observe(-2147482648, later + 1L));  // sentinel ignored
        assertFalse(t.observe(4, later + 2L));
    }

    @Test
    public void parsesOnlyTheFourFieldForm() {
        SdkPowerLevelHint.Stamp s = SdkPowerLevelHint.parse("100 200 2 90");
        assertEquals(2, s.level);
        assertEquals(90L, s.onSinceElapsedMs);
        assertNull(SdkPowerLevelHint.parse("100 200"));
        assertNull(SdkPowerLevelHint.parse("a b c d"));
        assertNull(SdkPowerLevelHint.parse(""));
    }

    @Test
    public void wiredIntoTheProducerAndTheDiLink5Heartbeat() throws Exception {
        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(collector.contains("SdkPowerLevelHint.observe(context, readPowerLevelNow());"));
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(daemon.contains(".admitsOn(sentryEnteredAtElapsedMs);"));
        assertTrue(daemon.contains("ignitionBroadcast || sdkPowerOn, sourceElapsedMs);"));
        assertTrue(daemon.contains("IVI weak ON corroborated by"));
        // The admission rule itself is unchanged: a strong/any OFF observation still wins, and an
        // unknown observation stays unknown (AccMonitor.admitDiLink5AccObservation).
        String monitor = read("app/src/main/java/com/overdrive/app/monitor/AccMonitor.java");
        assertTrue(monitor.contains("if (!observation.accOn.booleanValue()) {\n            return Boolean.FALSE;"));
        assertTrue(monitor.contains("if (observation == null || observation.accOn == null) {\n            return null;"));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
