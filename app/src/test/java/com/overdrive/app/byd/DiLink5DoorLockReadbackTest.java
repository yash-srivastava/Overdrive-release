package com.overdrive.app.byd;

import static org.junit.Assert.*;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class DiLink5DoorLockReadbackTest {
    private static final class FakeClock implements DiLink5DoorLockControl.Clock {
        long now = 100_000L;
        public long elapsedMs() { return now; }
        public void sleep(long millis) { now += millis; }
    }

    private static final class Port implements DiLink5DoorLockControl.NativePort {
        boolean ready = true;
        int state = DiLink5DoorLockControl.LOCK;
        int readinessChecks;
        int reads;
        int writes;
        Runnable afterReady;
        Runnable afterRead;
        Exception failure;

        public boolean ready() {
            readinessChecks++;
            if (afterReady != null) afterReady.run();
            return ready;
        }

        public int readDriverLock() throws Exception {
            reads++;
            if (failure != null) throw failure;
            int value = state;
            if (afterRead != null) afterRead.run();
            return value;
        }

        public int writeAllDoors(int value) {
            writes++;
            return 0;
        }
    }

    @Test public void lockedCabinReadingMapsToTheAppLockedDomain() {
        Port port = new Port();
        FakeClock clock = new FakeClock();
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        assertEquals(1, result.nativeState);
        assertEquals(2, result.state);
        assertEquals(clock.now, result.observedAtElapsedMs);
        assertEquals(1, port.reads);
        assertEquals(2, port.readinessChecks);
        assertEquals(0, port.writes);
    }

    @Test public void unlockedCabinReadingMapsToTheAppUnlockedDomain() {
        Port port = new Port();
        port.state = DiLink5DoorLockControl.UNLOCK;
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, new FakeClock());
        assertEquals(2, result.nativeState);
        assertEquals(1, result.state);
        assertEquals(0, port.writes);
    }

    @Test public void invalidCabinValuesNeverBecomeAValidNormalizedState() {
        for (int raw : new int[]{0, -1, -10011, 3, 255, 65534, 65535, Integer.MIN_VALUE}) {
            Port port = new Port();
            port.state = raw;
            DiLink5DoorLockControl.ReadResult result =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, new FakeClock());
            assertEquals(raw, result.nativeState);
            assertEquals(0, result.state);
            assertTrue(result.reason.contains("unavailable"));
            assertEquals(0, port.writes);
        }
    }

    @Test public void unavailableAdapterDoesNotReadOrWriteTheSdk() {
        Port port = new Port();
        port.ready = false;
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, new FakeClock());
        assertEquals(0, result.state);
        assertEquals(0, port.reads);
        assertEquals(0, port.writes);
        assertTrue(result.reason.contains("adapter unavailable"));
    }

    @Test public void sourceRevocationDuringReadinessPreventsTheGetter() {
        Port port = new Port();
        AtomicBoolean current = new AtomicBoolean(true);
        port.afterReady = () -> current.set(false);
        assertEquals(0, DiLink5DoorLockControl.readDriverLock(
                port, current::get, new FakeClock()).state);
        assertEquals(0, port.reads);
    }

    @Test public void sourceRevocationDuringTheGetterRetiresItsValue() {
        Port port = new Port();
        AtomicBoolean current = new AtomicBoolean(true);
        port.afterRead = () -> current.set(false);
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, current::get, new FakeClock());
        assertEquals(0, result.state);
        assertEquals(1, port.reads);
        assertTrue(result.reason.contains("source changed"));
    }

    @Test public void adapterLostDuringTheGetterRetiresItsValue() {
        Port port = new Port();
        port.afterRead = () -> port.ready = false;
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, new FakeClock());
        assertEquals(0, result.state);
        assertTrue(result.reason.contains("adapter lost"));
    }

    @Test public void slowPostReadReadinessCannotRestampTheNativeObservation() {
        Port port = new Port();
        FakeClock clock = new FakeClock();
        port.afterRead = () -> clock.now += 400L;
        port.afterReady = () -> {
            if (port.readinessChecks == 2) clock.now += 5_000L;
        };
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        assertEquals(100_400L, result.observedAtElapsedMs);
        assertEquals(105_400L, clock.now);
        assertEquals(2, result.state);
    }

    @Test public void failedNativeGetterPublishesUnknownWithTheFailureTime() {
        Port port = new Port();
        port.failure = new IllegalStateException("native read unavailable");
        FakeClock clock = new FakeClock();
        DiLink5DoorLockControl.ReadResult result =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        assertEquals(0, result.state);
        assertEquals(clock.now, result.observedAtElapsedMs);
        assertTrue(result.reason.contains("IllegalStateException"));
        assertEquals(0, port.writes);
    }

    @Test public void anExpiredSourceNeverTouchesThePort() {
        Port port = new Port();
        assertEquals(0, DiLink5DoorLockControl.readDriverLock(
                port, () -> false, new FakeClock()).state);
        assertEquals(0, port.readinessChecks);
        assertEquals(0, port.reads);
    }

    @Test public void unknownSdkLayoutFailsClosedWithoutATypedFallback() {
        DiLink5DoorLockControl.ReadResult result = DiLink5DoorLockControl.readDriverLock(
                new Object(), () -> true, new FakeClock());
        assertEquals(0, result.state);
        assertTrue(result.reason.contains("rail unavailable"));
    }

    @Test public void interruptedGetterRetiresTheReadingAndPreservesInterruption() {
        Port port = new Port();
        port.failure = new InterruptedException();
        try {
            assertEquals(0, DiLink5DoorLockControl.readDriverLock(
                    port, () -> true, new FakeClock()).state);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void readBackoffActivatesAfterThresholdAndEscalatesToCap() {
        DiLink5DoorLockControl.ReadBackoff backoff = new DiLink5DoorLockControl.ReadBackoff();
        Object device = new Object();
        FakeClock clock = new FakeClock();
        Port port = new Port();
        port.state = 0;

        for (int i = 1; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD; i++) {
            assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(device, "gen1", r, clock.now);
            assertEquals(i, backoff.consecutiveFailures());
            assertEquals(0L, backoff.nextProbeAtElapsedMs());
            clock.now += 1_200L;
        }

        long[] expectedSteps = DiLink5DoorLockControl.ReadBackoff.STEP_MS;
        assertEquals(60_000L, expectedSteps[expectedSteps.length - 1]);
        for (int step = 0; step <= expectedSteps.length + 2; step++) {
            long expectedDelay = expectedSteps[Math.min(step, expectedSteps.length - 1)];
            assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            long observedAt = r.observedAtElapsedMs;
            backoff.record(device, "gen1", r, clock.now);
            assertEquals(clock.now + expectedDelay, backoff.nextProbeAtElapsedMs());

            DiLink5DoorLockControl.ReadResult cached =
                    backoff.cachedResultIfBackingOff(device, "gen1", clock.now + expectedDelay - 1L);
            assertSame(r, cached);
            assertEquals(0, cached.state);
            assertEquals(observedAt, cached.observedAtElapsedMs);

            clock.now += expectedDelay;
        }
    }

    @Test public void readBackoffRequiresSameFailureToEscalate() {
        DiLink5DoorLockControl.ReadBackoff backoff = new DiLink5DoorLockControl.ReadBackoff();
        Object device = new Object();
        FakeClock clock = new FakeClock();
        Port port = new Port();

        port.state = 0;
        for (int i = 0; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD - 1; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(device, "gen1", r, clock.now);
            clock.now += 1_200L;
        }
        assertEquals(DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD - 1,
                backoff.consecutiveFailures());

        port.state = -1;
        DiLink5DoorLockControl.ReadResult differentRaw =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        backoff.record(device, "gen1", differentRaw, clock.now);
        assertEquals(1, backoff.consecutiveFailures());
        assertEquals(0L, backoff.nextProbeAtElapsedMs());
        assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));

        port.failure = new IllegalStateException("transient 1");
        DiLink5DoorLockControl.ReadResult exc1 =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        backoff.record(device, "gen1", exc1, clock.now);
        assertEquals(1, backoff.consecutiveFailures());
        assertEquals(0L, backoff.nextProbeAtElapsedMs());

        port.failure = new ClassCastException("String cannot be cast to Integer");
        for (int i = 1; i <= DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(device, "gen1", r, clock.now);
            assertEquals(i, backoff.consecutiveFailures());
            clock.now += 1_200L;
        }
        assertNotNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
    }

    @Test public void workingTypedReadNeverDelaysLockUnlockTransitions() {
        DiLink5DoorLockControl.ReadBackoff backoff = new DiLink5DoorLockControl.ReadBackoff();
        Object device = new Object();
        FakeClock clock = new FakeClock();
        Port port = new Port();

        port.state = DiLink5DoorLockControl.LOCK;
        DiLink5DoorLockControl.ReadResult r1 =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        backoff.record(device, "gen1", r1, clock.now);
        assertEquals(2, r1.state);
        assertEquals(0, backoff.consecutiveFailures());
        assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));

        port.failure = new IllegalStateException("passing binder hiccup");
        for (int i = 0; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD - 1; i++) {
            clock.now += 1_200L;
            assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
            DiLink5DoorLockControl.ReadResult failed =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(device, "gen1", failed, clock.now);
            assertEquals(0, failed.state);
            assertEquals(0L, backoff.nextProbeAtElapsedMs());
        }

        port.failure = null;
        port.state = DiLink5DoorLockControl.UNLOCK;
        clock.now += 1_200L;
        assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
        DiLink5DoorLockControl.ReadResult r2 =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        backoff.record(device, "gen1", r2, clock.now);
        assertEquals(1, r2.state);
        assertEquals(0, backoff.consecutiveFailures());
        assertEquals(0L, backoff.nextProbeAtElapsedMs());
    }

    @Test public void readBackoffResetsOnValidReadDeviceChangeOrModeChange() {
        DiLink5DoorLockControl.ReadBackoff backoff = new DiLink5DoorLockControl.ReadBackoff();
        Object deviceA = new Object();
        Object deviceB = new Object();
        FakeClock clock = new FakeClock();
        Port port = new Port();
        port.state = -1;

        for (int i = 0; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(deviceA, "gen1", r, clock.now);
            clock.now += 1_200L;
        }
        assertNotNull(backoff.cachedResultIfBackingOff(deviceA, "gen1", clock.now));

        // Different device resets immediately.
        assertNull(backoff.cachedResultIfBackingOff(deviceB, "gen1", clock.now));
        assertEquals(0, backoff.consecutiveFailures());

        // Re-arm backoff, then change modeGeneration.
        for (int i = 0; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(deviceA, "gen1", r, clock.now);
            clock.now += 1_200L;
        }
        assertNotNull(backoff.cachedResultIfBackingOff(deviceA, "gen1", clock.now));
        assertNull(backoff.cachedResultIfBackingOff(deviceA, "gen2", clock.now));
        assertEquals(0, backoff.consecutiveFailures());

        // Re-arm backoff, then record a valid LOCK read (e.g., from an on-demand call).
        for (int i = 0; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(deviceA, "gen2", r, clock.now);
            clock.now += 1_200L;
        }
        assertNotNull(backoff.cachedResultIfBackingOff(deviceA, "gen2", clock.now));
        port.state = DiLink5DoorLockControl.LOCK;
        DiLink5DoorLockControl.ReadResult valid =
                DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
        backoff.record(deviceA, "gen2", valid, clock.now);
        assertEquals(0, backoff.consecutiveFailures());
        assertEquals(0L, backoff.nextProbeAtElapsedMs());
        assertNull(backoff.cachedResultIfBackingOff(deviceA, "gen2", clock.now));
    }

    @Test public void readBackoffIgnoresTransientAdapterDisconnectionAndHandlesExceptions() {
        DiLink5DoorLockControl.ReadBackoff backoff = new DiLink5DoorLockControl.ReadBackoff();
        Object device = new Object();
        FakeClock clock = new FakeClock();
        Port port = new Port();
        port.ready = false;

        for (int i = 0; i < 10; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(device, "gen1", r, clock.now);
            assertEquals(0, backoff.consecutiveFailures());
            assertNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
            clock.now += 1_200L;
        }

        port.ready = true;
        port.failure = new IllegalStateException("remote exception");
        for (int i = 0; i < DiLink5DoorLockControl.ReadBackoff.FAILURE_THRESHOLD; i++) {
            DiLink5DoorLockControl.ReadResult r =
                    DiLink5DoorLockControl.readDriverLock(port, () -> true, clock);
            backoff.record(device, "gen1", r, clock.now);
            clock.now += 1_200L;
        }
        assertNotNull(backoff.cachedResultIfBackingOff(device, "gen1", clock.now));
    }
}
