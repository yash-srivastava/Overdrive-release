package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;

/** Runs the production four-door policy against a simulated driver door, with no Android or vehicle runtime. */
public class FourDoorUnlockPolicyTest {
    private static final int UNREADABLE = 0;
    private static final int UNLOCK = 1;
    private static final int LOCK = 2;

    @After public void clearInterrupt() { Thread.interrupted(); }

    /** A parked car: the driver door reads locked until a working unlock lands {@code lagMs} after it. */
    private static final class Car implements FourDoorUnlockPolicy.Port {
        long now = 10_000L;
        int door = LOCK;
        long unlockAt = Long.MAX_VALUE;
        boolean readable = true;
        boolean fourDoorWorks = true;
        long lagMs = 1_000L;
        boolean enabled = true;
        boolean leads;
        long intent = 7L;
        Runnable onWrite;
        Runnable onSleep;
        final List<Long> fourDoorWrites = new ArrayList<>();
        /** True for each recorded unlock, false for each recorded miss. */
        final List<Boolean> recorded = new ArrayList<>();
        int misses;

        public boolean aborted() { return false; }
        public boolean enabled() { return enabled; }
        public boolean diLink5() { return false; }
        public String blockReason() { return null; }
        public boolean requestExpired() { return false; }

        public int readDoor() {
            if (now >= unlockAt) door = UNLOCK;
            return readable ? door : UNREADABLE;
        }

        public RemoteKeySequence.IntentWrite write(long expected) {
            if (intent != expected) return null;
            intent++;
            fourDoorWrites.add(now);
            if (fourDoorWorks) unlockAt = Math.min(unlockAt, now + lagMs);
            if (onWrite != null) onWrite.run();
            return new RemoteKeySequence.IntentWrite(intent, 0);
        }

        public long doorIntent() { return intent; }
        public long elapsedMs() { return now; }

        public void sleep(long millis) {
            now += millis;
            if (onSleep != null) onSleep.run();
        }

        public void log(String message) {}
        public void warn(String message) {}
        public boolean leadsUnlock() { return leads; }

        public void worked() {
            leads = true;
            misses = 0;
            recorded.add(true);
        }

        public boolean missed() {
            recorded.add(false);
            if (++misses == UnlockMethodMemory.MISSES_TO_FORGET) leads = false;
            return !leads;
        }
    }

    /**
     * The regular local unlock (typed rail or remote-key frames). It registers one door intent like
     * {@code unlockConfirmed}. When it works the door reads unlocked after 600 ms; when the car ignores it,
     * it gives up after its two 4 s windows.
     */
    private static final class RegularUnlock implements BooleanSupplier {
        final Car car;
        final boolean works;
        int calls;
        long calledAt = -1L;
        Runnable during;

        RegularUnlock(Car car, boolean works) {
            this.car = car;
            this.works = works;
        }

        public boolean getAsBoolean() {
            calls++;
            calledAt = car.now;
            car.intent++;
            if (during != null) during.run();
            if (works) {
                car.unlockAt = Math.min(car.unlockAt, car.now + 600L);
                car.now += 600L;
                return true;
            }
            car.now += 9_000L;
            return false;
        }
    }

    @Test
    public void aCarTheFourDoorWriteUnlockedBeforeGetsItFirst() {
        Car car = new Car();
        car.leads = true;
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals("the regular unlock never ran", 0, regular.calls);
        assertEquals(Collections.singletonList(10_000L), car.fourDoorWrites);
        assertEquals("returned on the first unlocked read, 1 s after the write", 11_000L, car.now);
    }

    @Test
    public void aCarTheFourDoorWriteNeverUnlockedKeepsTheRegularUnlockFirst() {
        Car car = new Car();
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals(1, regular.calls);
        assertTrue(car.fourDoorWrites.isEmpty());
        assertTrue(car.recorded.isEmpty());
    }

    @Test
    public void theFourDoorWriteGoesFirstOnceItUnlockedTheCarAfterTheRegularUnlockFailed() {
        Car car = new Car();
        FourDoorUnlockPolicy policy = new FourDoorUnlockPolicy();

        assertTrue(policy.unlock(car, true, 1, new RegularUnlock(car, false)));
        assertEquals(Collections.singletonList(true), car.recorded);

        car.door = LOCK;
        car.unlockAt = Long.MAX_VALUE;
        RegularUnlock next = new RegularUnlock(car, false);
        long pressedAt = car.now;
        assertTrue(policy.unlock(car, true, 1, next));
        assertEquals("the next press skips the ignored regular unlock", 0, next.calls);
        assertEquals(pressedAt + 1_000L, car.now);
    }

    @Test
    public void anUnlockedReadIsNoProofWhenTheDoorWasUnreadableBeforeTheWrite() {
        Car car = new Car();
        car.readable = false;
        car.onWrite = () -> car.readable = true;

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, new RegularUnlock(car, false)));

        assertEquals(1, car.fourDoorWrites.size());
        assertTrue(car.recorded.isEmpty());
    }

    @Test
    public void aLeadThatLeavesTheDoorLockedFallsBackToTheRegularUnlockAndIsKept() {
        Car car = new Car();
        car.leads = true;
        car.fourDoorWorks = false;
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals("the regular unlock ran when the 4 s lead window ended", 14_000L, regular.calledAt);
        assertEquals("no second four-door write once the regular unlock worked", 1, car.fourDoorWrites.size());
        assertEquals(Collections.singletonList(false), car.recorded);
        assertTrue("one miss does not forget it", car.leads);
    }

    @Test
    public void aLeadIgnoredWhileTheCarSleptIsSentAgainAfterTheRegularUnlockWokeIt() {
        Car car = new Car();
        car.leads = true;
        car.fourDoorWorks = false;
        RegularUnlock regular = new RegularUnlock(car, false);
        regular.during = () -> car.fourDoorWorks = true;

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals(1, regular.calls);
        assertEquals(2, car.fourDoorWrites.size());
        assertEquals("missed, then worked", Arrays.asList(false, true), car.recorded);
    }

    @Test
    public void aCarThatStoppedTakingTheFourDoorWriteReportsFailureAndDropsTheLeadOnTheSecondMiss() {
        Car car = new Car();
        car.leads = true;
        car.fourDoorWorks = false;
        RegularUnlock regular = new RegularUnlock(car, false);

        assertFalse(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals(1, regular.calls);
        assertEquals(2, car.fourDoorWrites.size());
        assertEquals(Collections.singletonList(false), car.recorded);
        assertTrue(car.leads);

        assertFalse(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));
        assertFalse(car.leads);
    }

    @Test
    public void aDoorUnreadableAfterTheLeadTrustsTheWriteAndKeepsTheLead() {
        Car car = new Car();
        car.leads = true;
        car.onWrite = () -> car.readable = false;
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals(0, regular.calls);
        assertTrue(car.recorded.isEmpty());
    }

    @Test
    public void aNewerDoorCommandDuringTheLeadEndsTheUnlockWithoutTheRegularOne() {
        Car car = new Car();
        car.leads = true;
        car.fourDoorWorks = false;
        car.onSleep = () -> {
            if (car.now == 10_500L) car.intent++;
        };
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals("an older unlock never re-asserts itself over a newer lock", 0, regular.calls);
        assertTrue(car.recorded.isEmpty());
    }

    @Test
    public void proximityReSendsNeverLeadWithTheFourDoorWrite() {
        Car car = new Car();
        car.leads = true;
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, false, 1, regular));

        assertEquals(1, regular.calls);
        assertTrue(car.fourDoorWrites.isEmpty());
    }

    @Test
    public void theConfigSwitchStopsTheLeadToo() {
        Car car = new Car();
        car.leads = true;
        car.enabled = false;
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals(1, regular.calls);
        assertTrue(car.fourDoorWrites.isEmpty());
    }

    @Test
    public void aDoorThatAlreadyReadsUnlockedSkipsTheLead() {
        Car car = new Car();
        car.leads = true;
        car.door = UNLOCK;
        RegularUnlock regular = new RegularUnlock(car, true);

        assertTrue(new FourDoorUnlockPolicy().unlock(car, true, 1, regular));

        assertEquals(1, regular.calls);
        assertTrue(car.fourDoorWrites.isEmpty());
        assertEquals(Arrays.asList(), car.recorded);
    }
}
