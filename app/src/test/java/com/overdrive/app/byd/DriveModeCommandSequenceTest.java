package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public class DriveModeCommandSequenceTest {

    @Test
    public void confirmedDaemonWriteSkipsTheHelper() {
        FakeLegs legs = new FakeLegs(true, DriveModeCommandSequence.HelperResult.CONFIRMED, true, true);
        assertTrue(DriveModeCommandSequence.run(1, true, legs, () -> true));
        assertEquals(Arrays.asList("daemon:1"), legs.calls);
    }

    @Test
    public void unconfirmedDaemonWriteFallsBackToTheHelper() {
        FakeLegs legs = new FakeLegs(false, DriveModeCommandSequence.HelperResult.CONFIRMED, true, true);
        assertTrue(DriveModeCommandSequence.run(3, true, legs, () -> true));
        assertEquals(Arrays.asList("daemon:3", "helper:3"), legs.calls);
    }

    @Test
    public void unverifiedHelperWriteIsConfirmedWithoutAnotherWrite() {
        FakeLegs legs = new FakeLegs(
                false, DriveModeCommandSequence.HelperResult.WRITTEN_UNVERIFIED, true, true);
        assertTrue(DriveModeCommandSequence.run(2, true, legs, () -> true));
        assertEquals(Arrays.asList("daemon:2", "helper:2", "confirm:2"), legs.calls);
    }

    @Test
    public void unverifiedHelperWriteThatNeverShowsRunsTheFallbackChain() {
        FakeLegs legs = new FakeLegs(
                false, DriveModeCommandSequence.HelperResult.WRITTEN_UNVERIFIED, false, true);
        assertTrue(DriveModeCommandSequence.run(2, true, legs, () -> true));
        assertEquals(Arrays.asList("daemon:2", "helper:2", "confirm:2", "fallback:2"), legs.calls);
    }

    @Test
    public void failedHelperGoesStraightToTheFallbackChain() {
        FakeLegs legs = new FakeLegs(false, DriveModeCommandSequence.HelperResult.FAILED, true, false);
        assertFalse(DriveModeCommandSequence.run(1, true, legs, () -> true));
        assertEquals(Arrays.asList("daemon:1", "helper:1", "fallback:1"), legs.calls);
    }

    @Test
    public void withoutDaemonFirstTheHelperLeads() {
        FakeLegs legs = new FakeLegs(true, DriveModeCommandSequence.HelperResult.FAILED, true, true);
        assertTrue(DriveModeCommandSequence.run(4, false, legs, () -> true));
        assertEquals(Arrays.asList("helper:4", "fallback:4"), legs.calls);
    }

    @Test
    public void supersededRequestStartsNothingNew() {
        FakeLegs stale = new FakeLegs(true, DriveModeCommandSequence.HelperResult.CONFIRMED, true, true);
        assertFalse(DriveModeCommandSequence.run(1, true, stale, () -> false));
        assertTrue(stale.calls.isEmpty());

        boolean[] current = {true};
        FakeLegs overtaken = new FakeLegs(false, DriveModeCommandSequence.HelperResult.FAILED, true, true);
        overtaken.onDaemon = () -> current[0] = false;
        assertFalse(DriveModeCommandSequence.run(3, true, overtaken, () -> current[0]));
        assertEquals(Arrays.asList("daemon:3"), overtaken.calls);
    }

    @Test
    public void supersededHelperWriteStillSettlesBeforeTheNewerRequestRuns() {
        boolean[] current = {true};
        FakeLegs landed = new FakeLegs(
                false, DriveModeCommandSequence.HelperResult.WRITTEN_UNVERIFIED, true, true);
        landed.onHelper = () -> current[0] = false;
        assertTrue(DriveModeCommandSequence.run(2, true, landed, () -> current[0]));
        assertEquals(Arrays.asList("daemon:2", "helper:2", "confirm:2"), landed.calls);

        current[0] = true;
        FakeLegs neverShown = new FakeLegs(
                false, DriveModeCommandSequence.HelperResult.WRITTEN_UNVERIFIED, false, true);
        neverShown.onHelper = () -> current[0] = false;
        assertFalse(DriveModeCommandSequence.run(2, true, neverShown, () -> current[0]));
        assertEquals(Arrays.asList("daemon:2", "helper:2", "confirm:2"), neverShown.calls);
    }

    @Test
    public void supersededHelperConfirmationAlsoShowsInTheDaemonReadbackFirst() {
        boolean[] current = {true};
        FakeLegs overtaken = new FakeLegs(false, DriveModeCommandSequence.HelperResult.CONFIRMED, false, true);
        overtaken.onHelper = () -> current[0] = false;
        assertTrue(DriveModeCommandSequence.run(3, true, overtaken, () -> current[0]));
        assertEquals(Arrays.asList("daemon:3", "helper:3", "confirm:3"), overtaken.calls);

        FakeLegs latest = new FakeLegs(false, DriveModeCommandSequence.HelperResult.CONFIRMED, false, true);
        assertTrue(DriveModeCommandSequence.run(3, true, latest, () -> true));
        assertEquals(Arrays.asList("daemon:3", "helper:3"), latest.calls);
    }

    @Test
    public void lockBypassRunsOnlyTheHelper() {
        FakeLegs confirmed = new FakeLegs(true, DriveModeCommandSequence.HelperResult.CONFIRMED, true, true);
        assertTrue(DriveModeCommandSequence.runHelperOnly(1, confirmed, () -> true));
        assertEquals(Arrays.asList("helper:1"), confirmed.calls);

        FakeLegs unverified = new FakeLegs(
                true, DriveModeCommandSequence.HelperResult.WRITTEN_UNVERIFIED, true, true);
        assertFalse(DriveModeCommandSequence.runHelperOnly(2, unverified, () -> true));
        assertEquals(Arrays.asList("helper:2"), unverified.calls);

        FakeLegs stale = new FakeLegs(true, DriveModeCommandSequence.HelperResult.CONFIRMED, true, true);
        assertFalse(DriveModeCommandSequence.runHelperOnly(3, stale, () -> false));
        assertTrue(stale.calls.isEmpty());
    }

    @Test
    public void launchOutcomesMapToHelperResults() {
        assertEquals(DriveModeCommandSequence.HelperResult.CONFIRMED,
                DriveModeCommandSequence.helperResult(VehicleActuatorBridge.LaunchOutcome.SUCCESS));
        assertEquals(DriveModeCommandSequence.HelperResult.WRITTEN_UNVERIFIED,
                DriveModeCommandSequence.helperResult(VehicleActuatorBridge.LaunchOutcome.UNVERIFIED));
        for (VehicleActuatorBridge.LaunchOutcome failed : new VehicleActuatorBridge.LaunchOutcome[] {
                VehicleActuatorBridge.LaunchOutcome.FAILURE,
                VehicleActuatorBridge.LaunchOutcome.TIMEOUT,
                VehicleActuatorBridge.LaunchOutcome.INTERRUPTED,
                null}) {
            assertEquals(DriveModeCommandSequence.HelperResult.FAILED,
                    DriveModeCommandSequence.helperResult(failed));
        }
    }

    @Test
    public void freeLockRunsTheLockedLegsAndReleasesIt() {
        ReentrantLock lock = new ReentrantLock();
        AtomicLong heldSince = new AtomicLong();
        boolean[] sawHeld = {false};
        assertTrue(DriveModeCommandSequence.runLatest(lock, heldSince, 20_000L, () -> 5L, () -> true,
                () -> sawHeld[0] = lock.isHeldByCurrentThread() && heldSince.get() == 5L,
                () -> { throw new AssertionError("unlocked path"); }));
        assertTrue(sawHeld[0]);
        assertFalse(lock.isLocked());
        assertEquals(0L, heldSince.get());
    }

    @Test
    public void waitingRequestGivesWayToANewerOne() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        AtomicLong heldSince = new AtomicLong();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdLock(lock, held, release);
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS));
            heldSince.set(1_000L);
            AtomicBoolean current = new AtomicBoolean(true);
            AtomicBoolean ran = new AtomicBoolean();
            Thread superseder = new Thread(() -> {
                sleepQuietly(120L);
                current.set(false);
            });
            superseder.start();
            assertFalse(DriveModeCommandSequence.runLatest(lock, heldSince, 20_000L, () -> 2_000L,
                    current::get, () -> ran.getAndSet(true), () -> ran.getAndSet(true)));
            assertFalse(ran.get());
            superseder.join(5_000L);
        } finally {
            release.countDown();
            holder.join(5_000L);
        }
    }

    @Test
    public void stuckHolderIsBypassedAfterTheLimit() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        AtomicLong heldSince = new AtomicLong();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = holdLock(lock, held, release);
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS));
            heldSince.set(1_000L);
            List<String> ran = new ArrayList<>();
            assertTrue(DriveModeCommandSequence.runLatest(lock, heldSince, 20_000L, () -> 21_000L,
                    () -> true, () -> ran.add("locked"), () -> ran.add("unlocked")));
            assertEquals(Arrays.asList("unlocked"), ran);
        } finally {
            release.countDown();
            holder.join(5_000L);
        }
    }

    private static Thread holdLock(ReentrantLock lock, CountDownLatch held, CountDownLatch release) {
        Thread holder = new Thread(() -> {
            lock.lock();
            try {
                held.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        holder.start();
        return holder;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class FakeLegs implements DriveModeCommandSequence.Legs {
        final List<String> calls = new ArrayList<>();
        private final boolean daemon;
        private final DriveModeCommandSequence.HelperResult helper;
        private final boolean confirm;
        private final boolean fallback;
        Runnable onDaemon = () -> {};
        Runnable onHelper = () -> {};

        FakeLegs(boolean daemon, DriveModeCommandSequence.HelperResult helper,
                boolean confirm, boolean fallback) {
            this.daemon = daemon;
            this.helper = helper;
            this.confirm = confirm;
            this.fallback = fallback;
        }

        @Override
        public boolean daemonWrite(int configMode) {
            calls.add("daemon:" + configMode);
            onDaemon.run();
            return daemon;
        }

        @Override
        public DriveModeCommandSequence.HelperResult helper(int configMode) {
            calls.add("helper:" + configMode);
            onHelper.run();
            return helper;
        }

        @Override
        public boolean confirm(int configMode) {
            calls.add("confirm:" + configMode);
            return confirm;
        }

        @Override
        public boolean fallback(int configMode) {
            calls.add("fallback:" + configMode);
            return fallback;
        }
    }
}
