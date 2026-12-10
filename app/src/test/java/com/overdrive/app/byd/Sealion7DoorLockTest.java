package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.Queue;

/**
 * Sealion 7 DiLink 5 door-lock fixes (#1910):
 * - Sealion 7–gated {@code BYDAutoOtaDevice.getLFDoorLockStatus()} fallback when
 *   {@code getLFDoorLockState()} returns -1
 * - Inverted {@code setAllDoorsLock(int)} wire polarity ({@code 1}=UNLOCK, {@code 2}=LOCK)
 * - Clean failure on armed-unlock refusal so manual/proximity paths fall back to BYD Cloud.
 */
public class Sealion7DoorLockTest {

    public static final class Sealion7OtaDevice {
        int stateReturn = -1;
        int statusReturn = 2;
        int statusCalls;

        public int getLFDoorLockState() { return stateReturn; }

        public int getLFDoorLockStatus() {
            statusCalls++;
            return statusReturn;
        }
    }

    private static final class FakeClock implements DiLink5DoorLockControl.Clock {
        long now;
        @Override public long elapsedMs() { return now; }
        @Override public void sleep(long millis) { now += millis; }
    }

    private static final class InvertedTypedPort implements DiLink5DoorLockControl.NativePort {
        int writes;
        int lastWireState = -1;
        Runnable afterWrite;

        @Override public boolean ready() { return true; }
        @Override public int readDriverLock() { return 0; }
        @Override public int writeAllDoors(int state) {
            writes++;
            lastWireState = DiLink5DoorLockControl.wireWriteState(state, true);
            if (afterWrite != null) afterWrite.run();
            return 0;
        }
    }

    private static final class ScriptedOta implements DiLink5DoorLockControl.OtaLfReader {
        final Queue<Integer> script = new ArrayDeque<>();
        int steady;

        ScriptedOta(int steady, int... initial) {
            this.steady = steady;
            for (int v : initial) script.add(v);
        }

        @Override public boolean ready() { return true; }
        @Override public int readLf() { return script.isEmpty() ? steady : script.remove(); }
    }

    @Test
    public void otaProbeFallbackIsStrictlyGatedToSealion7() {
        Sealion7OtaDevice device = new Sealion7OtaDevice();
        device.stateReturn = -1;
        device.statusReturn = 2;

        // Non-Sealion 7 (and unconfirmed default): never calls getLFDoorLockStatus().
        assertEquals("-1", DiLink5OtaLockProbe.probe(device, false).ota);
        assertEquals("-1", DiLink5OtaLockProbe.probe(device).ota);
        assertEquals(0, device.statusCalls);

        // Confirmed Sealion 7: falls back to getLFDoorLockStatus() when primary is out-of-domain.
        assertEquals("2", DiLink5OtaLockProbe.probe(device, true).ota);
        assertEquals(1, device.statusCalls);

        device.statusReturn = 1;
        assertEquals("1", DiLink5OtaLockProbe.probe(device, true).ota);
        assertEquals(2, device.statusCalls);

        // Primary getter still wins when in-domain without touching the fallback.
        device.stateReturn = 2;
        device.statusReturn = 1;
        assertEquals("2", DiLink5OtaLockProbe.probe(device, true).ota);
        assertEquals(2, device.statusCalls);
    }

    @Test
    public void reflectiveOtaReaderResolvesStatusFallbackOnlyWhenAllowed() {
        assertNull(DiLink5DoorLockControl.ReflectiveOtaLfReader.resolveOptionalStatusGetter(
                Sealion7OtaDevice.class, false));
        assertNotNull(DiLink5DoorLockControl.ReflectiveOtaLfReader.resolveOptionalStatusGetter(
                Sealion7OtaDevice.class, true));
    }

    @Test
    public void wireWriteStateInvertsOnlyWhenEnabled() {
        assertEquals(1, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.LOCK, false));
        assertEquals(2, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.UNLOCK, false));
        assertEquals(2, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.LOCK, true));
        assertEquals(1, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.UNLOCK, true));
        assertEquals(0, DiLink5DoorLockControl.wireWriteState(0, true));
    }

    @Test
    public void invertedWritePolarityIsPinnedToVerifiedSealion7Firmware() {
        // Verified Sealion 7 June build -> reversed wire values (2 = LOCK, 1 = UNLOCK).
        boolean verified = DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "DX_BYD_AUTO", 30, "eng.scm.20260603.212028");
        assertTrue(verified);
        assertEquals(2, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.LOCK, verified));
        assertEquals(1, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.UNLOCK, verified));

        // Other Sealion 7 firmwares keep standard values (1 = LOCK, 2 = UNLOCK) until confirmed.
        boolean otherBuild = DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "DX_BYD_AUTO", 30, "eng.scm.20260920.214554");
        assertFalse(otherBuild);
        assertEquals(1, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.LOCK, otherBuild));
        assertEquals(2, DiLink5DoorLockControl.wireWriteState(DiLink5DoorLockControl.UNLOCK, otherBuild));

        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "DX_BYD_AUTO", 30, "eng.scm.20250101.000000"));
        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "DX_BYD_AUTO", 30, null));
        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "DX_BYD_AUTO", 30, ""));

        // Wrong product, SDK, or unconfirmed vehicle model never invert.
        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                false, "DX_BYD_AUTO", 30, "eng.scm.20260603.212028"));
        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "OTHER_AUTO", 30, "eng.scm.20260603.212028"));
        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, null, 30, "eng.scm.20260603.212028"));
        assertFalse(DiLink5DoorLockControl.shouldInvertWritePolarity(
                true, "DX_BYD_AUTO", 31, "eng.scm.20260603.212028"));
    }

    @Test
    public void sealion7OtaLockAndLocalUnlockWriteInvertedWireValuesAndConfirm() {
        FakeClock clock = new FakeClock();
        InvertedTypedPort typed = new InvertedTypedPort();
        ScriptedOta ota = new ScriptedOta(1); // unlocked
        typed.afterWrite = () -> ota.steady = 2; // BCM locks doors

        DiLink5DoorLockControl.Result lockResult = DiLink5DoorLockControl.apply(
                new DiLink5DoorLockControl.OtaReadPort(typed, ota, clock), true, () -> true, () -> true, clock);
        assertTrue(lockResult.reason, lockResult.confirmed);
        assertEquals(1, typed.writes);
        assertEquals(2, typed.lastWireState); // Sealion 7 LOCK wire value = 2

        // Locally locked (ANTI_THEFT_STATUS_R == 0): unlock writes 1 and confirms.
        typed.afterWrite = () -> ota.steady = 1;
        DiLink5DoorLockControl.Result unlockResult = DiLink5DoorLockControl.apply(
                new DiLink5DoorLockControl.OtaReadPort(typed, ota, clock), false, () -> true, () -> true, clock);
        assertTrue(unlockResult.reason, unlockResult.confirmed);
        assertEquals(2, typed.writes);
        assertEquals(1, typed.lastWireState); // Sealion 7 UNLOCK wire value = 1
    }

    @Test
    public void armedUnlockIgnoredByBcmFailsCleanlyForCloudFallback() {
        FakeClock clock = new FakeClock();
        InvertedTypedPort typed = new InvertedTypedPort();
        ScriptedOta ota = new ScriptedOta(2); // locked & armed; BCM ignores local setAllDoorsLock(1)

        DiLink5DoorLockControl.Result result = DiLink5DoorLockControl.apply(
                new DiLink5DoorLockControl.OtaReadPort(typed, ota, clock), false, () -> true, () -> true, clock);
        assertFalse(result.confirmed);
        assertEquals(DiLink5DoorLockControl.Result.Outcome.FAILED, result.outcome);
        assertEquals(1, typed.writes);
        assertEquals(1, typed.lastWireState);
    }

    @Test
    public void typedReadsDoNotQueryVehicleConfigAndAllOtaFallbacksAreSealion7Gated()
            throws Exception {
        String control = read("app/src/main/java/com/overdrive/app/byd/DiLink5DoorLockControl.java");
        int readStart = control.indexOf("    static ReadResult readDriverLock(Object device,");
        int readEnd = control.indexOf("    static ReadResult readDriverLock(NativePort port,", readStart);
        assertTrue(readStart > 0 && readEnd > readStart);
        String readBody = control.substring(readStart, readEnd);
        assertTrue(readBody.contains("new ReflectivePort(device, false)"));
        assertFalse(readBody.contains("isSealion7DoorLockModel"));
        assertFalse(readBody.contains("shouldInvertWritePolarity"));

        // Write entry points pin inverted polarity to verified firmware while OTA readback keeps model gate.
        int setLockedStart = control.indexOf("    static Result setLocked(Object device, boolean locked, BooleanSupplier requestCurrent,\n");
        int setLockedEnd = control.indexOf("    static Result apply(NativePort port,", setLockedStart);
        assertTrue(setLockedStart > 0 && setLockedEnd > setLockedStart);
        assertTrue(control.substring(setLockedStart, setLockedEnd)
                .contains("new ReflectivePort(device, shouldInvertWritePolarity())"));

        int otaWriteStart = control.indexOf("    static Result setLockedViaOta(");
        int otaWriteEnd = control.indexOf("    static final long DILINK5_GATE_EVIDENCE_WRITE_MAX_AGE_MS", otaWriteStart);
        assertTrue(otaWriteStart > 0 && otaWriteEnd > otaWriteStart);
        String otaWriteBody = control.substring(otaWriteStart, otaWriteEnd);
        assertTrue(otaWriteBody.contains("shouldInvertWritePolarity(sealion7,"));
        assertTrue(otaWriteBody.contains("new ReflectivePort(doorLockDevice, invertWrite)"));
        assertTrue(otaWriteBody.contains("new ReflectiveOtaLfReader(otaDevice, sealion7)"));

        int delegatedStart = control.indexOf("    static Result applyWithDelegatedEvidence(Object doorLockDevice,");
        int delegatedEnd = control.indexOf("    static Result applyWithDelegatedEvidence(NativePort typed,", delegatedStart);
        assertTrue(delegatedStart > 0 && delegatedEnd > delegatedStart);
        assertTrue(control.substring(delegatedStart, delegatedEnd)
                .contains("new ReflectivePort(doorLockDevice, shouldInvertWritePolarity())"));

        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        int otaReadStart = collector.indexOf("    private void readDiLink5OtaLock(Object device, String modeGeneration) {");
        int otaReadEnd = collector.indexOf("    public static org.json.JSONArray encodeDiLink5LockReadings(", otaReadStart);
        assertTrue(otaReadStart > 0 && otaReadEnd > otaReadStart);
        String otaReadBody = collector.substring(otaReadStart, otaReadEnd);
        assertTrue(otaReadBody.contains("DiLink5DoorLockControl.isSealion7DoorLockModel()"));

        String probe = read("app/src/main/java/com/overdrive/app/byd/DiLink5OtaLockProbe.java");
        assertTrue(probe.contains("probe(otaDevice, DiLink5DoorLockControl.isSealion7DoorLockModel())"));
    }

    private static String read(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) {
            path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        }
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
