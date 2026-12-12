package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Pins the per-corner pressure alarm rules that used to live inline in BydDataCollector. */
public class TyreAlarmLatchTest {
    private static final int LOW = 234;
    private static final int HIGH = 310;
    private static final int CRITICAL = 152;
    private static final int NORMAL = BydVehicleData.TYRE_PRESSURE_STATE_NORMAL;
    private static final int OVER = BydVehicleData.TYRE_PRESSURE_STATE_OVERPRESSURE;
    private static final int UNDER = BydVehicleData.TYRE_PRESSURE_STATE_UNDERPRESSURE;
    private static final long T0 = 1_700_000_000_000L;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static TyreAlarmLatch.Result read(TyreAlarmLatch latch, int wheel, int kPa, int state) {
        return latch.evaluate(wheel, kPa, state, LOW, HIGH, CRITICAL, T0);
    }

    /** Feeds kPa readings with a normal enum to one wheel and returns how many notifications fired. */
    private static int fires(TyreAlarmLatch latch, int wheel, int... readings) {
        int fired = 0;
        for (int kPa : readings) {
            TyreAlarmLatch.Result r = read(latch, wheel, kPa, NORMAL);
            if (r != null && r.fireLevel > 0) fired++;
        }
        return fired;
    }

    @Test
    public void lowTyreNeedsTwoReadsThenFiresOnceAndStaysSilent() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNull(read(latch, 0, 230, NORMAL));
        TyreAlarmLatch.Result fired = read(latch, 0, 230, NORMAL);
        assertEquals(1, fired.fireLevel);
        assertFalse(fired.over);
        assertEquals(0, fires(latch, 0, 230, 229, 231, 230));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void firmwareAlarmFiresOnTheFirstReadAndKpaDecidesTheDirection() {
        assertEquals(1, read(new TyreAlarmLatch(), 0, 250, UNDER).fireLevel);
        assertTrue(read(new TyreAlarmLatch(), 1, BydVehicleData.UNAVAILABLE, OVER).over);
        assertFalse(read(new TyreAlarmLatch(), 0, 230, OVER).over);
    }

    @Test
    public void rearmsAfterTwoNormalReadsAndFiresAgainOnTheNextDrop() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertNull(read(latch, 0, 240, NORMAL));
        assertTrue(read(latch, 0, 240, NORMAL).rearmed);
        assertEquals(0, latch.latchedLevel(0));
        assertEquals(1, fires(latch, 0, 228, 228));
    }

    @Test
    public void hoveringAroundTheLimitFiresOnce() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        // +-2 kPa around 234: every dip used to re-arm after two normal reads.
        assertEquals(1, fires(latch, 0, 232, 232, 236, 236, 232, 232, 236, 236, 232, 232));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void readingsInsideTheMarginDoNotRearm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        // 238 is above the limit but short of limit + margin (239).
        assertEquals(0, fires(latch, 0, 238, 238, 238, LOW, LOW, 230, 230));
        assertEquals(1, latch.latchedLevel(0));
        assertEquals(0, fires(latch, 0, 239, 239));
        assertEquals(0, latch.latchedLevel(0));
        assertEquals(1, fires(latch, 0, 230, 230));
    }

    @Test
    public void anAbnormalReadRestartsTheRearmCount() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, fires(latch, 0, 240, 230, 240));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void criticalEscalatesAfterTwoDeflatedReadsOnceOnly() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertNull(read(latch, 0, 150, NORMAL));
        assertEquals(2, read(latch, 0, 150, NORMAL).fireLevel);
        assertEquals(0, fires(latch, 0, 150, 150, 140, 230));
    }

    @Test
    public void aLoneDeflationSpikeDoesNotFireCriticalEvenWithAFirmwareAlarm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, fires(latch, 0, 150, 230, 150, 230));
        assertEquals(1, latch.latchedLevel(0));
        TyreAlarmLatch firmware = new TyreAlarmLatch();
        assertEquals(1, read(firmware, 0, 150, UNDER).fireLevel);
        assertEquals(2, read(firmware, 0, 150, UNDER).fireLevel);
    }

    @Test
    public void overpressureFiresOnceAndRearmsBelowTheCeiling() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNull(read(latch, 1, 315, NORMAL));
        assertTrue(read(latch, 1, 315, NORMAL).over);
        assertEquals(0, fires(latch, 1, 316, 315, HIGH, HIGH, 308, 308, 315));
        assertEquals(1, latch.latchedLevel(1));
        assertEquals(0, fires(latch, 1, 305, 305));
        assertEquals(0, latch.latchedLevel(1));
    }

    @Test
    public void invalidReadingsAdvanceNothingAndNeverRearm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNull(read(latch, 0, 230, NORMAL));
        assertNull(read(latch, 0, -1, -1));
        assertNull(read(latch, 0, BydVehicleData.UNAVAILABLE, -1));
        assertEquals(1, read(latch, 0, 230, NORMAL).fireLevel);
        for (int n = 0; n < 10; n++) assertNull(read(latch, 0, -1, -1));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void aShortKpaDropoutWithAnEnumAtZeroDoesNotRearmButADeadChannelDoes() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertNotNull(read(latch, 0, 250, UNDER)); // proves the enum channel is live
        for (int n = 0; n < TyreAlarmLatch.KPA_DEAD_STREAK - 1; n++) assertNull(read(latch, 0, -1, NORMAL));
        assertEquals(1, latch.latchedLevel(0));
        assertNull(read(latch, 0, -1, NORMAL));
        assertTrue(read(latch, 0, -1, NORMAL).rearmed);
    }

    @Test
    public void anEnumThatNeverReportedAnAlarmCannotRearmWithoutKpa() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        for (int n = 0; n < 12; n++) assertNull(read(latch, 0, -1, NORMAL));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void rollbackLetsTheNextReadFireAgain() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        latch.rollback(0);
        assertEquals(0, latch.latchedLevel(0));
        assertEquals(1, fires(latch, 0, 230));
    }

    @Test
    public void cornersAreIndependent() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, latch.latchedLevel(1));
        assertEquals(1, fires(latch, 3, 230, 230));
    }

    @Test
    public void restartWithPersistedLatchDoesNotRefire() throws Exception {
        File file = tmp.newFile("tyre_alarm_latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        for (int wheel = 0; wheel < 4; wheel++) assertEquals(1, fires(before, wheel, 226, 226));
        assertTrue(before.isDirty());
        before.saveTo(file);
        assertFalse(before.isDirty());

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 60_000L);
        for (int wheel = 0; wheel < 4; wheel++) {
            assertEquals(1, after.latchedLevel(wheel));
            assertEquals(0, fires(after, wheel, 226, 226, 227));
        }
    }

    @Test
    public void restoredLatchStillEscalatesAndRearms() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        fires(before, 2, 226, 226);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertEquals(1, fires(after, 2, 150, 150));
        assertEquals(0, fires(after, 2, 245, 245));
        assertEquals(0, after.latchedLevel(2));
        assertEquals(1, fires(after, 2, 226, 226));
    }

    @Test
    public void staleOrCorruptStateIsNotTrusted() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        fires(before, 0, 226, 226);
        before.saveTo(file);

        TyreAlarmLatch stale = new TyreAlarmLatch();
        stale.restoreFrom(file, T0 + TyreAlarmLatch.RESTORE_MAX_AGE_MS + 1L);
        assertEquals(0, stale.latchedLevel(0));

        TyreAlarmLatch clockBehind = new TyreAlarmLatch();
        clockBehind.restoreFrom(file, T0 - 1L);
        assertEquals(0, clockBehind.latchedLevel(0));

        Files.write(file.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));
        TyreAlarmLatch corrupt = new TyreAlarmLatch();
        corrupt.restoreFrom(file, T0 + 1_000L);
        corrupt.restoreFrom(new File(tmp.getRoot(), "missing.json"), T0);
        assertEquals(0, corrupt.latchedLevel(0));
    }

    @Test
    public void collectorRestoresAndPersistsTheLatch() throws Exception {
        String collector = source("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(collector.contains("tyrePressureLatch.restoreFrom(latchFile,"));
        assertTrue(collector.contains("if (tyrePressureLatch.isDirty()) tyrePressureLatch.saveTo(latchFile);"));
        assertTrue(collector.contains("com.overdrive.app.util.ScratchRoot.file(TYRE_LATCH_FILE)"));
    }

    private static String source(String relativePath) throws Exception {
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
