package com.overdrive.app.proximity;

import static com.overdrive.app.byd.radar.RadarConstants.AREA_LEFT_REAR;
import static com.overdrive.app.byd.radar.RadarConstants.AREA_RIGHT;
import static com.overdrive.app.byd.radar.RadarConstants.STATE_GREEN;
import static com.overdrive.app.byd.radar.RadarConstants.STATE_RED;
import static com.overdrive.app.byd.radar.RadarConstants.STATE_SAFE;
import static com.overdrive.app.byd.radar.RadarConstants.STATE_YELLOW;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.proximity.ProximityGuardConfig.TriggerLevel;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The radar trigger's edges never run on the radar's (BYD SDK) thread, and a lost clear cannot keep a
 * clip recording: the read after dropped SDK events, the silence caps and the debounce re-check end it,
 * while a close object that stays put keeps it.
 */
public class ProximityRadarMonitorTest {
    private static final int[] RADAR_OFF = {1, 1, 1, 1, 1, 1, 1, 1, 1};

    /** Runs due tasks only when the test says so, earliest deadline first, on the test's clock. */
    private static final class ManualExecutor extends ScheduledThreadPoolExecutor {
        private final AtomicLong clock;
        private final List<Object[]> tasks = new ArrayList<>();  // {seq, dueMs, task, future or null}
        private long seq;

        ManualExecutor(AtomicLong clock) {
            super(1);
            this.clock = clock;
        }

        @Override
        public void execute(Runnable task) {
            add(task, 0L, null);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
            ScheduledFuture<?> placeholder = super.schedule(() -> { }, 1, TimeUnit.DAYS);
            add(task, unit.toMillis(delay), placeholder);
            return placeholder;
        }

        private void add(Runnable task, long delayMs, ScheduledFuture<?> future) {
            if (isShutdown()) throw new RejectedExecutionException("shut down");
            tasks.add(new Object[]{seq++, clock.get() + delayMs, task, future});
        }

        void runDue() {
            while (true) {
                Object[] next = null;
                for (Object[] entry : tasks) {
                    ScheduledFuture<?> future = (ScheduledFuture<?>) entry[3];
                    if (future != null && future.isCancelled()) continue;
                    if ((long) entry[1] > clock.get()) continue;
                    if (next == null || (long) entry[1] < (long) next[1]
                            || ((long) entry[1] == (long) next[1] && (long) entry[0] < (long) next[0])) {
                        next = entry;
                    }
                }
                if (next == null) return;
                tasks.remove(next);
                ((Runnable) next[2]).run();
                if (next[3] != null) ((ScheduledFuture<?>) next[3]).cancel(false);  // done once it ran
            }
        }
    }

    private static final class FakeHal implements ProximityRadarMonitor.RadarHal {
        ProximityRadarMonitor.ProbeSink sink;
        int[] states;
        Runnable duringRead;

        @Override
        public boolean register(ProximityRadarMonitor.ProbeSink sink) {
            this.sink = sink;
            return true;
        }

        @Override
        public void unregister() {
            sink = null;
        }

        @Override
        public int[] readStates() {
            Runnable hook = duringRead;
            duringRead = null;
            if (hook != null) hook.run();
            return states;
        }
    }

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final ManualExecutor executor = new ManualExecutor(clock);
    private final FakeHal hal = new FakeHal();
    private final List<String> edges = new ArrayList<>();
    private final List<Long> sessions = new ArrayList<>();
    private final ProximityRadarMonitor monitor =
            new ProximityRadarMonitor(hal, TriggerLevel.YELLOW_RED, executor, clock::get);

    {
        monitor.setCallback(new ProximityRadarMonitor.TriggerCallback() {
            @Override
            public void onProximityTrigger(long session, int area, int state, String level) {
                edges.add("trigger " + area + " " + level);
                sessions.add(session);
            }

            @Override
            public void onProximitySafe(long session) {
                edges.add("safe");
                sessions.add(session);
            }
        });
    }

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
        monitor.stopListening();
        executor.shutdownNow();
    }

    private void report(int area, int state) {
        hal.sink.onProbeStateChanged(area, state);
    }

    private void triggerRight() {
        monitor.startListening();
        report(AREA_RIGHT, STATE_YELLOW);
        executor.runDue();
        assertTrue(monitor.isTriggered());
    }

    /** Advances the clock to {@code totalMs} later in 5 s steps, with LEFT_REAR reporting each step. */
    private void otherSensorReportsFor(long totalMs) {
        long until = clock.get() + totalMs;
        while (clock.get() < until) {
            clock.addAndGet(5_000L);
            report(AREA_LEFT_REAR, clock.get() % 10_000L == 0 ? STATE_GREEN : STATE_SAFE);
            executor.runDue();
        }
    }

    private String lastEdge() {
        return edges.get(edges.size() - 1);
    }

    @Test
    public void edgesRunOnTheExecutorNotOnTheRadarThread() {
        monitor.startListening();
        report(AREA_RIGHT, STATE_YELLOW);
        assertTrue("delivered on the radar's thread", edges.isEmpty());
        executor.runDue();
        assertEquals(Arrays.asList("trigger " + AREA_RIGHT + " YELLOW"), edges);

        report(AREA_RIGHT, STATE_SAFE);
        executor.runDue();
        assertEquals("safe", lastEdge());
        assertTrue(monitor.isSession(sessions.get(1)));
    }

    @Test
    public void clearLostWithDroppedSdkEventsIsReadAgain() {
        triggerRight();
        // The clear was in the dropped queue; the radar is off now.
        hal.states = RADAR_OFF;
        monitor.onSdkEventsDropped();
        executor.runDue();
        assertFalse(monitor.isTriggered());
        assertEquals("safe", lastEdge());
    }

    @Test
    public void readThatStillShowsACloseSlotClearsNothingUntilTheSuspectCap() {
        triggerRight();
        // Slot i is not known to be area i, so a close slot anywhere keeps every close sensor.
        hal.states = new int[]{0, 0, STATE_YELLOW, 0, 0, 0, 0, 0, 0};
        monitor.onSdkEventsDropped();
        executor.runDue();
        assertTrue(monitor.isTriggered());
        assertEquals("the read raised a sensor", 1, edges.size());

        otherSensorReportsFor(ProximityRadarMonitor.SUSPECT_CLOSE_MS - 5_000L);
        assertTrue(monitor.isTriggered());
        otherSensorReportsFor(5_000L);
        assertFalse(monitor.isTriggered());
        assertEquals(Arrays.asList("trigger " + AREA_RIGHT + " YELLOW", "safe"), edges);
    }

    @Test
    public void reportDuringTheReadIsNewerThanTheRead() {
        triggerRight();
        hal.states = RADAR_OFF;
        hal.duringRead = () -> report(AREA_RIGHT, STATE_RED);
        monitor.onSdkEventsDropped();
        executor.runDue();
        assertTrue("an older read overwrote a newer report", monitor.isTriggered());
        assertEquals("trigger " + AREA_RIGHT + " RED", lastEdge());
    }

    @Test
    public void dropWhileATriggerIsDebouncedIsReadAgain() {
        triggerRight();
        clock.addAndGet(100L);
        report(AREA_RIGHT, STATE_SAFE);
        executor.runDue();
        clock.addAndGet(100L);
        report(AREA_RIGHT, STATE_YELLOW);  // 200 ms after the last trigger: debounced
        executor.runDue();
        assertFalse(monitor.isTriggered());

        hal.states = RADAR_OFF;
        monitor.onSdkEventsDropped();
        clock.addAndGet(1_000L);
        executor.runDue();
        assertFalse("the re-check raised a cleared sensor", monitor.isTriggered());
        assertEquals(Arrays.asList("trigger " + AREA_RIGHT + " YELLOW", "safe"), edges);
    }

    @Test
    public void closeObjectThatStaysPutKeepsTheTriggerUntilTheLongCap() {
        triggerRight();
        // No dropped events: a car that stays behind at a long light keeps the clip.
        otherSensorReportsFor(ProximityRadarMonitor.SUSPECT_CLOSE_MS);
        assertTrue(monitor.isTriggered());
        otherSensorReportsFor(ProximityRadarMonitor.MAX_SILENT_CLOSE_MS
                - ProximityRadarMonitor.SUSPECT_CLOSE_MS - 5_000L);
        assertTrue(monitor.isTriggered());

        otherSensorReportsFor(5_000L);
        assertFalse(monitor.isTriggered());
        assertEquals(Arrays.asList("trigger " + AREA_RIGHT + " YELLOW", "safe"), edges);

        // It joins the scan again with its next report.
        report(AREA_RIGHT, STATE_YELLOW);
        executor.runDue();
        assertTrue(monitor.isTriggered());
    }

    @Test
    public void debouncedSafeIsCheckedAgainAfterTheWindow() {
        triggerRight();
        clock.addAndGet(400L);
        report(AREA_RIGHT, STATE_SAFE);
        executor.runDue();
        clock.addAndGet(200L);
        report(AREA_RIGHT, STATE_YELLOW);
        executor.runDue();
        clock.addAndGet(200L);
        report(AREA_RIGHT, STATE_SAFE);  // 400 ms after the last safe: debounced
        executor.runDue();
        assertTrue(monitor.isTriggered());

        clock.addAndGet(200L);
        executor.runDue();
        assertFalse(monitor.isTriggered());
        assertEquals("safe", lastEdge());
    }

    @Test
    public void sensitivityChangeReleasesAYellowTrigger() {
        triggerRight();
        monitor.setTriggerLevel(TriggerLevel.RED);
        executor.runDue();
        assertFalse(monitor.isTriggered());
        assertEquals("safe", lastEdge());
    }

    @Test
    public void edgesQueuedBeforeARestartBelongToTheOldSession() {
        monitor.startListening();
        ProximityRadarMonitor.ProbeSink oldSink = hal.sink;
        report(AREA_RIGHT, STATE_YELLOW);
        monitor.stopListening();
        monitor.startListening();
        executor.runDue();
        assertEquals(1, sessions.size());
        assertFalse(monitor.isSession(sessions.get(0)));

        clock.addAndGet(1_000L);  // past the trigger debounce, so only the session can refuse it
        oldSink.onProbeStateChanged(AREA_LEFT_REAR, STATE_YELLOW);
        executor.runDue();
        assertEquals("a report to the old listener counted", 1, edges.size());
        assertFalse(monitor.isTriggered());
    }
}
