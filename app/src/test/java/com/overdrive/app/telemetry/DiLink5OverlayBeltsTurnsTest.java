package com.overdrive.app.telemetry;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * #1604: on DiLink 5 the burn-in overlay drew both belts red and never lit the turn arrows,
 * because the BYD devices don't load in the camera process. Turns and belts now come from the
 * app producer's telemetry bridge, and a belt without a reading is drawn as unknown.
 */
public class DiLink5OverlayBeltsTurnsTest {

    private static TelemetrySnapshot snap(boolean[] belts, boolean[] known) {
        return new TelemetrySnapshot(0, 0, 0, false, 4, false, false, belts, 0L, 0L,
                true, 0L, true, 0L, true, 0L, true, 0L, true, 0L, known);
    }

    @Test
    public void seatbeltKnownDefaultsToKnownAndIsPerSeat() {
        TelemetrySnapshot legacy = new TelemetrySnapshot(0, 0, 0, false, 4, false, false,
                new boolean[] {true, false}, 0L, 0L,
                true, 0L, true, 0L, true, 0L, true, 0L, true, 0L);
        assertTrue(legacy.isSeatbeltKnown(0));
        assertTrue(legacy.isSeatbeltKnown(1));

        TelemetrySnapshot partial = snap(new boolean[] {true, false}, new boolean[] {true, false});
        assertTrue(partial.isSeatbeltKnown(0));
        assertFalse(partial.isSeatbeltKnown(1));
        assertFalse(partial.isSeatbeltKnown(2));

        TelemetrySnapshot shortKnown = snap(new boolean[] {false, false}, new boolean[] {true});
        assertFalse("a missing flag is unknown", shortKnown.isSeatbeltKnown(1));
    }

    @Test
    public void collectorTakesDiLink5TurnsAndBeltsFromTheBridge() throws Exception {
        String collector = read("app/src/main/java/com/overdrive/app/telemetry/TelemetryDataCollector.java");
        assertTrue(collector.contains("if (demandTurnSignals && diLink5) {"));
        assertTrue(collector.contains("BydDataCollector.getInstance().readTurnNow();"));
        assertTrue(collector.contains(".readDiLink5SeatbeltsForOverlay();"));
        assertTrue(collector.contains("known[i] = v == 0 || v == 1;"));
        // DiLink 5 never probes the legacy belt devices (they don't load there).
        assertTrue(collector.contains("if (demandSeatbelts && !diLink5 && !seatbeltProbed) {"));
        assertFalse(collector.contains("seatbelt status will show as buckled"));
        String data = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(data.contains("public int[] readDiLink5SeatbeltsForOverlay() {"));
    }

    @Test
    public void rendererDrawsAnUnknownBeltGreyNotRed() throws Exception {
        String renderer = read("app/src/main/java/com/overdrive/app/telemetry/OverlayBitmapRenderer.java");
        assertTrue(renderer.contains("boolean known = snap.isSeatbeltKnown(0);"));
        assertTrue(renderer.contains("boolean known = snap.isSeatbeltKnown(1);"));
        assertTrue(renderer.contains("int col = parked ? BELT_PARKED : !known ? BELT_UNKNOWN"));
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
