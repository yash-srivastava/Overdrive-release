package com.overdrive.app.byd.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class UnlockCloudLegTest {
    private static final int UNLOCK = 1;
    private static final int LOCK = 2;

    private final AtomicInteger door = new AtomicInteger(LOCK);

    private static CommandResult unknown() {
        return CommandResult.unknown(VehicleCommandRouter.Path.CLOUD, "", 0L, null);
    }

    private static CommandResult failed() {
        return CommandResult.failed(VehicleCommandRouter.Path.CLOUD, "", 0L, null);
    }

    /** A leg that waits for BYD's result until something interrupts it, as the router's does. */
    private static CommandResult waitForInterrupt() {
        try {
            Thread.sleep(20_000L);
            return failed();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return unknown();
        }
    }

    @Test(timeout = 15_000L)
    public void anUnlockedDoorEndsTheWaitForBydsAnswerAndCounts() throws Exception {
        Thread request = Thread.currentThread();
        UnlockCloudLeg leg = UnlockCloudLeg.run(() -> {
            assertSame("the step-up approval lives on the request thread", request, Thread.currentThread());
            door.set(UNLOCK);
            return waitForInterrupt();
        }, () -> false, door::get, UnlockCloudLeg.lockRequests());

        assertTrue(leg.landed);
        assertTrue(leg.sent());
        assertFalse("the request goes on uninterrupted", Thread.currentThread().isInterrupted());
    }

    @Test(timeout = 15_000L)
    public void aFailedResultStillWaitsForTheDoor() throws Exception {
        long started = System.nanoTime();
        UnlockCloudLeg leg = UnlockCloudLeg.run(UnlockCloudLegTest::unknown, () -> false,
                () -> System.nanoTime() - started > 1_000_000_000L ? UNLOCK : LOCK, UnlockCloudLeg.lockRequests());

        assertTrue(leg.landed);
        assertEquals(VehicleCommandRouter.Outcome.UNKNOWN, leg.result.outcome);
    }

    @Test(timeout = 5_000L)
    public void aCommandThatNeverLeftDoesNotWait() throws Exception {
        UnlockCloudLeg leg = UnlockCloudLeg.run(UnlockCloudLegTest::failed, () -> false, door::get,
                UnlockCloudLeg.lockRequests());

        assertFalse(leg.sent());
        assertFalse(leg.landed);
        assertFalse(leg.superseded);
    }

    @Test(timeout = 15_000L)
    public void aLockAskedForMeanwhileCancelsTheUnlock() throws Exception {
        UnlockCloudLeg leg = UnlockCloudLeg.run(() -> {
            UnlockCloudLeg.noteLockRequested();
            return waitForInterrupt();
        }, () -> false, door::get, UnlockCloudLeg.lockRequests());

        assertTrue(leg.superseded);
        assertFalse(leg.landed);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test(timeout = 15_000L)
    public void anUnreadableDoorIsNoProof() throws Exception {
        UnlockCloudLeg leg = UnlockCloudLeg.run(UnlockCloudLegTest::unknown, () -> false, () -> {
            throw new IllegalStateException("no door device");
        }, UnlockCloudLeg.lockRequests());

        assertFalse(leg.landed);
    }

    @Test(timeout = 5_000L)
    public void aCommandBydRefusedIsNotSentAndDoesNotWait() throws Exception {
        UnlockCloudLeg leg = UnlockCloudLeg.run(UnlockCloudLegTest::unknown, () -> true, door::get,
                UnlockCloudLeg.lockRequests());

        assertFalse(leg.sent());
        assertFalse(leg.landed);
    }

    @Test(timeout = 15_000L)
    public void aLockAskedForSinceTheRequestBeganCancelsIt() throws Exception {
        long before = UnlockCloudLeg.lockRequests();
        UnlockCloudLeg.noteLockRequested();
        UnlockCloudLeg leg = UnlockCloudLeg.run(UnlockCloudLegTest::waitForInterrupt, () -> false, door::get, before);

        assertTrue(leg.superseded);
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
