package com.overdrive.app.proximity;

import android.content.Context;
import android.hardware.bydauto.radar.AbsBYDAutoRadarListener;

import com.overdrive.app.byd.BydDispatchWatch;
import com.overdrive.app.byd.dilink5.Dilink5RadarBridge;
import com.overdrive.app.byd.radar.RadarConstants;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.proximity.ProximityGuardConfig.TriggerLevel;

import java.util.Arrays;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Proximity Radar Monitor
 *
 * Aggregates radar events from all 8 sensors and triggers callbacks
 * when proximity thresholds are crossed.
 *
 * Features:
 * - Monitors all 8 BYD radar sensors
 * - Configurable trigger thresholds (RED only or YELLOW+RED)
 * - Event debouncing to prevent rapid oscillation
 * - Callback interface for state changes
 *
 * <p>The HAL only reports changes, on the BYD SDK's one event thread. Callbacks therefore run on
 * the controller's executor, never on that thread: starting a clip can block on storage, and while
 * that thread is blocked the SDK's queued events are dropped ({@link BydDispatchWatch}), a sensor's
 * clear among them. A clear that is lost anyway cannot keep a clip recording: after such a drop the
 * close sensors are cleared if no sensor reads close any more, and otherwise leave the scan after
 * {@link #SUSPECT_CLOSE_MS} without a report; any close sensor leaves it after
 * {@link #MAX_SILENT_CLOSE_MS} without one; and a debounced edge is checked again when its window ends.
 */
public class ProximityRadarMonitor {
    private static final DaemonLogger logger = DaemonLogger.getInstance("ProximityRadarMonitor");

    /**
     * Callback interface for proximity trigger events, run on the executor.
     */
    public interface TriggerCallback {
        /**
         * Called when proximity threshold is crossed (safe -> triggered).
         *
         * @param session The listening session; pass it to {@link #isSession} to drop a stale edge
         * @param area The radar area that triggered (0-7)
         * @param state The radar state (YELLOW or RED)
         * @param triggerLevel The highest trigger level detected ("YELLOW" or "RED")
         */
        void onProximityTrigger(long session, int area, int state, String triggerLevel);

        /**
         * Called when all sensors return to safe state (triggered -> safe).
         */
        void onProximitySafe(long session);
    }

    /** The radar HAL: reflective on the car, a fake in tests. */
    interface RadarHal {
        /** Delivers every probe change to {@code sink} until {@link #unregister}; false when unavailable. */
        boolean register(ProbeSink sink) throws Exception;

        void unregister() throws Exception;

        /** The probes' current states, or null when they cannot be read. */
        int[] readStates();
    }

    interface ProbeSink {
        void onProbeStateChanged(int area, int state);

        void onRadarSystemStateChanged(int state);
    }

    /**
     * A sensor that was close when the SDK's queued events were dropped, and has not reported since,
     * leaves the scan after this long, as close states do on the DiLink 5 relay: its clear may have
     * been dropped, and the HAL cannot tell that from an object that stays put.
     */
    static final long SUSPECT_CLOSE_MS = 120_000L;
    /** Any close sensor leaves the scan after this long without a report: a clear lost another way. */
    static final long MAX_SILENT_CLOSE_MS = 600_000L;
    static final long STALE_CHECK_MS = 5_000L;

    private final RadarHal hal;
    private final ScheduledExecutorService executor;
    private final LongSupplier clock;
    private volatile TriggerLevel triggerLevel;
    private volatile TriggerCallback callback;

    // Everything below is guarded by lock; listening, session and isTriggered are also read without it.
    private final Object lock = new Object();
    private Dilink5RadarBridge.Listener bridgeListener = null;
    private boolean relay = false;
    private boolean dropListenerAdded = false;
    private volatile boolean listening = false;
    // Bumped at every start and stop, so an edge or report of an earlier session is refused.
    private volatile long session = 0;

    // Sensor state tracking
    private final int[] sensorStates = new int[RadarConstants.SENSOR_COUNT];
    private volatile boolean isTriggered = false;

    // Per-sensor "trustworthy" flag. A sensor's cached state may participate in
    // the trigger scan ONLY after we've observed it deliver at least one real
    // onRadarProbeStateChanged event since listening started.
    //
    // Why: the boot/initial snapshot from getAllRadarProbeStates() is unreliable
    // while the radar is still spinning up — on-car we saw [1,3,1,1,1,1,1,1,1]
    // (seven sensors ABNORMAL, one phantom YELLOW) captured before the radar
    // settled. The phantom YELLOW never produced a change event (correctly — the
    // HAL is edge-driven and nothing physically changed), so if we let that
    // snapshot value arm the trigger it poisons the all-sensor OR-scan forever:
    // checkTriggerCondition() stays true, the safe edge is unreachable, and
    // recording runs until an unrelated gear->P teardown. Requiring a real
    // observed event before trusting a sensor means a stale snapshot can never
    // arm a trigger that can't later be cleared. The listener was working fine;
    // this is purely our own logic not to trust un-observed state.
    private final boolean[] sensorObserved = new boolean[RadarConstants.SENSOR_COUNT];
    // Per sensor: when it last reported, and since when it is close with a clear that may have been
    // dropped (0 while not; any report clears it).
    private final long[] lastReportMs = new long[RadarConstants.SENSOR_COUNT];
    private final long[] suspectSinceMs = new long[RadarConstants.SENSOR_COUNT];

    // Debouncing
    private long lastTriggerTime = 0;
    private long lastSafeTime = 0;
    private static final long DEBOUNCE_MS = 500;  // 500ms debounce
    // Whether RED was reported for the live trigger; YELLOW -> RED inside it is not an edge.
    private boolean redReported = false;
    private int lastArea = 0;
    private ScheduledFuture<?> recheck = null;
    private ScheduledFuture<?> staleCheck = null;

    public ProximityRadarMonitor(Context context, TriggerLevel triggerLevel,
                                 ScheduledExecutorService executor) {
        this(new BydRadarHal(context), triggerLevel, executor, android.os.SystemClock::elapsedRealtime);
    }

    ProximityRadarMonitor(RadarHal hal, TriggerLevel triggerLevel, ScheduledExecutorService executor,
                          LongSupplier clock) {
        this.hal = hal;
        this.triggerLevel = triggerLevel;
        this.executor = executor;
        this.clock = clock;
        Arrays.fill(sensorStates, RadarConstants.STATE_SAFE);
        Arrays.fill(sensorObserved, false);
    }

    /**
     * Set the trigger callback.
     */
    public void setCallback(TriggerCallback callback) {
        this.callback = callback;
    }

    /** Applies a sensitivity change; the next radar event is evaluated against it. */
    public void setTriggerLevel(TriggerLevel level) {
        if (level == null || level == triggerLevel) return;
        logger.info("Trigger level changed: " + triggerLevel + " -> " + level);
        triggerLevel = level;
        // A trigger the new level no longer holds would otherwise wait for the next radar event.
        post(this::reevaluate);
    }

    private void reevaluate() {
        synchronized (lock) {
            if (listening) evaluateTrigger(lastArea, sensorStates[lastArea]);
        }
    }

    /**
     * Start listening to radar events.
     */
    public void startListening() {
        final long current;
        synchronized (lock) {
            if (listening) {
                logger.warn("Already listening to radar events");
                return;
            }
            relay = Dilink5RadarBridge.isConsumerProcess();
            current = ++session;
            listening = true;
            resetLocked();
        }
        if (relay) {
            startRelayListening(current);
            return;
        }
        addDropListenerOnce();

        try {
            logger.info("Starting radar listener...");
            boolean registered = hal.register(new ProbeSink() {
                @Override
                public void onProbeStateChanged(int area, int state) {
                    onRadarEvent(current, area, state);
                }

                @Override
                public void onRadarSystemStateChanged(int state) {
                    if (isSession(current)) logger.info("Radar system state: " + state);
                }
            });
            if (!registered) {
                logger.error("BYDAutoRadarDevice.getInstance() returned null");
                abandon(current);
                return;
            }
            logger.info("Radar listener registered successfully");
            logger.info("Trigger configuration: level=" + triggerLevel +
                       " (triggers on: " + getTriggerDescription() + ")");

            // Get initial states
            fetchInitialStates();

        } catch (Exception e) {
            logger.error("Failed to start radar listener: " + e.getMessage());
            abandon(current);
        }
    }

    // The DI5 daemon cannot bind the radar service, so it takes the app-process relay.
    private void startRelayListening(long current) {
        Dilink5RadarBridge.Listener listener = new Dilink5RadarBridge.Listener() {
            @Override
            public void onRadarProbeStates(int mask, int[] states) {
                onRelayedStates(current, mask, states);
            }

            @Override
            public void onRadarProbesExpired() {
                onRelayExpired(current);
            }
        };
        synchronized (lock) {
            if (!listening || session != current) return;
            bridgeListener = listener;
        }
        Dilink5RadarBridge.addListener(listener);
        logger.info("Radar listener registered via DI5 app relay");
        logger.info("Trigger configuration: level=" + triggerLevel +
                   " (triggers on: " + getTriggerDescription() + ")");
    }

    /**
     * Stop listening to radar events.
     */
    public void stopListening() {
        boolean wasRelay;
        Dilink5RadarBridge.Listener bridge;
        synchronized (lock) {
            if (!listening) {
                return;
            }
            listening = false;
            session++;
            wasRelay = relay;
            bridge = bridgeListener;
            bridgeListener = null;
            resetLocked();
        }

        // Outside the lock: the SDK may hold its listener lock while a report waits for ours.
        try {
            if (wasRelay) {
                if (bridge != null) {
                    Dilink5RadarBridge.removeListener(bridge);
                    logger.info("Radar relay listener removed");
                }
            } else {
                hal.unregister();
                logger.info("Radar listener unregistered");
            }
        } catch (Exception e) {
            logger.error("Failed to unregister radar listener: " + e.getMessage());
        }
    }

    /**
     * Check if currently triggered.
     */
    public boolean isTriggered() {
        return isTriggered;
    }

    /** Whether an edge of {@code s} belongs to the current listening session. */
    public boolean isSession(long s) {
        return listening && session == s;
    }

    /**
     * Get human-readable description of what triggers recording.
     */
    private String getTriggerDescription() {
        if (triggerLevel == TriggerLevel.RED) {
            return "RED only";
        } else {
            return "YELLOW, RED";
        }
    }

    // ==================== PRIVATE METHODS ====================

    private void fetchInitialStates() {
        int[] states = hal.readStates();
        if (states != null) {
            logger.info("Initial radar states: " + Arrays.toString(states));

            // NOTE: we intentionally do NOT mark these sensors as observed
            // and do NOT arm a trigger from this snapshot. The boot snapshot
            // is unreliable while the radar is still spinning up (observed
            // [1,3,1,1,1,1,1,1,1] — a phantom YELLOW on one sensor that never
            // produced a real change event). A sensor's state only becomes
            // trigger-eligible once it delivers a genuine onRadarProbeStateChanged
            // event (see sensorObserved / onRadarEvent). Trusting a stale
            // snapshot value here is exactly what made the trigger latch
            // un-clearable and recording run forever.
        }
    }

    /**
     * Handle radar state change event, on the BYD SDK's event thread: nothing is delivered here.
     */
    private void onRadarEvent(long s, int area, int state) {
        if (area < 0 || area >= RadarConstants.SENSOR_COUNT) {
            logger.warn("Invalid radar area: " + area);
            return;
        }
        synchronized (lock) {
            if (!listening || s != session) return;

            // Log all radar events for debugging
            logger.debug("Radar event: area=" + RadarConstants.areaToString(area) +
                        " state=" + RadarConstants.stateToString(state));

            // Update sensor state. A real change event proves this sensor is live
            // and reporting, so its state is now trustworthy for the trigger scan.
            sensorStates[area] = state;
            sensorObserved[area] = true;
            noteReport(area, clock.getAsLong());
            evaluateTrigger(area, state);
        }
    }

    // Caller holds the lock.
    private void noteReport(int area, long now) {
        lastReportMs[area] = now;
        suspectSinceMs[area] = 0;
    }

    // Caller holds the lock.
    private void evaluateTrigger(int area, int state) {
        lastArea = area;
        // Check trigger condition
        boolean wasTriggered = isTriggered;
        boolean nowTriggered = checkTriggerCondition();

        // Log state for debugging
        logger.debug("Trigger check: wasTriggered=" + wasTriggered + " nowTriggered=" + nowTriggered +
                    " isTriggered=" + isTriggered);

        // Debounce state changes
        long now = clock.getAsLong();

        if (nowTriggered && !wasTriggered) {
            // Transition: safe -> triggered
            if (now - lastTriggerTime > DEBOUNCE_MS) {
                isTriggered = true;
                lastTriggerTime = now;

                String level = getHighestTriggerLevel();
                redReported = "RED".equals(level);
                logger.info("PROXIMITY TRIGGER: area=" + RadarConstants.areaToString(area) +
                           " state=" + RadarConstants.stateToString(state) +
                           " level=" + level);

                deliverTrigger(area, state, level);
            } else {
                logger.debug("Trigger debounced (too soon after last trigger)");
                scheduleRecheck(DEBOUNCE_MS - (now - lastTriggerTime) + 1);
            }
        } else if (!nowTriggered && wasTriggered) {
            // Transition: triggered -> safe
            if (now - lastSafeTime > DEBOUNCE_MS) {
                isTriggered = false;
                lastSafeTime = now;

                logger.info("PROXIMITY SAFE: all sensors returned to non-trigger state");

                deliverSafe();
            } else {
                logger.debug("Safe transition debounced (too soon after last safe)");
                scheduleRecheck(DEBOUNCE_MS - (now - lastSafeTime) + 1);
            }
        } else if (nowTriggered && !redReported && "RED".equals(getHighestTriggerLevel())) {
            redReported = true;
            logger.info("PROXIMITY ESCALATION: area=" + RadarConstants.areaToString(area) + " level=RED");
            deliverTrigger(area, state, "RED");
        }

        // The silence caps run while a sensor is close or the trigger is held.
        if (nowTriggered || isTriggered) {
            scheduleStaleCheck();
        } else {
            cancelStaleCheck();
        }
    }

    /** Complete relayed set: an area outside {@code mask} is unknown and leaves the scan. */
    private void onRelayedStates(long s, int mask, int[] states) {
        synchronized (lock) {
            if (!listening || s != session) return;
            long now = clock.getAsLong();
            int changedArea = -1;
            for (int i = 0; i < RadarConstants.SENSOR_COUNT; i++) {
                boolean observed = (mask & (1 << i)) != 0;
                int state = observed ? states[i] : RadarConstants.STATE_SAFE;
                if (observed && (!sensorObserved[i] || sensorStates[i] != state)) {
                    logger.debug("Radar event: area=" + RadarConstants.areaToString(i) +
                                " state=" + RadarConstants.stateToString(state) + " (relay)");
                    changedArea = i;
                }
                sensorStates[i] = state;
                sensorObserved[i] = observed;
                if (observed) noteReport(i, now);
            }
            int area = firstTriggeringArea();
            if (area < 0) area = changedArea >= 0 ? changedArea : Integer.numberOfTrailingZeros(mask);
            if (area >= RadarConstants.SENSOR_COUNT) area = 0;
            evaluateTrigger(area, sensorStates[area]);
        }
    }

    private void onRelayExpired(long s) {
        synchronized (lock) {
            if (!listening || s != session) return;
            Arrays.fill(sensorStates, RadarConstants.STATE_SAFE);
            Arrays.fill(sensorObserved, false);
            if (!isTriggered) return;
            // Not debounced: once the relay is silent no later event could retry a deferred safe edge.
            isTriggered = false;
            lastSafeTime = clock.getAsLong();
            cancelStaleCheck();
            logger.info("PROXIMITY SAFE: radar relay went silent");
            deliverSafe();
        }
    }

    /**
     * After the SDK's queued events were dropped, a close sensor's clear may have been among them.
     * The sensors are read again, and the close ones are cleared only if no slot of the read is
     * close: slot i is not known to be area i (the HAL returns 9 slots for 8 areas). A read never
     * raises a sensor or makes one observed (see sensorObserved). Otherwise SUSPECT_CLOSE_MS ends it.
     */
    void onSdkEventsDropped() {
        final long s;
        synchronized (lock) {
            if (!listening || relay || !checkTriggerCondition()) return;
            s = session;
            long now = clock.getAsLong();
            for (int i = 0; i < RadarConstants.SENSOR_COUNT; i++) {
                if (sensorObserved[i] && isTriggering(sensorStates[i]) && suspectSinceMs[i] == 0) {
                    suspectSinceMs[i] = now;
                }
            }
            scheduleStaleCheck();
        }
        int[] states = hal.readStates();
        if (states == null || states.length < RadarConstants.SENSOR_COUNT) return;
        for (int state : states) {
            if (isTriggering(state)) return;
        }
        synchronized (lock) {
            if (!listening || s != session) return;
            StringBuilder cleared = null;
            int first = -1;
            for (int i = 0; i < RadarConstants.SENSOR_COUNT; i++) {
                // A report since the read began cleared suspectSinceMs: it is newer than the read.
                if (suspectSinceMs[i] != 0 && sensorObserved[i] && isTriggering(sensorStates[i])) {
                    sensorStates[i] = RadarConstants.STATE_SAFE;
                    suspectSinceMs[i] = 0;
                    if (first < 0) first = i;
                    cleared = appendArea(cleared, i);
                }
            }
            if (cleared == null) return;
            logger.info("Car events were dropped and no radar sensor reads close now: clearing " + cleared);
            evaluateTrigger(first, sensorStates[first]);
        }
    }

    private void checkStale(long s) {
        synchronized (lock) {
            if (!listening || s != session) return;
            staleCheck = null;
            long now = clock.getAsLong();
            StringBuilder dropped = null;
            int first = -1;
            for (int i = 0; i < RadarConstants.SENSOR_COUNT; i++) {
                if (!sensorObserved[i] || !isTriggering(sensorStates[i])) continue;
                boolean suspectExpired = suspectSinceMs[i] != 0
                        && now - suspectSinceMs[i] >= SUSPECT_CLOSE_MS;
                if (suspectExpired || now - lastReportMs[i] >= MAX_SILENT_CLOSE_MS) {
                    sensorObserved[i] = false;
                    sensorStates[i] = RadarConstants.STATE_SAFE;
                    suspectSinceMs[i] = 0;
                    if (first < 0) first = i;
                    dropped = appendArea(dropped, i);
                }
            }
            if (dropped != null) {
                logger.info("No radar report from close " + dropped
                        + " for too long: it leaves the scan until it reports again");
            }
            // Also when the scan and the trigger disagree, e.g. after a sensitivity change.
            if (dropped != null || isTriggered != checkTriggerCondition()) {
                evaluateTrigger(first >= 0 ? first : lastArea, sensorStates[first >= 0 ? first : lastArea]);
            } else if (isTriggered || checkTriggerCondition()) {
                scheduleStaleCheck();
            }
        }
    }

    // Queued under the lock, so the controller gets the edges in the order they happened.
    private void deliverTrigger(int area, int state, String level) {
        TriggerCallback cb = callback;
        if (cb == null) return;
        final long s = session;
        post(() -> cb.onProximityTrigger(s, area, state, level));
    }

    private void deliverSafe() {
        TriggerCallback cb = callback;
        if (cb == null) return;
        final long s = session;
        post(() -> cb.onProximitySafe(s));
    }

    // A debounced edge has no later event to retry it, so it is checked again after the window.
    private void scheduleRecheck(long delayMs) {
        if (recheck != null && !recheck.isDone()) return;
        final long s = session;
        recheck = schedule(() -> {
            synchronized (lock) {
                if (!listening || s != session) return;
                recheck = null;
                evaluateTrigger(lastArea, sensorStates[lastArea]);
            }
        }, delayMs);
    }

    private void scheduleStaleCheck() {
        if (staleCheck != null && !staleCheck.isDone()) return;
        final long s = session;
        staleCheck = schedule(() -> checkStale(s), STALE_CHECK_MS);
    }

    private void cancelStaleCheck() {
        if (staleCheck != null) {
            staleCheck.cancel(false);
            staleCheck = null;
        }
    }

    private void resetLocked() {
        Arrays.fill(sensorStates, RadarConstants.STATE_SAFE);
        Arrays.fill(sensorObserved, false);
        Arrays.fill(lastReportMs, 0L);
        Arrays.fill(suspectSinceMs, 0L);
        isTriggered = false;
        redReported = false;
        if (recheck != null) {
            recheck.cancel(false);
            recheck = null;
        }
        cancelStaleCheck();
    }

    private void abandon(long s) {
        synchronized (lock) {
            if (session == s) listening = false;
        }
    }

    private void addDropListenerOnce() {
        synchronized (lock) {
            if (dropListenerAdded) return;
            dropListenerAdded = true;
        }
        try {
            BydDispatchWatch.addDropListener(lateMs -> post(this::onSdkEventsDropped));
        } catch (Throwable t) {
            logger.warn("BYD SDK drop listener unavailable: " + t.getClass().getSimpleName());
        }
    }

    private void post(Runnable task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            logger.debug("Radar callback dropped: executor shut down");
        }
    }

    private ScheduledFuture<?> schedule(Runnable task, long delayMs) {
        try {
            return executor.schedule(task, Math.max(1L, delayMs), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    private boolean isTriggering(int state) {
        if (state == RadarConstants.STATE_RED) return true;
        return triggerLevel == TriggerLevel.YELLOW_RED && state == RadarConstants.STATE_YELLOW;
    }

    private static StringBuilder appendArea(StringBuilder sb, int area) {
        StringBuilder out = sb == null ? new StringBuilder() : sb.append(", ");
        return out.append(RadarConstants.areaToString(area));
    }

    private int firstTriggeringArea() {
        int yellow = -1;
        for (int i = 0; i < sensorStates.length; i++) {
            if (!sensorObserved[i]) continue;
            if (sensorStates[i] == RadarConstants.STATE_RED) return i;
            if (yellow < 0 && triggerLevel == TriggerLevel.YELLOW_RED
                    && sensorStates[i] == RadarConstants.STATE_YELLOW) {
                yellow = i;
            }
        }
        return yellow;
    }

    /**
     * Check if any sensor meets the trigger condition.
     *
     * Note: ABNORMAL state (1) indicates sensor malfunction or ADAS shutdown (gear=P).
     * We don't trigger on ABNORMAL - it's expected when parking.
     *
     * Only sensors that have delivered a real event since listening started
     * ({@link #sensorObserved}) participate. This prevents a stale/phantom value
     * from the boot snapshot — which never produces a clearing event — from
     * permanently pinning the aggregate condition true and making the safe edge
     * unreachable.
     */
    private boolean checkTriggerCondition() {
        for (int i = 0; i < sensorStates.length; i++) {
            if (!sensorObserved[i]) {
                continue;  // un-observed sensor: snapshot value is not trustworthy
            }
            int state = sensorStates[i];
            if (triggerLevel == TriggerLevel.RED) {
                // Only trigger on RED
                if (state == RadarConstants.STATE_RED) {
                    return true;
                }
            } else if (triggerLevel == TriggerLevel.YELLOW_RED) {
                // Trigger on YELLOW or RED
                if (state == RadarConstants.STATE_YELLOW || state == RadarConstants.STATE_RED) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Get the highest trigger level currently detected (observed sensors only).
     */
    private String getHighestTriggerLevel() {
        boolean hasRed = false;
        boolean hasYellow = false;

        for (int i = 0; i < sensorStates.length; i++) {
            if (!sensorObserved[i]) {
                continue;
            }
            int state = sensorStates[i];
            if (state == RadarConstants.STATE_RED) {
                hasRed = true;
            } else if (state == RadarConstants.STATE_YELLOW) {
                hasYellow = true;
            }
        }

        // Priority: RED > YELLOW > SAFE
        if (hasRed) return "RED";
        if (hasYellow) return "YELLOW";
        return "SAFE";
    }

    // ==================== RADAR LISTENER ====================

    /** The car's BYDAutoRadarDevice, by reflection: its classes exist only on the car. */
    private static final class BydRadarHal implements RadarHal {
        private static final String DEVICE = "android.hardware.bydauto.radar.BYDAutoRadarDevice";
        private static final String LISTENER = "android.hardware.bydauto.radar.AbsBYDAutoRadarListener";

        private final Context context;
        // Radar device and listener
        private volatile Object radarDevice = null;
        private RadarListener radarListener = null;

        BydRadarHal(Context context) {
            this.context = context;
        }

        @Override
        public boolean register(ProbeSink sink) throws Exception {
            // Get radar device instance
            Class<?> radarClass = Class.forName(DEVICE);
            Object device = radarClass.getMethod("getInstance", Context.class).invoke(null, context);
            if (device == null) return false;

            // Create and register listener
            RadarListener listener = new RadarListener(sink);
            radarClass.getMethod("registerListener", Class.forName(LISTENER)).invoke(device, listener);
            radarListener = listener;
            radarDevice = device;
            return true;
        }

        @Override
        public void unregister() throws Exception {
            Object device = radarDevice;
            RadarListener listener = radarListener;
            radarDevice = null;
            radarListener = null;
            if (device == null || listener == null) return;
            device.getClass().getMethod("unregisterListener", Class.forName(LISTENER))
                    .invoke(device, listener);
        }

        @Override
        public int[] readStates() {
            Object device = radarDevice;
            if (device == null) return null;
            try {
                return (int[]) device.getClass().getMethod("getAllRadarProbeStates").invoke(device);
            } catch (Exception e) {
                logger.warn("Could not get radar states: " + e.getMessage());
                return null;
            }
        }
    }

    private static final class RadarListener extends AbsBYDAutoRadarListener {
        private final ProbeSink sink;

        RadarListener(ProbeSink sink) {
            this.sink = sink;
        }

        @Override
        public void onRadarProbeStateChanged(int area, int state) {
            sink.onProbeStateChanged(area, state);
        }

        @Override
        public void onRadarSystemStateChanged(int state) {
            sink.onRadarSystemStateChanged(state);
        }

        @Override
        public void onReverseRadarSwitchStateChanged(int state) {
            // Not used for proximity guard
        }
    }
}
