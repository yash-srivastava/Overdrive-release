package com.overdrive.app.byd.cloud;

import android.os.SystemClock;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult;
/**
 * BYD Cloud Deterrent — fire-and-forget cloud commands on motion or parked impact.
 * 
 * Singleton shared by SurveillanceEngineGpu and ParkedImpactController. Motion and impact
 * triggers share one command gap; impact also has its own cooldown and horn budget. This class:
 * 1. Checks if a deterrent action is configured (not "silent")
 * 2. Enforces a cooldown period (default 60s)
 * 3. Dispatches the cloud command on a background thread
 * 4. Routes commands through the shared cloud router
 * 5. Never throws exceptions back to the caller
 * 
 * Deterrent actions:
 * - "silent" (default): no action
 * - "flash_lights": flash headlights via FLASHLIGHTNOWHISTLE
 * - "find_car": horn + lights via FINDCAR
 */
public final class BydCloudDeterrent {

    private static final String TAG = "BydCloudDeterrent";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    /** Surveillance-config deadline (epoch ms) the ACC judge reads to confirm an ON reading seen right after our own command. */
    public static final String ACTUATION_UNTIL_KEY = "deterrentActuationUntilMs";
    private static final long ACTUATION_WINDOW_MS = 55_000; // covers a cloud fallback; replaced once the command returns
    private static final long ACTUATION_SETTLE_MS = 8_000;
    private static final long MIN_COMMAND_GAP_MS = 60_000L;
    private static final long HORN_BUDGET_WINDOW_MS = 10 * 60_000L;
    private static final int MAX_HORNS_PER_WINDOW = 3;
    private static final long SELF_TRIGGER_IGNORE_MS = 10_000L;
    // Same deadline on the elapsed clock, for this (camera daemon) process's own ACC probes.
    private static volatile long actuationUntilElapsedMs = 0L;

    // Singleton
    private static volatile BydCloudDeterrent instance;

    // Background executor — single thread, commands are serialized
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BydCloudDeterrent");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    // State
    private final AtomicLong lastCommandTimeMs = new AtomicLong(0);
    private final AtomicLong lastImpactCommandTimeMs = new AtomicLong(0);
    private final AtomicLong lastCommandCompletedElapsedMs = new AtomicLong(0);
    private final AtomicBoolean commandInFlight = new AtomicBoolean(false);
    private final RollingHornBudget hornBudget = new RollingHornBudget();
    private BydCloudDeterrent() {}

    public static BydCloudDeterrent getInstance() {
        if (instance == null) {
            synchronized (BydCloudDeterrent.class) {
                if (instance == null) {
                    instance = new BydCloudDeterrent();
                }
            }
        }
        return instance;
    }

    /**
     * Called by SurveillanceEngineGpu when motion is confirmed and recording starts.
     * This method returns immediately — all work happens on a background thread.
     */
    public void onMotionDetected() {
        onMotionDetected(false, false);
    }

    /**
     * As {@link #onMotionDetected()}, with this event's confirmed classes so the user's
     * {@code deterrentTrigger} choice can hold the lights/horn back for motion alone.
     * The default {@code any} ignores both flags, which is the original behaviour.
     */
    public void onMotionDetected(boolean sawPerson, boolean sawMovingObject) {
        onMotionDetected(sawPerson, sawMovingObject, Float.NaN);
    }

    /**
     * {@code nearestRow}: this tick's closest qualifying motion row (0 far .. 6 near), NaN when there is none.
     * @return true only when a command was handed to the worker; every gate that holds it back returns false.
     */
    public boolean onMotionDetected(boolean sawPerson, boolean sawMovingObject, float nearestRow) {
        return onMotionDetected(sawPerson, sawMovingObject, nearestRow, false, Long.MAX_VALUE, null, null);
    }

    /** Early class-confirmed path. The worker rechecks scope and calls onStarted only before routing. */
    public boolean onClassifiedMotionDetected(boolean sawPerson, boolean sawMovingObject,
                                              float nearestRow, long validUntilElapsedMs,
                                              BooleanSupplier stillCurrent, Runnable onStarted) {
        return onMotionDetected(sawPerson, sawMovingObject, nearestRow, true,
                validUntilElapsedMs, stillCurrent, onStarted);
    }

    private boolean onMotionDetected(boolean sawPerson, boolean sawMovingObject,
                                     float nearestRow, boolean classifiedOnly, long validUntilElapsedMs,
                                     BooleanSupplier stillCurrent, Runnable onStarted) {
        JSONObject surveillance = UnifiedConfigManager.getSurveillance();
        String action = surveillance.optString("deterrentAction", "silent");
        if (!"flash_lights".equals(action) && !"find_car".equals(action)) {
            return false;
        }
        String trigger = surveillance.optString("deterrentTrigger", "any");
        if (classifiedOnly && !"person".equals(trigger) && !"person_or_vehicle".equals(trigger)) {
            return false;
        }
        if (!triggerAllows(trigger, sawPerson, sawMovingObject)) {
            return false;
        }
        if (!zoneAllows(surveillance.optString("deterrentZone", "follow"), nearestRow)) {
            logger.debug("Deterrent: motion outside its zone");
            return false;
        }
        if (!scheduleAllowsNow()) {
            logger.debug("Deterrent outside its scheduled hours");
            return false;
        }

        return dispatch(action, false, validUntilElapsedMs, stillCurrent, onStarted);
    }

    /** Impact actions obey the same schedule and shared cloud-command gate as motion. */
    public boolean onImpactDetected() {
        String action = UnifiedConfigManager.getSurveillance()
                .optString("impactDeterrentAction", "silent");
        if (!"flash_lights".equals(action) && !"find_car".equals(action)) return false;
        if (!scheduleAllowsNow()) {
            logger.debug("Impact deterrent outside its scheduled hours");
            return false;
        }
        return dispatch(action, true, Long.MAX_VALUE, null, null);
    }

    /** Shared 60 s floor prevents motion and impact from issuing adjacent cloud commands. */
    private boolean dispatch(String action, boolean impact, long validUntilElapsedMs,
                             BooleanSupplier stillCurrent, Runnable onStarted) {
        long now = SystemClock.elapsedRealtime();
        if (now > validUntilElapsedMs) return false;
        long lastCommand = lastCommandTimeMs.get();
        long cooldownMs = Math.max(MIN_COMMAND_GAP_MS, getCooldownMs());
        if (lastCommand > 0L && now - lastCommand < cooldownMs) {
            logger.debug("Deterrent shared cooldown active ("
                    + (cooldownMs - (now - lastCommand)) / 1000 + "s remaining)");
            return false;
        }
        if (impact) {
            long lastImpact = lastImpactCommandTimeMs.get();
            long impactCooldownMs = impactCooldownMs(
                    UnifiedConfigManager.getSurveillance().optInt("deterrentCooldownSeconds", 60));
            if (lastImpact > 0L && now - lastImpact < impactCooldownMs) {
                logger.debug("Impact deterrent cooldown active ("
                        + (impactCooldownMs - (now - lastImpact)) / 1000 + "s remaining)");
                return false;
            }
        }
        if ("find_car".equals(action) && hornBudget.isExhausted(now)) {
            logger.info("Deterrent horn budget exhausted; using lights only");
            action = "flash_lights";
        }
        if (!commandInFlight.compareAndSet(false, true)) {
            logger.debug("Deterrent command already in flight");
            return false;
        }
        final String dispatchedAction = action;
        try {
            executor.execute(() -> {
                boolean admitted = false;
                try {
                    if (SystemClock.elapsedRealtime() > validUntilElapsedMs
                            || (stillCurrent != null && !stillCurrent.getAsBoolean())) {
                        logger.debug("Classified cloud deterrent evidence expired or changed before execution");
                        return;
                    }
                    admitted = executeDeterrent(dispatchedAction, impact, validUntilElapsedMs,
                            stillCurrent, onStarted);
                } catch (Exception e) {
                    logger.warn("Deterrent failed: " + e.getMessage());
                } finally {
                    if (admitted || stillCurrent == null) {
                        lastCommandCompletedElapsedMs.set(SystemClock.elapsedRealtime());
                    }
                    commandInFlight.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            commandInFlight.set(false);
            logger.warn("Deterrent dispatch rejected: " + e.getMessage());
            return false;
        }
        return true;
    }

    /** Execute the deterrent action (runs on the background thread). */
    private boolean executeDeterrent(String action, boolean impact, long validUntilElapsedMs,
                                     BooleanSupplier stillCurrent, Runnable onStarted) {
        boolean admitted = false;

        try {
            VehicleCommandRouter.VehicleCommand command;
            switch (action) {
                case "flash_lights":
                    command = new VehicleCommandRouter.FlashLightsCommand();
                    break;
                case "find_car":
                    command = new VehicleCommandRouter.FindCarCommand();
                    break;
                default:
                    logger.warn("Unknown deterrent action: " + action);
                    return false;
            }

            // Re-check after dispatch and stamp every attempt, including a DI5 power-gate hold.
            long commandAt = SystemClock.elapsedRealtime();
            long previousCommandAt = lastCommandTimeMs.get();
            long sharedGapMs = Math.max(MIN_COMMAND_GAP_MS, getCooldownMs());
            if (previousCommandAt > 0L && commandAt - previousCommandAt < sharedGapMs) {
                logger.debug("Deterrent shared cooldown became active before execution");
                return false;
            }
            if (commandAt > validUntilElapsedMs
                    || (stillCurrent != null && !stillCurrent.getAsBoolean())) return false;
            admitted = true;
            logger.info("Executing deterrent action: " + action);
            lastCommandTimeMs.set(commandAt);
            if (impact) lastImpactCommandTimeMs.set(commandAt);

            // The router owns capability discovery, remote-command serialization,
            // terminal confirmation, and timeout cancellation.
            publishActuationWindow(ACTUATION_WINDOW_MS);
            boolean powerConfirmed =
                    com.overdrive.app.byd.routing.DrivingSafetyGuard.isDiLink5PowerStateConfirmed();
            if (!powerConfirmed) logger.info("Deterrent " + action + " held: DI5 power state unconfirmed");
            if (powerConfirmed) {
                // DI5 confirmation can block; do not report a classified dispatch that expired during it.
                if (SystemClock.elapsedRealtime() > validUntilElapsedMs
                        || (stillCurrent != null && !stillCurrent.getAsBoolean())) {
                    publishActuationWindow(ACTUATION_SETTLE_MS);
                    logger.debug("Classified cloud deterrent evidence expired or changed before routing");
                    return true;
                }
                if (onStarted != null) onStarted.run();
                if ("find_car".equals(action)) hornBudget.record(commandAt);
                com.overdrive.app.surveillance.EventTimelineCollector.recordDeterrentFired(
                        com.overdrive.app.surveillance.EventTimelineCollector.DETERRENT_CLOUD, action);
                CommandResult result = VehicleCommandRouter.getInstance().execute(command);
                publishActuationWindow(ACTUATION_SETTLE_MS);
                logger.info("Deterrent " + action + " result=" + result.outcome
                        + " path=" + result.pathString());
                return true;
            }
            CommandResult result = CommandResult.blocked(com.overdrive.app.server.Messages.get(
                    "vehicle_control.blocked_unconfirmed"));
            publishActuationWindow(ACTUATION_SETTLE_MS);
            logger.info("Deterrent " + action + " result=" + result.outcome
                    + " path=" + result.pathString());

        } catch (Exception e) {
            logger.warn("Deterrent execution failed: " + e.getMessage());
        }
        return admitted;
    }

    // ── Config Readers ──────────────────────────────────────────────────

    /** {@code any} (default) | {@code person} | {@code person_or_vehicle}. */
    static boolean triggerAllows(String trigger, boolean sawPerson, boolean sawMovingObject) {
        if ("person".equals(trigger)) return sawPerson;
        if ("person_or_vehicle".equals(trigger)) return sawPerson || sawMovingObject;
        return true;
    }

    /** {@code follow} (default) and {@code extended} add no filter; {@code close}/{@code normal} need motion in that zone's rows. */
    static boolean zoneAllows(String zone, float nearestRow) {
        if (!"close".equals(zone) && !"normal".equals(zone)) return true;
        return !Float.isNaN(nearestRow) && !Float.isInfinite(nearestRow)
                && nearestRow >= com.overdrive.app.surveillance.MotionPipelineV2.Config
                        .maxDistanceRowForZone(zone);
    }

    /** Daily window in minutes since local midnight; start == end means all day. Off or invalid = always. */
    static boolean scheduleAllows(boolean enabled, int startMin, int endMin, int nowMin) {
        if (!enabled || startMin == endMin) return true;
        if (startMin < 0 || startMin > 1439 || endMin < 0 || endMin > 1439) return true;
        return startMin < endMin
                ? nowMin >= startMin && nowMin < endMin
                : nowMin >= startMin || nowMin < endMin;
    }

    private static boolean scheduleAllowsNow() {
        try {
            JSONObject surveillance = UnifiedConfigManager.getSurveillance();
            if (!surveillance.optBoolean("deterrentScheduleEnabled", false)) return true;
            java.util.Calendar now = java.util.Calendar.getInstance();
            return scheduleAllows(true,
                    surveillance.optInt("deterrentScheduleStartMin", 1200),
                    surveillance.optInt("deterrentScheduleEndMin", 360),
                    now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE));
        } catch (Exception e) {
            return true;
        }
    }

    // Legacy units only: the key-fob style frame can bounce the parked power reading; DiLink 5 has its own ACC path.
    private static void publishActuationWindow(long durationMs) {
        try {
            if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) return;
            actuationUntilElapsedMs = android.os.SystemClock.elapsedRealtime() + durationMs;
            UnifiedConfigManager.updateValues("surveillance", java.util.Collections.singletonMap(
                    ACTUATION_UNTIL_KEY, System.currentTimeMillis() + durationMs));
        } catch (Throwable t) {
            logger.debug("Actuation window publish failed: " + t.getMessage());
        }
    }

    /** True while this process is sending, or just sent, a deterrent command (legacy units only). */
    public static boolean isActuationWindowLive() {
        long until = actuationUntilElapsedMs;
        return until != 0L && android.os.SystemClock.elapsedRealtime() < until;
    }

    static long impactCooldownMs(int configuredSeconds) {
        return Math.max(MIN_COMMAND_GAP_MS, Math.max(0L, configuredSeconds) * 1000L);
    }

    /** True while a command runs and for ten seconds after its execution returns. */
    public static boolean shouldIgnoreImpactReport() {
        BydCloudDeterrent current = instance;
        if (current == null) return false;
        return shouldIgnoreImpactReport(current.commandInFlight.get(),
                current.lastCommandCompletedElapsedMs.get(), SystemClock.elapsedRealtime());
    }

    static boolean shouldIgnoreImpactReport(
            boolean inFlight, long completedAtElapsedMs, long nowElapsedMs) {
        return inFlight || (completedAtElapsedMs > 0L && nowElapsedMs >= completedAtElapsedMs
                && nowElapsedMs - completedAtElapsedMs < SELF_TRIGGER_IGNORE_MS);
    }

    static final class RollingHornBudget {
        private final ArrayDeque<Long> commands = new ArrayDeque<>();

        synchronized boolean isExhausted(long nowMs) {
            prune(nowMs);
            return commands.size() >= MAX_HORNS_PER_WINDOW;
        }

        synchronized void record(long nowMs) {
            prune(nowMs);
            commands.addLast(nowMs);
        }

        private void prune(long nowMs) {
            while (!commands.isEmpty() && nowMs - commands.peekFirst() >= HORN_BUDGET_WINDOW_MS) {
                commands.removeFirst();
            }
        }
    }

    private static long getCooldownMs() {
        JSONObject surveillance = UnifiedConfigManager.getSurveillance();
        int seconds = surveillance.optInt("deterrentCooldownSeconds", 60);
        return Math.max(0L, seconds) * 1000L;
    }

    /** Refresh after config or credential changes without clearing the safety rate limits. */
    public void reset() {
        long now = SystemClock.elapsedRealtime();
        if (lastCommandTimeMs.get() > 0L) lastCommandTimeMs.set(now);
        if (lastImpactCommandTimeMs.get() > 0L) lastImpactCommandTimeMs.set(now);
    }
}
