package com.overdrive.app.telemetry;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * DI5: the burn-in overlay's gear comes from GearMonitor's fresh DI5 sample, not the
 * gearbox-device getter, and an unknown gear is drawn as unknown rather than as the
 * collector's initial P.
 */
public class DiLink5OverlayGearContractTest {

    @Test
    public void overlayFlapsReArmOnePollThreadAndHoldTheFastRate() throws Exception {
        String collector = read(
                "app/src/main/java/com/overdrive/app/telemetry/TelemetryDataCollector.java");
        // A rate change re-arms the poll on the running executor instead of building a new one...
        assertTrue(collector.contains("pollTask = executor.scheduleAtFixedRate(() -> poll(generation), intervalMs, intervalMs, TimeUnit.MILLISECONDS);"));
        // ...the fast rate starts at once and the slow one waits out the hold...
        assertTrue(collector.contains("static final long DOWNGRADE_HOLD_MS = 30_000L;"));
        assertTrue(collector.contains("                cancelDowngradeLocked();\n                rearmLocked(POLL_INTERVAL_MS);"));
        assertTrue(collector.contains("if (!overlayRecordingActive) rearmLocked(SLOW_POLL_INTERVAL_MS);"));
        // ...and the kill switch puts back the old restart.
        assertTrue(collector.contains("OptSwitch.on(com.overdrive.app.util.OptSwitch.TELEMETRY_STEADY)"));
        assertTrue(collector.contains("restartAtCurrentRateLocked(); // the old way"));
    }

    @Test
    public void collectorTakesTheDiLink5GearFromGearMonitor() throws Exception {
        String collector = read(
                "app/src/main/java/com/overdrive/app/telemetry/TelemetryDataCollector.java");
        assertTrue(collector.contains(
                "        if (diLink5) {\n"
                        + "            applyDiLink5Gear();\n"
                        + "            gearMode = lastGearMode;\n"
                        + "        } else if (gearboxDevice != null"));
        assertTrue(collector.contains(
                "sample = com.overdrive.app.monitor.GearMonitor.getInstance().getFreshSample();"));
        assertTrue(collector.contains(
                "lastGearReadElapsedRealtimeMs = sample.observedAtElapsedMs;"));
        // No fresh sample must clear validity, not keep the last gear.
        assertTrue(collector.contains(
                "        } else {\n"
                        + "            lastGearValid = false;\n"
                        + "        }"));
    }

    @Test
    public void rendererDrawsAnUnknownDiLink5GearAsUnknown() throws Exception {
        String overlay = read(
                "app/src/main/java/com/overdrive/app/telemetry/OverlayBitmapRenderer.java");
        assertTrue(overlay.contains(
                "if (isUnknownOnDiLink5(snap.gearValid, snap.gearReadElapsedRealtimeMs, snap)) {"));
        assertTrue(overlay.contains("c.drawText(\"-\", x, 54, gearPaint);"));
    }

    /**
     * #1869: the held speed and gear are the renderer's display state only. The collector's snapshot
     * (which GearMonitor reuses) still clears gear validity on a gap, the trip file's gear comes from
     * GearMonitor's fresh reading, and the hold ends at the overlay's existing 12 s unknown window.
     */
    @Test
    public void theDiLink5HoldStaysInTheRenderer() throws Exception {
        String overlay = read(
                "app/src/main/java/com/overdrive/app/telemetry/OverlayBitmapRenderer.java");
        assertTrue(overlay.contains(
                "frameHeldGear = diLink5Hold.heldGear(nowEl, isDiLink5Moving(snap, nowEl, quarantined));"));
        assertTrue(overlay.contains(
                "boolean stale = frameSpeedHeld || isStaleOnDiLink5(snap.speedReadElapsedRealtimeMs);"));
        assertTrue(overlay.contains("DILINK5_UNKNOWN_AFTER_MS = 12_000L;"));
        String hold = read(
                "app/src/main/java/com/overdrive/app/telemetry/DiLink5OverlayHold.java");
        assertTrue(hold.contains("SPEED_HOLD_MS = 12_000L;"));
        assertTrue(hold.contains("GEAR_HOLD_MS = 15_000L;"));
        String collector = read(
                "app/src/main/java/com/overdrive/app/telemetry/TelemetryDataCollector.java");
        assertFalse(collector.contains("DiLink5OverlayHold"));
        String recorder = read(
                "app/src/main/java/com/overdrive/app/trips/TripTelemetryRecorder.java");
        assertTrue(recorder.contains(
                "int gearMode = GearMonitor.getInstance().getCurrentGear();"));
        assertFalse(recorder.contains("DiLink5OverlayHold"));
    }

    private static String read(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) {
            path = Paths.get(System.getProperty("user.dir")).getParent()
                    .resolve(relative);
        }
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
