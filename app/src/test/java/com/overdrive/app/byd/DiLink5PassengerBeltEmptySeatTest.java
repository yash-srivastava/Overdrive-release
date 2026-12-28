package com.overdrive.app.byd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * #1868: on a DiLink 5 Sealion 7 the burn-in overlay and the automation state showed the
 * passenger belt buckled with the passenger seat empty. The dedicated belt getter reads 1 on an
 * empty seat and was trusted outright; only the Instrument fallback was guarded.
 */
public class DiLink5PassengerBeltEmptySeatTest {
    private static final int UNKNOWN = BydVehicleData.UNAVAILABLE;

    @Test
    public void bridgeConsumerNeverShowsABuckledPassengerOnAnEmptySeat() {
        assertArrayEquals(new int[] {1, UNKNOWN},
                BydDataCollector.gatePassengerBeltByOccupancy(new int[] {1, 1}, new int[] {0}));
        // Unbuckled and unknown readings, and the driver, pass through unchanged.
        assertArrayEquals(new int[] {0, 0},
                BydDataCollector.gatePassengerBeltByOccupancy(new int[] {0, 0}, new int[] {0}));
        assertArrayEquals(new int[] {1, UNKNOWN},
                BydDataCollector.gatePassengerBeltByOccupancy(
                        new int[] {1, UNKNOWN}, new int[] {0}));
    }

    @Test
    public void bridgeConsumerKeepsThePairWhenOccupancyIsOccupiedOrMissing() {
        assertArrayEquals(new int[] {1, 1},
                BydDataCollector.gatePassengerBeltByOccupancy(new int[] {1, 1}, new int[] {1}));
        assertArrayEquals(new int[] {1, 1},
                BydDataCollector.gatePassengerBeltByOccupancy(new int[] {1, 1}, null));
        assertArrayEquals(new int[] {1, 1},
                BydDataCollector.gatePassengerBeltByOccupancy(new int[] {1, 1}, new int[0]));
        assertArrayEquals(new int[] {1},
                BydDataCollector.gatePassengerBeltByOccupancy(new int[] {1}, new int[] {0}));
        assertNull(BydDataCollector.gatePassengerBeltByOccupancy(null, new int[] {0}));
    }

    @Test
    public void bridgeConsumerReturnsACopy() {
        int[] belts = {1, 1};
        int[] out = BydDataCollector.gatePassengerBeltByOccupancy(belts, new int[] {0});
        assertNotSame(belts, out);
        assertArrayEquals(new int[] {1, 1}, belts);
    }

    @Test
    public void dedicatedPassengerReadingGoesThroughTheSessionTracker() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        String pair = body(src, "private int[] readSeatbeltPairUncached() {");
        int dedicated = pair.indexOf("int passengerRaw = readDedicatedSeatbeltRaw(safetyBeltDevice, 2);");
        int instrument = pair.indexOf("} else if (instrumentDevice != null) {", dedicated);
        assertTrue(dedicated >= 0 && instrument > dedicated);
        String dedicatedBranch = pair.substring(dedicated, instrument);
        assertTrue(dedicatedBranch.contains("passengerSeatbeltTracker.resolveDedicated("));
        assertTrue(dedicatedBranch.contains("passenger = passengerReading.automationState;"));

        String occupancy = body(src, "private PassengerSeatbeltTracker.Reading readPassengerBeltForOccupancy(");
        assertTrue(occupancy.contains("passengerSeatbeltTracker.resolveDedicated("));
        assertFalse("a dedicated 1 must not be trusted outright",
                occupancy.contains("dedicated, dedicated, true, false"));

        // Both bridge readers (overlay and automation fast poll) apply the occupancy gate.
        assertTrue(body(src, "public int[] readDiLink5SeatbeltsForOverlay() {")
                .contains("bridgedSeatbelts(diLink5AutomationFallback())"));
        String now = body(src, "public int[] readSeatbeltsNow() {");
        assertFalse(now.contains("bridge.seatbeltStatus"));
        assertTrue(now.contains("bridgedSeatbelts(diLink5AutomationFallback())"));
    }

    private static String body(String src, String signature) {
        int start = src.indexOf(signature);
        assertTrue("missing " + signature, start >= 0);
        int open = src.indexOf('{', start + signature.length() - 1);
        int depth = 0;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return src.substring(start, i + 1);
        }
        throw new AssertionError("unbalanced " + signature);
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
