package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Queue;

/**
 * Sealion 7 DiLink 5 door-lock fixes (#1910):
 * - {@code BYDAutoOtaDevice.getLFDoorLockStatus()} fallback when {@code getLFDoorLockState()} returns -1
 * - Inverted {@code setAllDoorsLock(int)} wire polarity ({@code 1}=UNLOCK, {@code 2}=LOCK)
 * - Clean failure on armed-unlock refusal so manual/proximity paths fall back to BYD Cloud.
 */
public class Sealion7DoorLockTest {

    public static final class Sealion7OtaDevice {
        int stateReturn = -1;
        int statusReturn = 2;

        public int getLFDoorLockState() { return stateReturn; }
        public int getLFDoorLockStatus() { return statusReturn; }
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
    public void otaProbeAndReaderFallBackToGetLfDoorLockStatusWhenStateReturnsMinusOne() {
        Sealion7OtaDevice device = new Sealion7OtaDevice();
        device.stateReturn = -1;
        device.statusReturn = 2;
        assertEquals("2", DiLink5OtaLockProbe.probe(device).ota);
        assertEquals(2, DiLink5OtaLockProbe.readLockRaw(device));

        device.statusReturn = 1;
        assertEquals("1", DiLink5OtaLockProbe.probe(device).ota);
        assertEquals(1, DiLink5OtaLockProbe.readLockRaw(device));

        // Primary getter still wins when in-domain.
        device.stateReturn = 2;
        device.statusReturn = 1;
        assertEquals("2", DiLink5OtaLockProbe.probe(device).ota);
        assertEquals(2, DiLink5OtaLockProbe.readLockRaw(device));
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
}
