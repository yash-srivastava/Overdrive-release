package com.overdrive.app.power;

/**
 * BYD100F parked A/B (#1911, see {@code camera.Byd100fParkedAb}): keeps the MCU awake while
 * parked by writing {@code POWER_KEEP_MCU_WAKEUP_SET = 10} on the power device every 5 s while the
 * power level is OFF, with one {@code wakeUpMcu()} when the loop starts. Replaces the car
 * sentry-mode pair and the 409 vote for that A/B only.
 *
 * <p>One loop per parked cycle (the sentry generation). It stops when {@link Conditions#stopReason}
 * returns a reason (ACC on, opt-in off, parked holds ended, daemon stopping) or on {@link #stop}.
 * Hardware and conditions are injected, so it runs in JVM tests.
 */
public final class Byd100fMcuKeepAwakeLoop {

    /** Framework class and field that hold the protocol-specific feature id. */
    static final String FEATURE_CLASS = "android.hardware.bydauto.BYDAutoFeatureIds$Power";
    static final String FEATURE_CLASS_TOP = "android.hardware.bydauto.BYDAutoFeatureIds";
    static final String FEATURE_FIELD = "POWER_KEEP_MCU_WAKEUP_SET";

    /** Hardware calls; each must be bounded by the caller. */
    public interface Hardware {
        /** {@code BYDAutoPowerDevice.wakeUpMcu()}; true when the HAL returned 0. */
        boolean wakeUpMcu();

        /** Power-device write {@code featureId <- value}; true when the HAL accepted it. */
        boolean write(int featureId, int value);

        void log(String line);
    }

    /** Live conditions, read every tick. */
    public interface Conditions {
        /** Null while the loop should keep running for {@code generation}; else why it stops. */
        String stopReason(long generation);

        /** True when the keep-awake write is due now (power level OFF). */
        boolean writeDue();
    }

    /** Called once when a loop ends by its own conditions (not by {@link #stop}). */
    public interface ExitListener {
        void onExit(long generation, String reason);
    }

    private final Hardware hardware;
    private final Conditions conditions;
    private final ExitListener exitListener;
    private final long intervalMs;
    private final int value;

    private final Object lock = new Object();
    private Thread worker;
    private long workerGeneration = Long.MIN_VALUE;

    public Byd100fMcuKeepAwakeLoop(Hardware hardware, Conditions conditions,
            ExitListener exitListener, long intervalMs, int value) {
        this.hardware = hardware;
        this.conditions = conditions;
        this.exitListener = exitListener;
        this.intervalMs = Math.max(1L, intervalMs);
        this.value = value;
    }

    /**
     * Starts the loop for {@code generation} unless it already runs for it. A loop for an older
     * generation is stopped first. True when a new loop was started.
     */
    public boolean ensureRunning(long generation, int featureId) {
        synchronized (lock) {
            if (worker != null && worker.isAlive() && workerGeneration == generation) {
                return false;
            }
            stopLocked();
            Thread t = new Thread(() -> run(generation, featureId),
                    "Byd100fMcuKeepAwake-" + generation);
            t.setDaemon(true);
            worker = t;
            workerGeneration = generation;
            t.start();
            return true;
        }
    }

    /** Stops the running loop, if any; no exit callback. */
    public void stop(String reason) {
        boolean stopped;
        synchronized (lock) {
            stopped = worker != null && worker.isAlive();
            stopLocked();
        }
        if (stopped) {
            hardware.log("BYD100F parked A/B: MCU keep-awake stopped (" + reason + ") (#1911)");
        }
    }

    public boolean isRunningFor(long generation) {
        synchronized (lock) {
            return worker != null && worker.isAlive() && workerGeneration == generation;
        }
    }

    private void stopLocked() {
        Thread t = worker;
        worker = null;
        workerGeneration = Long.MIN_VALUE;
        if (t != null) {
            t.interrupt();
        }
    }

    private boolean isCurrent(long generation) {
        synchronized (lock) {
            return worker == Thread.currentThread() && workerGeneration == generation;
        }
    }

    private void run(long generation, int featureId) {
        String exitReason = null;
        long writes = 0;
        long failures = 0;
        try {
            boolean woke;
            try {
                woke = hardware.wakeUpMcu();
            } catch (Throwable t) {
                woke = false;
            }
            hardware.log("BYD100F parked A/B: MCU keep-awake started (feature " + featureId
                    + " <- " + value + " every " + intervalMs + " ms; wakeUpMcu "
                    + (woke ? "ok" : "failed") + ") (#1911)");
            while (isCurrent(generation)) {
                String reason;
                try {
                    reason = conditions.stopReason(generation);
                } catch (Throwable t) {
                    reason = "condition check failed: " + t.getMessage();
                }
                if (reason != null) {
                    exitReason = reason;
                    break;
                }
                boolean due;
                try {
                    due = conditions.writeDue();
                } catch (Throwable t) {
                    due = false;
                }
                if (due) {
                    boolean ok;
                    try {
                        ok = hardware.write(featureId, value);
                    } catch (Throwable t) {
                        ok = false;
                    }
                    writes++;
                    if (!ok) {
                        failures++;
                        // First failure, then one line per ~5 min at the 5 s cadence.
                        if (failures == 1 || failures % 60 == 0) {
                            hardware.log("BYD100F parked A/B: MCU keep-awake write rejected ("
                                    + failures + " of " + writes + ") (#1911)");
                        }
                    } else if (writes == 1) {
                        hardware.log("BYD100F parked A/B: first MCU keep-awake write accepted"
                                + " (#1911)");
                    }
                }
                try {
                    Thread.sleep(intervalMs);
                } catch (InterruptedException interrupted) {
                    if (!isCurrent(generation)) break;
                }
            }
        } finally {
            boolean ownExit;
            synchronized (lock) {
                ownExit = worker == Thread.currentThread();
                if (ownExit) {
                    worker = null;
                    workerGeneration = Long.MIN_VALUE;
                }
            }
            if (ownExit && exitReason != null) {
                hardware.log("BYD100F parked A/B: MCU keep-awake stopped (" + exitReason
                        + "; " + writes + " writes, " + failures + " rejected) (#1911)");
                if (exitListener != null) {
                    try {
                        exitListener.onExit(generation, exitReason);
                    } catch (Throwable ignored) {
                        // Listener problems never break the loop's exit.
                    }
                }
            }
        }
    }

    // ==================== Feature id ====================

    private static volatile boolean featureResolved;
    private static volatile Integer featureId;

    /**
     * {@code POWER_KEEP_MCU_WAKEUP_SET} as the car's own framework defines it, or null when this
     * firmware has no such field. Read by reflection from the platform class (never from our
     * compile stubs, which are not in the APK), because the value depends on the bus protocol: in
     * the BYD framework it is {@code isCanFD ? 0xAA000244 : 677470}. Never guessed. Cached.
     */
    public static Integer resolveFeatureId() {
        if (featureResolved) return featureId;
        Integer found = readStaticInt(FEATURE_CLASS, FEATURE_FIELD);
        if (found == null) found = readStaticInt(FEATURE_CLASS_TOP, FEATURE_FIELD);
        featureId = found;
        featureResolved = true;
        return found;
    }

    static Integer readStaticInt(String className, String fieldName) {
        try {
            Class<?> cls = Class.forName(className);
            java.lang.reflect.Field field = cls.getField(fieldName);
            if (field.getType() != int.class
                    || !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            return field.getInt(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
