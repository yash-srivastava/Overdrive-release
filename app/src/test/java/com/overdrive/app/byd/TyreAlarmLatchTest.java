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

import org.json.JSONObject;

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
    public void aPartialTopUpInsideTheMarginRearmsAfterASustainedRun() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        // 237 sits strictly past the limit plus the jitter (234 + 2 = 236) but short
        // of the margin (239): the fast path never re-arms, the sustained run does.
        for (int n = 0; n < TyreAlarmLatch.MARGIN_HOLD_STREAK - 1; n++) {
            assertNull(read(latch, 0, 237, NORMAL));
        }
        assertEquals(1, latch.latchedLevel(0));
        assertTrue(read(latch, 0, 237, NORMAL).rearmed);
        assertEquals(0, latch.latchedLevel(0));
        // A later deflation notifies again instead of staying silent forever.
        assertEquals(1, fires(latch, 0, 230, 230));
    }

    @Test
    public void hoveringAtTheLimitDoesNotSustainReArm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        // 235 and 236 sit inside the jitter of a wheel sitting at the limit
        // (234 + 2 = 236 is the first value strictly past it): reads like these
        // are jitter, not a top-up, and must never accumulate into a re-arm.
        for (int n = 0; n < TyreAlarmLatch.MARGIN_HOLD_STREAK + 4; n++) {
            assertNull(read(latch, 0, n % 2 == 0 ? 235 : 236, NORMAL));
        }
        assertEquals(1, latch.latchedLevel(0));
        // A dip below the limit also restarts the sustained run.
        assertEquals(0, fires(latch, 0, 237, 237, 237, 237, 230, 237, 237, 237, 237, 237, 237));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void aLatchRestoredInsideTheMarginRearmsAfterASustainedRun() throws Exception {
        // The restart case: a wheel latched low, inflated to just above the limit
        // while the daemon was down, and read again after the restart.
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 230, 230));
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        for (int n = 0; n < TyreAlarmLatch.MARGIN_HOLD_STREAK; n++) {
            read(after, 0, 237, NORMAL);
        }
        assertEquals(0, after.latchedLevel(0));
        // The puncture that follows notifies again.
        assertEquals(1, fires(after, 0, 226, 226));
    }

    @Test
    public void aBoot1970FireDoesNotBlockAnotherWheelsRearmFromTheFile() throws Exception {
        // The review's case: the loaded state contains a re-armed wheel (level 0 in
        // memory) while ANOTHER wheel fires at the 1970 clock. The save must proceed:
        // the re-arm reaches the file and the undelivered boot fire is stored
        // un-latched, so a restart replays the boot fire instead of resurrecting the
        // re-armed wheel's old alarm.
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 226, 226));
        assertEquals(1, fires(before, 1, 226, 226));
        before.markDelivered(0);
        before.markDelivered(1);
        before.saveTo(file);

        TyreAlarmLatch cold = new TyreAlarmLatch();
        cold.restoreFrom(file, 5_000L);          // adopts both, clock untrusted
        // Wheel 0 re-arms while the clock is still at its boot value.
        assertNull(cold.evaluate(0, 250, NORMAL, LOW, HIGH, CRITICAL, 5_100L));
        assertTrue(cold.evaluate(0, 250, NORMAL, LOW, HIGH, CRITICAL, 5_200L).rearmed);
        // Wheel 2 fires a fresh alarm at the untrusted clock (undelivered).
        assertNull(cold.evaluate(2, 230, NORMAL, LOW, HIGH, CRITICAL, 5_300L));
        assertEquals(1, cold.evaluate(2, 230, NORMAL, LOW, HIGH, CRITICAL, 5_400L).fireLevel);
        assertTrue(cold.saveTo(file));
        assertEquals("the re-arm reached the file", 0, levelInFile(file, 0));
        assertEquals("the still-low adopted wheel keeps its latch", 1, levelInFile(file, 1));
        assertEquals("the undelivered boot fire is stored un-latched", 0, levelInFile(file, 2));
    }

    @Test
    public void aRearmIsPersistedEvenWhileTheClockIsStillUntrusted() throws Exception {
        // A latch restored at the 1970 clock, re-armed in memory: the restart that
        // follows (before the clock syncs) must see the re-arm on disk, or the old
        // alarm resurrects and a new deflation stays silent.
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 226, 226));
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch cold = new TyreAlarmLatch();
        cold.restoreFrom(file, 5_000L);
        assertEquals(1, cold.latchedLevel(0));
        // Two normal reads re-arm while the clock is still at its boot value.
        assertNull(cold.evaluate(0, 250, NORMAL, LOW, HIGH, CRITICAL, 5_100L));
        assertTrue(cold.evaluate(0, 250, NORMAL, LOW, HIGH, CRITICAL, 5_200L).rearmed);
        assertTrue("nothing left to mis-write: the save goes ahead",
                cold.saveTo(file));
        assertEquals(0, levelInFile(file, 0));
    }

    @Test
    public void aSaveWhileTheClockIsUntrustedLeavesTheFileUntouched() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch good = new TyreAlarmLatch();
        assertEquals(1, fires(good, 1, 230, 230));
        good.markDelivered(1);
        good.saveTo(file);
        assertEquals(1, levelInFile(file, 1));

        // A process that boots at the 1970 clock fires wheel 0 and saves: the
        // valid wheel 1 entry it never loaded must survive on disk.
        TyreAlarmLatch boot = new TyreAlarmLatch();
        assertNull(boot.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, 5_000L));
        assertEquals(1, boot.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, 6_000L).fireLevel);
        boot.markDelivered(0);
        assertTrue(boot.saveTo(file));
        assertEquals(1, levelInFile(file, 1));
        assertEquals(0, levelInFile(file, 0));
        assertTrue(boot.isDirty());
    }

    @Test
    public void aBootFireIsRestampedOnceTheClockSyncs() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch boot = new TyreAlarmLatch();
        assertNull(boot.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, 5_000L));
        assertEquals(1, boot.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, 6_000L).fireLevel);
        boot.markDelivered(0);
        // Same alarm still persisting after the clock synced: the fire is real and
        // delivered, so it is saved with a trusted stamp from the synced clock.
        assertNull(boot.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, T0));
        assertTrue(boot.saveTo(file));
        assertEquals(1, levelInFile(file, 0));
        long stamp = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
                .getJSONArray("wheels").getJSONObject(0).getLong("atMs");
        assertEquals(T0, stamp);
    }

    @Test
    public void aLatchRestoredBeforeTheClockSyncsSurvivesAndIsAgeChecked() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 226, 226));
        before.markDelivered(0);
        before.saveTo(file);

        // Cold boot at the 1970 clock: the entry is adopted (so a still-low wheel
        // does not replay the push) but cannot be age-checked yet.
        TyreAlarmLatch boot = new TyreAlarmLatch();
        boot.restoreFrom(file, 5_000L);
        assertEquals(1, boot.latchedLevel(0));
        assertEquals(0, fires(boot, 0, 226, 226));

        // Once the clock syncs, the adopted entry is age-checked and kept. A save
        // after that still holds it (the fire already on disk was valid all along).
        boot.evaluate(0, 226, NORMAL, LOW, HIGH, CRITICAL, T0 + 1_000L);
        assertTrue(boot.saveTo(file));
        assertEquals(1, levelInFile(file, 0));

        // An entry older than the trust window is dropped at the same point.
        File stale = tmp.newFile("stale.json");
        TyreAlarmLatch old = new TyreAlarmLatch();
        assertEquals(1, fires(old, 0, 226, 226));
        old.markDelivered(0);
        old.saveTo(stale);
        TyreAlarmLatch lateBoot = new TyreAlarmLatch();
        lateBoot.restoreFrom(stale, 5_000L);
        assertEquals(1, lateBoot.latchedLevel(0));
        lateBoot.evaluate(0, 226, NORMAL, LOW, HIGH, CRITICAL,
                T0 + TyreAlarmLatch.RESTORE_MAX_AGE_MS + 1_000L);
        assertEquals(0, lateBoot.latchedLevel(0));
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
        for (int wheel = 0; wheel < 4; wheel++) {
            assertEquals(1, fires(before, wheel, 226, 226));
            before.markDelivered(wheel);
        }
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
        before.markDelivered(2);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertEquals(1, fires(after, 2, 150, 150));
        assertEquals(0, fires(after, 2, 245, 245));
        assertEquals(0, after.latchedLevel(2));
        assertEquals(1, fires(after, 2, 226, 226));
    }

    /** Enum-only reads (kPa unavailable) until the latch re-arms; true when it did. */
    private static boolean enumOnlyRearms(TyreAlarmLatch latch) {
        for (int n = 0; n < 12; n++) {
            TyreAlarmLatch.Result r = latch.evaluate(0, BydVehicleData.UNAVAILABLE, NORMAL,
                    LOW, HIGH, CRITICAL, T0 + 1_000L);
            if (r != null && r.rearmed) return true;
        }
        return false;
    }

    @Test
    public void enumOnlyRecoveryStillWorksAfterARestart() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, before.evaluate(0, BydVehicleData.UNAVAILABLE, UNDER, LOW, HIGH, CRITICAL, T0).fireLevel);
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertEquals(1, after.latchedLevel(0));
        assertTrue(enumOnlyRearms(after));
        assertEquals(1, after.evaluate(0, BydVehicleData.UNAVAILABLE, UNDER, LOW, HIGH, CRITICAL, T0 + 2_000L).fireLevel);
    }

    @Test
    public void enumEvidenceSeenWhileAlreadyLatchedIsPersisted() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 230, 230));
        before.markDelivered(0);
        before.saveTo(file);
        assertFalse(before.isDirty());

        // The enum reports an alarm while the wheel is already latched: nothing fires, but it is evidence.
        assertNull(read(before, 0, 230, UNDER));
        assertTrue(before.isDirty());
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertTrue(enumOnlyRearms(after));
    }

    @Test
    public void anEscalatedFireIsNotMarkedDeliveredByTheClockSync() throws Exception {
        // A latch adopted at the 1970 clock (not yet age-checked), escalated with the
        // bus still unsealed: the clock sync must not mark the NEW fire delivered, or
        // a restart before the bus seals would suppress a push that never went out.
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 226, 226));
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch cold = new TyreAlarmLatch();
        cold.restoreFrom(file, 5_000L);          // adopted, unverified, clock untrusted
        // Escalate to CRITICAL while the bus is unsealed (the collector keeps the
        // mark pending; nothing marks the latch delivered here).
        assertNull(cold.evaluate(0, 150, NORMAL, LOW, HIGH, CRITICAL, 5_100L));
        assertEquals(2, cold.evaluate(0, 150, NORMAL, LOW, HIGH, CRITICAL, 5_200L).fireLevel);
        // The state was loaded, so the save proceeds and writes the undelivered
        // CRITICAL as un-latched: a restart replays instead of trusting a fire the
        // untrusted clock stamped.
        assertTrue(cold.saveTo(file));
        assertEquals("the undelivered CRITICAL is not persisted as latched",
                0, levelInFile(file, 0));
        // The wheel is delivered (the collector marks it) while the clock is still
        // untrusted; the save stores it un-latched (the 1970 stamp cannot be
        // trusted), so the state on disk is clean for the moment.
        cold.markDelivered(0);
        assertTrue(cold.saveTo(file));
        assertEquals(0, levelInFile(file, 0));
        assertFalse(cold.isDirty());
        // The clock syncs: the re-stamp marks the state changed WITHOUT any other
        // call, so the delivered boot fire reaches the file and a restart does NOT
        // replay the push that already went out.
        assertNull(cold.evaluate(0, 150, NORMAL, LOW, HIGH, CRITICAL, T0));
        assertTrue("the sync's re-stamp marks the state changed by itself", cold.isDirty());
        assertTrue(cold.saveTo(file));
        assertEquals(2, levelInFile(file, 0));
    }

    @Test
    public void anEnumStuckAtZeroStillCannotRearmAfterARestart() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, fires(before, 0, 230, 230));
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertFalse(enumOnlyRearms(after));
        assertEquals(1, after.latchedLevel(0));
    }

    @Test
    public void theEnumProofSurvivesARestartOfAnUnlatchedWheel() throws Exception {
        // The wheel was proven enum-live, then re-armed (stored un-latched). After a
        // restart it latches again via kPa; when kPa then disappears and the proven
        // enum reads normal, the enum-only re-arm path must still work.
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        assertEquals(1, before.evaluate(0, BydVehicleData.UNAVAILABLE, UNDER, LOW, HIGH, CRITICAL, T0).fireLevel);
        before.markDelivered(0);
        // Enum-only normal reads re-arm (kPa dead but the enum proven and normal).
        for (int n = 0; n < TyreAlarmLatch.KPA_DEAD_STREAK - 1; n++) {
            before.evaluate(0, BydVehicleData.UNAVAILABLE, NORMAL, LOW, HIGH, CRITICAL, T0 + 1_000L);
        }
        assertTrue(before.evaluate(0, BydVehicleData.UNAVAILABLE, NORMAL, LOW, HIGH, CRITICAL, T0 + 2_000L).rearmed);
        assertTrue(before.isDirty());
        before.saveTo(file);
        assertEquals(0, levelInFile(file, 0));

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 3_000L);
        // Latch again via kPa, then lose kPa: only the stored enum proof allows the
        // enum's normal reading to clear the latch.
        assertEquals(1, fires(after, 0, 230, 230));
        assertTrue(enumOnlyRearms(after));
    }

    @Test
    public void staleOrCorruptStateIsNotTrusted() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        fires(before, 0, 226, 226);
        before.markDelivered(0);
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
        assertTrue(collector.contains("tyrePressureLatch.isDirty() && !tyrePressureLatch.saveTo(latchFile)"));
        assertTrue(collector.contains("com.overdrive.app.util.ScratchRoot.file(TYRE_LATCH_FILE)"));
        // Delivery accounting: pending while unsealed, delivered only with the seal's
        // per-event proof, rollback only for an unsealed eviction.
        assertTrue(collector.contains("boolean dispatchedLive = busRef.publish(event);"));
        assertTrue(collector.contains("if (dispatchedLive) {"));
        assertTrue(collector.contains("tyrePressureLatch.markDelivered(i);"));
        assertTrue(collector.contains("tyreDeliveryPending[i] = true;"));
        assertTrue(collector.contains("tyreDeliveryEvent[i] = event;"));
        assertTrue(collector.contains(".dropBuffered(tyreDeliveryEvent[i]);"));
        assertTrue(collector.contains(".isBuffered(ev)"));
        assertTrue(collector.contains("if (bus.isFlushedAtSeal(ev)) {"));
        // The eviction rollback sits in the unsealed branch only, after a fresh
        // isSealed() re-check that routes the seal race away from it.
        int rollback = collector.indexOf("tyrePressureLatch.rollback(i);");
        assertTrue("rollback present", rollback > 0);
        String around = collector.substring(Math.max(0, rollback - 700), rollback);
        assertTrue("eviction rollback is gated on unsealed",
                around.contains("if (!bus.isSealed()) {"));
        assertTrue("exactly two rollbacks: the publish-failure catch and the unsealed eviction",
                collector.split("tyrePressureLatch\\.rollback\\(i\\);", -1).length == 3);
        assertTrue(collector.contains("if (isDiLink5ProducerProcess()) tyrePressureLatch.disablePersistence();"));
    }

    private static TyreAlarmLatch.Result readLimits(TyreAlarmLatch latch, int kPa, int low, int high) {
        return latch.evaluate(0, kPa, NORMAL, low, high, CRITICAL, T0);
    }

    private static int firesLimits(TyreAlarmLatch latch, int low, int high, int... readings) {
        int fired = 0;
        for (int kPa : readings) {
            TyreAlarmLatch.Result r = readLimits(latch, kPa, low, high);
            if (r != null && r.fireLevel > 0) fired++;
        }
        return fired;
    }

    private static int levelInFile(File file, int wheel) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
                .getJSONArray("wheels").getJSONObject(wheel).getInt("level");
    }

    @Test
    public void anOppositeDirectionReadingIsANewAlarm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertNull(read(latch, 0, 315, NORMAL));
        TyreAlarmLatch.Result over = read(latch, 0, 315, NORMAL);
        assertEquals(1, over.fireLevel);
        assertTrue(over.over);
        // Re-latched in the new direction: it stays silent and re-arms from above.
        assertEquals(0, fires(latch, 0, 316, 316));
        assertEquals(0, fires(latch, 0, 300, 300));
        assertEquals(0, latch.latchedLevel(0));
    }

    @Test
    public void aLoneOppositeGlitchDoesNotReleaseTheLatch() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        // One 400 kPa glitch on a wheel latched low must not make the next low read repeat the push.
        assertEquals(1, fires(latch, 0, 230, 230, 400, 230));
        assertEquals(1, latch.latchedLevel(0));
        assertEquals(0, fires(latch, 0, 230, 230));
    }

    @Test
    public void twoConsecutiveOppositeReadsReleaseTheLatchToANewAlarm() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        assertEquals(0, fires(latch, 0, 400));
        TyreAlarmLatch.Result flipped = read(latch, 0, 400, NORMAL);
        assertEquals(1, flipped.fireLevel);
        assertTrue(flipped.over);
    }

    @Test
    public void aReadingBackInTheOriginalDirectionOrBandCancelsAPendingRelease() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        // 400, back low, 400, back low: never two opposite reads in a row.
        assertEquals(0, fires(latch, 0, 400, 230, 400, 230));
        // A normal read in between breaks the run as well.
        assertEquals(0, fires(latch, 0, 400, 250, 400));
        assertEquals(1, latch.latchedLevel(0));
    }

    @Test
    public void anOppositeDirectionAlarmFiresAfterARestartToo() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        fires(before, 0, 230, 230);
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertEquals(0, fires(after, 0, 230, 230));
        assertEquals(1, fires(after, 0, 315, 315));
    }

    @Test
    public void aChangedLimitRearmsTheLatchedWheel() {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, firesLimits(latch, LOW, HIGH, 230, 230));
        // Low limit lowered to 200: 230 is now normal and the old alarm is gone at once.
        assertNull(readLimits(latch, 230, 200, HIGH));
        assertEquals(0, latch.latchedLevel(0));
        // A real drop under the new limit is a new alarm.
        assertEquals(1, firesLimits(latch, 200, HIGH, 190, 190));
        assertEquals(0, firesLimits(latch, 200, HIGH, 190, 190));
    }

    @Test
    public void aLimitChangeAfterARestartRearmsToo() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch before = new TyreAlarmLatch();
        firesLimits(before, LOW, HIGH, 230, 230);
        before.markDelivered(0);
        before.saveTo(file);

        TyreAlarmLatch after = new TyreAlarmLatch();
        after.restoreFrom(file, T0 + 1_000L);
        assertEquals(1, after.latchedLevel(0));
        assertEquals(1, firesLimits(after, 250, HIGH, 245, 245));
    }

    @Test
    public void aNarrowBandCapsTheMarginAtHalfTheBand() {
        // Band 234..240 is 6 kPa wide, so the margin is 3 kPa, not 5.
        TyreAlarmLatch under = new TyreAlarmLatch();
        assertEquals(1, firesLimits(under, 234, 240, 230, 230));
        assertEquals(0, firesLimits(under, 234, 240, 237, 237));
        assertEquals(0, under.latchedLevel(0));

        TyreAlarmLatch over = new TyreAlarmLatch();
        assertEquals(1, firesLimits(over, 234, 240, 245, 245));
        assertEquals(0, firesLimits(over, 234, 240, 237, 237));
        assertEquals(0, over.latchedLevel(0));
    }

    @Test
    public void anUndeliveredFireIsNotPersisted() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch latch = new TyreAlarmLatch();
        assertEquals(1, fires(latch, 0, 230, 230));
        latch.saveTo(file);
        TyreAlarmLatch restored = new TyreAlarmLatch();
        restored.restoreFrom(file, T0 + 1_000L);
        assertEquals(0, restored.latchedLevel(0));
        assertEquals(1, fires(restored, 0, 230, 230));

        latch.markDelivered(0);
        assertTrue(latch.isDirty());
        latch.saveTo(file);
        restored = new TyreAlarmLatch();
        restored.restoreFrom(file, T0 + 1_000L);
        assertEquals(1, restored.latchedLevel(0));
    }

    @Test
    public void rollbackDropsTheDeliveredMark() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch latch = new TyreAlarmLatch();
        fires(latch, 0, 230, 230);
        latch.markDelivered(0);
        latch.rollback(0);
        assertEquals(1, fires(latch, 0, 230));
        latch.saveTo(file);
        assertEquals(0, levelInFile(file, 0));
    }

    @Test
    public void nothingIsPersistedOrRestoredWhileTheClockIsUnset() throws Exception {
        File file = tmp.newFile("latch.json");
        TyreAlarmLatch cold = new TyreAlarmLatch();
        cold.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, 5_000L);
        assertEquals(1, cold.evaluate(0, 230, NORMAL, LOW, HIGH, CRITICAL, 6_000L).fireLevel);
        cold.markDelivered(0);
        cold.saveTo(file);
        // The save is skipped: writing now would stamp the fire untrusted and
        // overwrite valid on-disk state the cold process never loaded.
        assertEquals(0, file.length());
        assertTrue(cold.isDirty());

        // A record stamped before the floor is ignored even when it is less than 24 h old.
        long floor = com.overdrive.app.parking.ParkingSession.CLOCK_FLOOR_MS;
        String stamped = "{\"wheels\":[{\"level\":1,\"over\":false,\"atMs\":" + (floor - 3_600_000L)
                + ",\"limit\":" + LOW + "}]}";
        Files.write(file.toPath(), stamped.getBytes(StandardCharsets.UTF_8));
        TyreAlarmLatch restored = new TyreAlarmLatch();
        restored.restoreFrom(file, floor + 3_600_000L);
        assertEquals(0, restored.latchedLevel(0));
    }

    @Test
    public void disabledPersistenceNeitherWritesNorRestores() throws Exception {
        File saved = tmp.newFile("saved.json");
        TyreAlarmLatch source = new TyreAlarmLatch();
        fires(source, 0, 230, 230);
        source.markDelivered(0);
        source.saveTo(saved);

        TyreAlarmLatch latch = new TyreAlarmLatch();
        latch.disablePersistence();
        latch.restoreFrom(saved, T0 + 1_000L);
        assertEquals(0, latch.latchedLevel(0));

        File untouched = new File(tmp.getRoot(), "untouched.json");
        fires(latch, 0, 230, 230);
        latch.markDelivered(0);
        assertTrue(latch.saveTo(untouched));
        assertFalse(latch.isDirty());
        assertFalse(untouched.exists());
    }

    @Test
    public void aFailedWriteRetriesThenDisablesPersistence() {
        File badDir = new File(tmp.getRoot(), "missing");
        TyreAlarmLatch latch = new TyreAlarmLatch();
        fires(latch, 0, 230, 230);
        latch.markDelivered(0);
        // A single transient failure keeps the dirty flag: the next pass retries,
        // so a recovered disk still gets the state (a restart before that would
        // otherwise resurrect the previous on-disk latch).
        for (int n = 0; n < TyreAlarmLatch.MAX_WRITE_FAILURES - 1; n++) {
            assertFalse(latch.saveTo(new File(badDir, "latch.json")));
            assertTrue("still retrying after failure " + n, latch.isDirty());
        }
        assertFalse(latch.saveTo(new File(badDir, "latch.json")));
        assertFalse("disabled after the consecutive-failure cap", latch.isDirty());

        // Later changes are neither retried nor written, even where the path is fine.
        File later = new File(tmp.getRoot(), "later.json");
        fires(latch, 1, 230, 230);
        latch.markDelivered(1);
        assertTrue(latch.saveTo(later));
        assertFalse(later.exists());
    }

    @Test
    public void aRecoveredDiskStillGetsTheStateAfterATransientFailure() throws Exception {
        TyreAlarmLatch latch = new TyreAlarmLatch();
        fires(latch, 0, 230, 230);
        latch.markDelivered(0);
        File badDir = new File(tmp.getRoot(), "missing");
        assertFalse(latch.saveTo(new File(badDir, "latch.json")));
        // The disk recovers before the failure cap: the next pass writes.
        assertTrue(latch.isDirty());
        assertTrue(latch.saveTo(tmp.newFile("latch.json")));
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
