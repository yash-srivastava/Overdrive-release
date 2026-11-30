package com.overdrive.app.proximity;

import static com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.DOW_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.RCTA_LEFT_BIT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The blind-spot recording trigger over DiLink 3 reads that name a side (CAN) beside the BSD state's
 * unsided warning. Any of the three bits records; beside BS_ANY_BIT the side the read does not name is
 * unknown, so the trigger is never released while the BSD state keeps warning.
 */
public class ProximityBlindSpotSidesTest {
    /** Runs posted callbacks inline and scheduled checks only when the test says so. */
    private static final class ManualExecutor extends ScheduledThreadPoolExecutor {
        private final List<Object[]> pending = new ArrayList<>();

        ManualExecutor() {
            super(1);
        }

        @Override
        public void execute(Runnable task) {
            task.run();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
            ScheduledFuture<?> placeholder = super.schedule(() -> { }, 1, TimeUnit.DAYS);
            pending.add(new Object[]{placeholder, task});
            return placeholder;
        }

        void runChecks() {
            List<Object[]> due = new ArrayList<>(pending);
            pending.clear();
            for (Object[] entry : due) {
                if (!((ScheduledFuture<?>) entry[0]).isCancelled()) ((Runnable) entry[1]).run();
            }
        }
    }

    private final ManualExecutor executor = new ManualExecutor();
    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final List<Integer> triggers = new ArrayList<>();
    private int safes;
    private final ProximityBlindSpotMonitor monitor = new ProximityBlindSpotMonitor(executor,
            new ProximityBlindSpotMonitor.Callback() {
                @Override public void onBlindSpotTrigger(int sides) { triggers.add(sides); }
                @Override public void onBlindSpotSafe() { safes++; }
            }, clock::get);

    @BeforeClass
    public static void logToStdout() {
        com.overdrive.app.logging.DaemonLogger.Config cfg = new com.overdrive.app.logging.DaemonLogger.Config();
        cfg.enableConsoleLog = false;
        cfg.enableFileLog = false;
        cfg.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(cfg);
    }

    @After
    public void cleanup() {
        monitor.disarm();
        executor.shutdownNow();
    }

    @Test
    public void theTriggerNamesALocatedSideAndTheUnknownOne() {
        assertEquals("either", ProximityBlindSpotMonitor.describe(BS_ANY_BIT));
        assertEquals("left", ProximityBlindSpotMonitor.describe(BS_LEFT_BIT));
        assertEquals("right", ProximityBlindSpotMonitor.describe(BS_RIGHT_BIT));
        assertEquals("both", ProximityBlindSpotMonitor.describe(BS_LEFT_BIT | BS_RIGHT_BIT));
        assertEquals("left, right unknown", ProximityBlindSpotMonitor.describe(BS_ANY_BIT | BS_LEFT_BIT));
        assertEquals("right, left unknown", ProximityBlindSpotMonitor.describe(BS_ANY_BIT | BS_RIGHT_BIT));
        assertEquals("both", ProximityBlindSpotMonitor.describe(BS_ANY_BIT | BS_LEFT_BIT | BS_RIGHT_BIT));
    }

    @Test
    public void everyBlindSpotReadRecordsAndOtherFamiliesCountAsClear() {
        int[] reads = {BS_ANY_BIT, BS_LEFT_BIT, BS_RIGHT_BIT, BS_ANY_BIT | BS_LEFT_BIT, BS_ANY_BIT | BS_RIGHT_BIT,
                BS_ANY_BIT | BS_LEFT_BIT | BS_RIGHT_BIT};
        for (int read : reads) {
            triggers.clear();
            assertTrue(monitor.arm(true));
            // Cross-traffic and door warnings are clear as far as the blind spot goes.
            ProximityBlindSpotMonitor.onPollSample(RCTA_LEFT_BIT | DOW_RIGHT_BIT);
            ProximityBlindSpotMonitor.onPollSample(read | RCTA_LEFT_BIT);
            assertEquals("read 0x" + Integer.toHexString(read), List.of(read), triggers);
            assertTrue(monitor.isTriggered());
            monitor.disarm();
        }
    }

    @Test
    public void theBsdStateKeepsTheTriggerAfterCanStopsNamingTheSide() {
        assertTrue(monitor.arm(true));
        ProximityBlindSpotMonitor.onPollSample(0);
        ProximityBlindSpotMonitor.onPollSample(BS_ANY_BIT | BS_LEFT_BIT);
        assertEquals(List.of(BS_ANY_BIT | BS_LEFT_BIT), triggers);
        // CAN no longer locates the vehicle; the BSD state still warns, so its side is unknown, not clear.
        clock.addAndGet(3_000L);
        ProximityBlindSpotMonitor.onPollSample(BS_ANY_BIT);
        clock.addAndGet(2_000L);
        executor.runChecks();
        assertTrue(monitor.isTriggered());
        assertEquals(0, safes);
        // Only a quiet hold releases it.
        clock.addAndGet(ProximityBlindSpotMonitor.HOLD_MS);
        executor.runChecks();
        assertFalse(monitor.isTriggered());
        assertEquals(1, safes);
        assertEquals("no second trigger for the same warning", 1, triggers.size());
    }
}
