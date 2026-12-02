package com.overdrive.app.byd;

import static com.overdrive.app.byd.BydDataCollector.BS_AGGREGATE_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_LEFT_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_RIGHT_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_SIDES_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.DOW_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.RCTA_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.fillCanBlindSpotWarnings;
import static com.overdrive.app.byd.BydDataCollector.packClusterBlindSpotLevels;
import static com.overdrive.app.byd.BydVehicleData.UNAVAILABLE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.can.AdasCanSnapshot;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

public class BydDataCollectorAdasCanTest {
    @Test public void theCollectorServesAnEmptySnapshotBeforeItsMonitorExists() {
        BydDataCollector collector = BydDataCollector.getInstance();
        assertNull(collector.adasCan());
        assertSame(AdasCanSnapshot.EMPTY, collector.adasCanSnapshot());
    }

    @Test public void theMonitorRunsOnlyBesideTheLegacyDriveModeReportInTheDaemon() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(source.contains("        closeDriveModeMonitor();\n"
                + "        if (!isDiLink5Vehicle()) {\n"
                + "            driveModeReportMonitor = new DriveModeReportMonitor(context);\n"
                + "            openAdasCanMonitor(context);\n"
                + "        }\n"));
        assertTrue(source.contains("    private void openAdasCanMonitor(Context context) {\n"
                + "        if (isMainAppProcess()) return;\n"));
        // Both follow the same power reading, and close and the ignition edge reach the monitor.
        assertTrue(source.contains("        monitor.setAccOn(level > 0);\n"
                + "        AdasCanMonitor adas = adasCanMonitor;\n"
                + "        if (adas != null) adas.setAccOn(level > 0);\n"));
        assertTrue(source.contains("        if (monitor != null) monitor.close();\n"
                + "        AdasCanMonitor adas = adasCanMonitor;\n"
                + "        if (adas != null) adas.close();\n"));
        assertTrue(source.contains("            updateDriveModeMonitorPower();\n"
                + "            if (!isOn) endAdasCanIgnitionCycle();\n"));
    }

    private static final int[] SDK_SIDES = {UNAVAILABLE, 0, 1, 2};
    private static final int[] STATES = {0, 1, 2, 3, 255, UNAVAILABLE};
    private static final int BOTH_CLEAR = BS_LEFT_KNOWN_BIT | BS_RIGHT_KNOWN_BIT | BS_SIDES_KNOWN_BIT;

    @Test public void withoutCanLevelsEveryClusterOutputAndReadIsTodays() {
        for (int left : SDK_SIDES) for (int right : SDK_SIDES) for (int state : STATES) {
            for (int[] can : new int[][]{{-1, -1}, {left == UNAVAILABLE ? -1 : 2, right == UNAVAILABLE ? -1 : 1}}) {
                AtomicInteger todayReads = new AtomicInteger();
                AtomicInteger reads = new AtomicInteger();
                int today = packClusterBlindSpotLevels(left, right, counting(state, todayReads));
                int fused = packClusterBlindSpotLevels(left, right, counting(state, reads), can[0], can[1],
                        (warns, aggregate) -> { throw new AssertionError("no CAN side was used"); });
                String where = left + "/" + right + "/" + state + "/" + can[0] + "," + can[1];
                assertEquals(where, today, fused);
                assertEquals(where, todayReads.get(), reads.get());
            }
        }
    }

    @Test public void canLevelsFillSilentSidesWithTheirKnownBits() {
        List<String> notes = new ArrayList<>();
        BydDataCollector.CanBlindSpotCheck check = (warns, aggregate) -> notes.add(warns + ":" + aggregate);
        assertEquals(BOTH_CLEAR | BS_LEFT_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 1, 1, 0, check));
        // While the state reads occupied, the located side explains it: the fresh clear side is known, and nothing
        // is left unsided (the user saw "Other side unknown" beside the side CAN had located).
        assertEquals(BOTH_CLEAR | BS_LEFT_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 2, 1, 0, check));
        assertEquals(BOTH_CLEAR | BS_RIGHT_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 2, 0, 2, check));
        assertEquals(BS_AGGREGATE_KNOWN_BIT, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 0, 0, 0, check));
        assertEquals(BS_LEFT_KNOWN_BIT | BS_LEFT_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> UNAVAILABLE, 1, -1, check));
        assertEquals(BS_RIGHT_KNOWN_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 1, -1, 0, check));
        assertEquals(List.of("true:1", "true:2", "true:2", "false:0", "true:" + UNAVAILABLE, "false:1"), notes);
    }

    @Test public void aCanClearSideIsKnownWhileTheStateReadsIdleOrALocatedSideExplainsIt() {
        for (int state : new int[]{0, 2, 3, 255, UNAVAILABLE}) {
            int today = packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> state);
            assertEquals(today, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> state, 0, 0, null));
            // A clear SDK side explains nothing.
            assertEquals(0, packClusterBlindSpotLevels(UNAVAILABLE, 0, () -> state, 0, -1, null) & BS_LEFT_KNOWN_BIT);
            // A located SDK side explains an occupied state, so the CAN clear beside it holds; in a held frame it doesn't.
            assertEquals(state == 2 ? BS_RIGHT_KNOWN_BIT : 0,
                    packClusterBlindSpotLevels(2, UNAVAILABLE, () -> state, -1, 0, null) & BS_RIGHT_KNOWN_BIT);
            assertEquals(0, packClusterBlindSpotLevels(2, UNAVAILABLE, () -> state, -1, 0, true, null) & BS_RIGHT_KNOWN_BIT);
        }
        assertEquals(BOTH_CLEAR | BS_AGGREGATE_KNOWN_BIT, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 1, 0, 0, null));
        assertEquals(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 2, 0, 0, null));
        assertEquals(-1, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> UNAVAILABLE, 0, 0, null));
    }

    @Test public void answeringSideAlarmsStayPrimary() {
        assertEquals(BOTH_CLEAR | BS_RIGHT_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(0, UNAVAILABLE, () -> 2, 2, 1, null));
        assertEquals(BOTH_CLEAR | BS_LEFT_BIT | BS_AGGREGATE_KNOWN_BIT, packClusterBlindSpotLevels(2, UNAVAILABLE, () -> 1, -1, 0, null));
        assertEquals(BOTH_CLEAR | BS_LEFT_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(2, UNAVAILABLE, () -> 2, -1, 0, null));
        IntSupplier unread = () -> { throw new AssertionError("no CAN side was used"); };
        assertEquals(BOTH_CLEAR | BS_LEFT_BIT | BS_RIGHT_BIT, packClusterBlindSpotLevels(1, 1, unread, 0, 0, null));
    }

    @Test public void everyStateSdkSideAndCanSideFollowsTheRules() {
        int[] canSides = {-1, 0, 1, 2};
        for (int left : SDK_SIDES) for (int right : SDK_SIDES) for (int canLeft : canSides) for (int canRight : canSides) {
            for (int state : STATES) for (boolean held : new boolean[]{false, true}) {
                boolean fillLeft = left == UNAVAILABLE && canLeft >= 0;
                boolean fillRight = right == UNAVAILABLE && canRight >= 0;
                AtomicInteger reads = new AtomicInteger();
                List<String> notes = new ArrayList<>();
                int packed = packClusterBlindSpotLevels(left, right, counting(state, reads), canLeft, canRight, held,
                        (warns, aggregate) -> notes.add(warns + ":" + aggregate));
                String where = left + "/" + right + " can " + canLeft + "/" + canRight + " state " + state + " held " + held;
                if (!fillLeft && !fillRight) {
                    assertEquals(where, packClusterBlindSpotLevels(left, right, () -> state), packed);
                    assertTrue(where, notes.isEmpty());
                    continue;
                }
                assertEquals(where, 1, reads.get());
                boolean warns = (fillLeft && canLeft > 0) || (fillRight && canRight > 0);
                assertEquals(where, held ? List.of() : List.of(warns + ":" + state), notes);
                int bits = Math.max(packed, 0);
                boolean leftLit = (bits & BS_LEFT_BIT) != 0;
                boolean rightLit = (bits & BS_RIGHT_BIT) != 0;
                checkSide(where + " left", bits, left, fillLeft, canLeft, held, state, rightLit, BS_LEFT_BIT, BS_LEFT_KNOWN_BIT);
                checkSide(where + " right", bits, right, fillRight, canRight, held, state, leftLit, BS_RIGHT_BIT, BS_RIGHT_KNOWN_BIT);
                boolean bothKnown = (bits & BS_LEFT_KNOWN_BIT) != 0 && (bits & BS_RIGHT_KNOWN_BIT) != 0;
                // The unsided warning only while a side is unknown: never beside two known sides.
                assertEquals(where, state == 2 && !bothKnown, (bits & BS_ANY_BIT) != 0);
                assertEquals(where, state == 0 || state == 1 || state == 2, (bits & BS_AGGREGATE_KNOWN_BIT) != 0);
                assertEquals(where, bothKnown, (bits & BS_SIDES_KNOWN_BIT) != 0);
                assertEquals(where, bits == 0, packed == -1);
            }
        }
    }

    private static void checkSide(String where, int bits, int sdk, boolean fill, int can, boolean held, int state,
                                  boolean otherLocated, int bit, int known) {
        boolean isKnown = (bits & known) != 0;
        boolean lit = (bits & bit) != 0;
        if (sdk != UNAVAILABLE) {
            assertTrue(where, isKnown);
            assertEquals(where, sdk > 0, lit);
        } else if (!fill) {
            assertTrue(where, !isKnown && !lit);
        } else if (can > 0) {
            // A held warning is located only while the state still reads occupied.
            boolean located = !held || state == 2;
            assertEquals(where, located, isKnown);
            assertEquals(where, located, lit);
        } else {
            // Clear on idle, or in a fresh frame beside the located side that explains an occupied state.
            assertEquals(where, state == 1 || (state == 2 && !held && otherLocated), isKnown);
            assertTrue(where, !lit);
        }
    }

    @Test public void theWarningsPathOnlyAddsOccupiedSilentSides() {
        int existing = BS_ANY_BIT | RCTA_RIGHT_BIT | DOW_LEFT_BIT;
        for (int packed = 0; packed < 0x800; packed++) {
            assertEquals(packed, fillCanBlindSpotWarnings(packed, false, false, -1, -1));
            assertEquals(packed, fillCanBlindSpotWarnings(packed, false, false, 0, 0));
            assertEquals(packed, fillCanBlindSpotWarnings(packed, true, true, 2, 2));
        }
        // A located side beside a known-clear or located other side explains the unsided warning, which goes.
        int explained = existing & ~BS_ANY_BIT;
        assertEquals(explained | BS_LEFT_BIT, fillCanBlindSpotWarnings(existing, false, true, 1, 2));
        assertEquals(explained | BS_RIGHT_BIT, fillCanBlindSpotWarnings(existing, true, false, 2, 2));
        assertEquals(explained | BS_LEFT_BIT | BS_RIGHT_BIT, fillCanBlindSpotWarnings(existing, false, false, 2, 1));
        assertEquals(explained | BS_LEFT_BIT, fillCanBlindSpotWarnings(existing, false, false, 1, 0));
        // An unknown other side (no alarm, no CAN level) keeps it; so does a held frame.
        assertEquals(existing | BS_LEFT_BIT, fillCanBlindSpotWarnings(existing, false, false, 1, -1));
        assertEquals(existing | BS_LEFT_BIT, fillCanBlindSpotWarnings(existing, false, false, false, () -> 2, 1, 0, true, null));
    }

    @Test public void theWarningsPathReadsTheStateOnlyToCheckAWarning() {
        IntSupplier unread = () -> { throw new AssertionError("nothing needed the state"); };
        assertEquals(BS_ANY_BIT, fillCanBlindSpotWarnings(BS_ANY_BIT, true, true, true, unread, 2, 2, null));
        assertEquals(0, fillCanBlindSpotWarnings(0, false, false, false, unread, 0, -1, null));
        assertEquals(0, fillCanBlindSpotWarnings(0, true, false, false, unread, 2, 0, null));

        for (int state : STATES) {
            AtomicInteger reads = new AtomicInteger();
            List<String> notes = new ArrayList<>();
            BydDataCollector.CanBlindSpotCheck check = (warns, aggregate) -> notes.add(warns + ":" + aggregate);
            assertEquals(BS_LEFT_BIT, fillCanBlindSpotWarnings(0, false, true, false, counting(state, reads), 1, 0, check));
            assertEquals(BS_ANY_BIT, fillCanBlindSpotWarnings(BS_ANY_BIT, false, false, true, counting(state, reads), 0, 0, check));
            assertEquals(BS_RIGHT_BIT, fillCanBlindSpotWarnings(BS_RIGHT_BIT, false, false, false, counting(state, reads), 0, 2, check));
            assertEquals(3, reads.get());
            assertEquals(List.of("true:" + state, "false:" + state, "true:" + state), notes);
        }
    }

    @Test public void aHeldLevelCountsOnlyWhereTheStateAgrees() {
        List<String> notes = new ArrayList<>();
        BydDataCollector.CanBlindSpotCheck check = (warns, aggregate) -> notes.add(warns + ":" + aggregate);
        assertEquals(BS_LEFT_KNOWN_BIT | BS_LEFT_BIT | BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 2, 1, 0, true, check));
        assertEquals(BS_RIGHT_KNOWN_BIT | BS_AGGREGATE_KNOWN_BIT,
                packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 1, 1, 0, true, check));
        assertEquals(BS_AGGREGATE_KNOWN_BIT, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> 0, 1, 0, true, check));
        assertEquals(-1, packClusterBlindSpotLevels(UNAVAILABLE, UNAVAILABLE, () -> UNAVAILABLE, 1, 0, true, check));
        // A held level is no evidence either way: it never notes, so it cannot reset the 3 s check.
        assertTrue(notes.isEmpty());

        notes.clear();
        for (int state : STATES) {
            int expected = state == 2 ? BS_RIGHT_BIT : 0;
            assertEquals(expected, fillCanBlindSpotWarnings(0, true, false, false, () -> state, 2, 2, true, check));
            assertEquals(0, fillCanBlindSpotWarnings(0, false, false, true, () -> state, 0, 0, true, check));
        }
        assertTrue(notes.isEmpty());
    }

    @Test public void canNeverTurnsAnUnavailableWarningReadIntoAReading() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(source.contains("            if (!readOk[0] && !allBsIdsEventProven(accOn)) return -1;\n"
                + "            if (!accOn) return packed;\n"));
        assertTrue(source.contains("        if (can == null) return packed;\n"
                + "        return fillCanBlindSpotWarnings(packed, leftAnswered, rightAnswered, aggregateRead, aggregate,\n"));
        // Every BSD state read feeds the monitor's checks, stamped before the binder call, without changing the value.
        assertTrue(source.contains("bsd = readObservedBlindSpotState(device);"));
        assertTrue(source.contains("IntSupplier aggregate = () -> readObservedBlindSpotState(device);"));
        assertTrue(source.contains("        long startedAt = monitor == null ? 0L : monitor.clockMs();\n"
                + "        int state = readAdasAlertRaw(device, BydFeatureIds.ADAS_BSD_STATE);\n"
                + "        if (monitor != null) monitor.observeBlindSpotState(state, startedAt);\n"));
        assertTrue(source.contains("            if (can == null) return packClusterBlindSpotLevels(left, right, aggregate);\n"));
    }

    private static IntSupplier counting(int value, AtomicInteger reads) {
        return () -> {
            reads.incrementAndGet();
            return value;
        };
    }

    @Test public void theCruiseCheckCountsEitherLampAndReadsTheSecondOnlyWhenNeeded() throws Exception {
        FakeInstrument lamps = new FakeInstrument();
        BydDataCollector collector = collectorWith(lamps);
        // Plain cruise control lights only its own lamp; the ACC lamp reads 2 (off) beside it.
        lamps.acc = 2;
        lamps.cruise = 1;
        assertEquals(1, collector.readCruiseLampsNow());
        lamps.acc = 1;
        lamps.cruise = 0;
        lamps.cruiseReads = 0;
        assertEquals(1, collector.readCruiseLampsNow());
        assertEquals("a lit ACC lamp settles it", 0, lamps.cruiseReads);
        lamps.acc = 0;
        lamps.cruise = 2;
        assertEquals(0, collector.readCruiseLampsNow());
        // A value no lamp state uses, beside one that reads off: off. Neither readable: unknown.
        lamps.acc = 7;
        assertEquals(0, collector.readCruiseLampsNow());
        lamps.cruise = 9;
        assertEquals(UNAVAILABLE, collector.readCruiseLampsNow());
        // Without the monitor there is no proof yet, so the cruise registers' 0 says nothing.
        assertEquals(false, collector.cruiseLampsProven());
    }

    @Test public void theLampRuleCountsEitherLamp() {
        AtomicInteger reads = new AtomicInteger();
        assertEquals(1, BydDataCollector.eitherLamp(1, () -> { reads.incrementAndGet(); return 0; }));
        assertEquals(0, reads.get());
        assertEquals(1, BydDataCollector.eitherLamp(UNAVAILABLE, () -> 1));
        assertEquals(0, BydDataCollector.eitherLamp(UNAVAILABLE, () -> 0));
        assertEquals(UNAVAILABLE, BydDataCollector.eitherLamp(UNAVAILABLE, () -> UNAVAILABLE));
    }

    /** The two instrument getters the cruise check reads, with the BYD SDK's names. */
    public static final class FakeInstrument {
        volatile int acc;
        volatile int cruise;
        volatile int cruiseReads;

        public int getACCIndicateLightState() {
            return acc;
        }

        public int getCruiseCtrlIndicatorState() {
            cruiseReads++;
            return cruise;
        }
    }

    private static BydDataCollector collectorWith(FakeInstrument instrument) throws Exception {
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        BydDataCollector collector = constructor.newInstance();
        Field device = BydDataCollector.class.getDeclaredField("instrumentDevice");
        device.setAccessible(true);
        device.set(collector, instrument);
        return collector;
    }

    private static String read(String relative) throws Exception {
        Path fromModule = Paths.get(relative.substring("app/".length()));
        Path path = Files.exists(fromModule) ? fromModule : Paths.get(relative);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
