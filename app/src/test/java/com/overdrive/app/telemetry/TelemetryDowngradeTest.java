package com.overdrive.app.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Field;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class TelemetryDowngradeTest {
    private static final long WAIT_SECONDS = 2L;
    private final TelemetryDataCollector collector = new TelemetryDataCollector();
    private DaemonLogger.Config previousLogger;

    @Before
    public void silenceLogger() {
        previousLogger = DaemonLogger.getConfig();
        DaemonLogger.configure(new DaemonLogger.Config().withConsoleLog(false).withFileLog(false));
    }

    @After
    public void stopCollector() {
        try {
            collector.forceStopPolling();
        } finally {
            DaemonLogger.configure(previousLogger);
        }
    }

    @Test
    public void canceledCallbackCannotConsumeReplacementOnSameExecutor() throws Exception {
        ManualExecutor executor = startManual();
        Object lock = get("pollingLock");
        Ticket replacement;
        long generation;
        Thread oldCallback;
        synchronized (lock) {
            Ticket old = task();
            oldCallback = startBlocked(old);
            collector.setOverlayRecordingActive(true);
            assertTrue(old.isCancelled());
            collector.setOverlayRecordingActive(false);
            replacement = task();
            assertNotSame(old, replacement);
            generation = number("activePollingGeneration");
        }
        awaitExit(oldCallback);
        synchronized (lock) {
            assertSame("replacement hold must survive", replacement, task());
            assertEquals(500L, number("scheduledIntervalMs"));
            assertEquals(generation, number("activePollingGeneration"));
            assertEquals(1, executor.pollSchedules);
            replacement.run();
            assertNull(task());
            assertEquals(1000L, number("scheduledIntervalMs"));
            assertEquals(generation + 1L, number("activePollingGeneration"));
            assertEquals(2, executor.pollSchedules);
        }
    }

    @Test
    public void callbackFromStoppedExecutorCannotConsumeRestartedHold() throws Exception {
        checkRestart(false);
    }

    @Test
    public void callbackFromForceStoppedExecutorCannotConsumeRestartedHold() throws Exception {
        checkRestart(true);
    }

    @Test
    public void stoppedExecutorDiscardsQueuedHold() throws Exception {
        checkTermination(false);
    }

    @Test
    public void forceStoppedExecutorDiscardsQueuedHold() throws Exception {
        checkTermination(true);
    }

    private void checkRestart(boolean force) throws Exception {
        ManualExecutor original = startManual();
        synchronized (get("pollExecutionLock")) {
            ScheduledFuture<?> replacement = null;
            try {
                Thread oldCallback;
                long generation;
                synchronized (get("pollingLock")) {
                    oldCallback = startBlocked(task());
                    stop(force);
                    assertTrue(original.isShutdown());
                    collector.setOverlayRecordingActive(true);
                    collector.startPolling();
                    collector.setOverlayRecordingActive(false);
                    replacement = (ScheduledFuture<?>) get("downgradeTask");
                    generation = number("activePollingGeneration");
                }
                awaitExit(oldCallback);
                assertSame("replacement hold must survive", replacement, get("downgradeTask"));
                assertEquals(500L, number("scheduledIntervalMs"));
                assertEquals(generation, number("activePollingGeneration"));
            } finally {
                if (replacement != null) replacement.cancel(false);
                collector.forceStopPolling();
            }
        }
    }

    private void checkTermination(boolean force) throws Exception {
        ScheduledExecutorService executor;
        ScheduledFuture<?> queued;
        synchronized (get("pollExecutionLock")) {
            collector.setOverlayRecordingActive(true);
            collector.startPolling();
            collector.setOverlayRecordingActive(false);
            executor = (ScheduledExecutorService) get("executor");
            queued = (ScheduledFuture<?>) get("downgradeTask");
            assertFalse(queued.isDone());
            stop(force);
        }
        try {
            assertTrue("shutdown should remove the pending downgrade", queued.isCancelled());
            assertTrue("no hold should keep a retired thread alive",
                    executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    private void stop(boolean force) {
        if (force) collector.forceStopPolling();
        else collector.stopPolling();
    }

    private ManualExecutor startManual() throws Exception {
        ManualExecutor executor = new ManualExecutor();
        field("executor").set(collector, executor);
        ((AtomicInteger) get("pollingRefCount")).set(1);
        collector.setOverlayRecordingActive(true);
        collector.setOverlayRecordingActive(false);
        return executor;
    }

    private Ticket task() throws Exception {
        return (Ticket) get("downgradeTask");
    }

    private Object get(String name) throws Exception {
        return field(name).get(collector);
    }

    private long number(String name) throws Exception {
        return field(name).getLong(collector);
    }

    private static Field field(String name) throws Exception {
        Field field = TelemetryDataCollector.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** The caller holds pollingLock, so a running downgrade cannot finish before cancellation. */
    private static Thread startBlocked(Ticket task) {
        Thread thread = new Thread(task, "test-retired-downgrade");
        thread.setDaemon(true);
        thread.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < until) {
            LockSupport.parkNanos(100_000L);
        }
        assertEquals(Thread.State.BLOCKED, thread.getState());
        return thread;
    }

    private static void awaitExit(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertFalse(thread.isAlive());
    }

    private static final class ManualExecutor extends ScheduledThreadPoolExecutor {
        int pollSchedules;

        ManualExecutor() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            assertEquals(30_000L, delay);
            assertEquals(TimeUnit.MILLISECONDS, unit);
            return new Ticket(command);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long delay, long period, TimeUnit unit) {
            assertEquals(period, delay);
            assertEquals(pollSchedules++ == 0 ? 500L : 1000L, period);
            assertEquals(TimeUnit.MILLISECONDS, unit);
            return new Ticket(command);
        }
    }

    private static final class Ticket extends FutureTask<Void> implements ScheduledFuture<Void> {
        Ticket(Runnable command) {
            super(command, null);
        }

        @Override public long getDelay(TimeUnit unit) { throw new UnsupportedOperationException(); }
        @Override public int compareTo(Delayed other) { throw new UnsupportedOperationException(); }
    }
}
