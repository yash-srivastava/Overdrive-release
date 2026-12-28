package com.overdrive.app.byd.assist;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.dilink5.Dilink5SdkInjector;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Field;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Opt-in "driver monitoring off at every ignition" for D50F head units (Seal 2026, Android 13).
 *
 * <p>Same switches and values as the car's own Cabin Perception page: fatigue and distraction
 * warnings ({@code *_SWITCH_S}, 1 on / 2 off), then the DMS master ({@code SETTING_DMS_CONFIG_MODE},
 * reads 0/1 on, 2 off; written with 3 for off). IDs come from {@code BYDAutoFeatureIds$Setting} at
 * runtime, so the CAN-FD or classic variant is whatever the framework picked. Runs once per
 * ignition, only while stationary, only for switches that read ON, and verifies by readback.
 * Uses the same {@code assistOffDms} opt-in as the Sealion 7 profile.
 *
 * <p>Works in any ingestion mode (#1252): on a Seal D50F the DiLink 5 mode breaks the cameras,
 * so the Default mode must carry this too. Off DiLink 5 the SDK classes are on the normal app
 * loader ({@link Dilink5SdkInjector#ensure} is a no-op there).
 *
 * <p>Also offers {@code assistOffSlw}: the speed-limit warning off at every ignition, through
 * {@link BydDataCollector#setSpeedLimitWarning} (the same route as the automation action) and
 * confirmed by {@link BydDataCollector#readSpeedLimitWarningNow}.
 */
public final class D50fDmsOffApplier {

    private static final DaemonLogger logger = DaemonLogger.getInstance("D50fDmsOff");

    private static final String SETTING_DEVICE =
            "android.hardware.bydauto.setting.BYDAutoSettingDevice";
    private static final String SETTING_IDS = "android.hardware.bydauto.BYDAutoFeatureIds$Setting";

    private static final long READY_DEADLINE_MS = 90_000L;
    private static final long POLL_MS = 3_000L;
    private static final long READBACK_MS = 6_000L;
    private static final int ATTEMPTS = 3;
    // The settings app spaces writes to one ECU group by 200 ms; these share a group.
    private static final long WRITE_GAP_MS = 300L;
    /**
     * After the first pass, keep watching while the car stays stationary (#1252: a BYD-app
     * pre-heat wakes the head unit, the pass runs then, and the car restores DMS at the real
     * start with no new ignition edge). Ends when the car moves, at ACC OFF, or after this long.
     */
    static final long WATCH_MAX_MS = 45L * 60_000L;
    static final long WATCH_POLL_MS = 10_000L;
    /** Re-applies per switch per ignition, so a driver who turns one back on isn't fought. */
    static final int MAX_REAPPLY = 3;

    /** The resolved settings device and ids, kept for the watch. */
    private static final class DmsHandle {
        final Object device;
        final int[][] ids;
        final int studyId;

        DmsHandle(Object device, int[][] ids, int studyId) {
            this.device = device;
            this.ids = ids;
            this.studyId = studyId;
        }
    }

    /** D50F-only opt-in (vehicle section); not part of the Sealion 7 profile's controls. */
    public static final String KEY_SLW = "assistOffSlw";

    /** One switch: label, status id field, set id field, raw OFF value to write. */
    private static final String[][] SWITCHES = {
            {"fatigue", "SETTING_FATIGUE_RELIEF_SWITCH_S", "SETTING_FATIGUE_RELIEF_SWITCH_S_SET", "2"},
            {"distraction", "SETTING_DISTRACTION_SWITCH_S", "SETTING_DISTRACTION_SWITCH_S_SET", "2"},
            {"dms", "SETTING_DMS_CONFIG_MODE", "SETTING_DMS_CONFIG_MODE_SET", "3"},
    };

    private static final Object LOCK = new Object();
    private static final AtomicLong cycleGeneration = new AtomicLong();
    private static long evaluatedCycle = Long.MIN_VALUE;
    private static ExecutorService executor;
    private static Future<?> pending;

    private D50fDmsOffApplier() {
    }

    /** True on D50F head units ({@code Build.MODEL} like {@code D50F_LC}). */
    public static boolean isD50fPlatform() {
        return isD50fModel(Build.MODEL);
    }

    static boolean isD50fModel(String model) {
        return model != null && model.trim().toUpperCase(Locale.US).startsWith("D50F");
    }

    /** Whether the DMS / SLW off toggles apply to this head unit (D50F, any ingestion mode). */
    public static boolean available() {
        return isD50fPlatform();
    }

    public static void onAccOn(Context context) {
        schedule(context, cycleGeneration.incrementAndGet(), "ACC ON");
    }

    public static void onAccOff() {
        cycleGeneration.incrementAndGet();
        synchronized (LOCK) {
            if (pending != null) {
                pending.cancel(true);
                pending = null;
            }
        }
    }

    /** Producer started with ACC already on (boot has no edge). */
    public static void onProducerStarted(Context context) {
        schedule(context, cycleGeneration.get(), "producer start");
    }

    private static void schedule(Context context, long cycle, String trigger) {
        if (context == null || !available()) return;
        // A Service Mode pause changes nothing on the car by itself. Asked before the cycle is marked, so a
        // pause doesn't use it up.
        if (ServiceVisit.isHiddenInConfig()
                || ServiceModeFeatureGate.isPausedInConfig("vehicle_assistance")) return;
        synchronized (LOCK) {
            if (evaluatedCycle == cycle) return;
            evaluatedCycle = cycle;
        }
        if (!optedInDms() && !optedInSlw()) return;
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        synchronized (LOCK) {
            if (cycleGeneration.get() != cycle) return;
            if (executor == null) {
                executor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "D50fDmsOff");
                    t.setDaemon(true);
                    return t;
                });
            }
            if (pending != null) pending.cancel(true);
            pending = executor.submit(() -> run(app, cycle, trigger));
        }
    }

    private static boolean optedInDms() {
        return MANUAL.get() == Boolean.TRUE || optedIn(DiLink5AssistOffProfile.KEY_DMS);
    }

    /** True on the thread of an explicit request (automation action): no opt-in needed. */
    private static final ThreadLocal<Boolean> MANUAL = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicBoolean MANUAL_RUNNING =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static ExecutorService manualExecutor;

    /**
     * Automation action "Driver monitoring off" (#1252): one DMS-off pass now, on its own
     * thread so it isn't queued behind the stationary watch. Same rules as the ignition pass
     * (stationary only, readback, stops at ACC OFF), but without the global opt-in.
     *
     * @return false when this isn't a D50F head unit or a request is already running
     */
    public static boolean requestNow(Context context) {
        if (context == null || !available()) return false;
        if (!MANUAL_RUNNING.compareAndSet(false, true)) return false;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        long cycle = cycleGeneration.get();
        synchronized (LOCK) {
            if (manualExecutor == null) {
                manualExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "D50fDmsOffNow");
                    t.setDaemon(true);
                    return t;
                });
            }
            manualExecutor.submit(() -> {
                MANUAL.set(Boolean.TRUE);
                try {
                    logger.info("D50F DMS off: requested now (automation), cycle " + cycle);
                    runDms(app, cycle);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (Throwable failure) {
                    logger.warn("D50F DMS off (requested): aborted: " + failure);
                } finally {
                    MANUAL.remove();
                    MANUAL_RUNNING.set(false);
                }
            });
        }
        return true;
    }

    private static boolean optedInSlw() {
        return optedIn(KEY_SLW);
    }

    private static boolean optedIn(String key) {
        try {
            return UnifiedConfigManager.getVehicle().optBoolean(key, false);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static void run(Context context, long cycle, String trigger) {
        logger.info("D50F DMS off: cycle " + cycle + " (" + trigger + ", mode "
                + (DiLink5Platform.isSelected() ? "DiLink 5" : "default") + ")");
        try {
            DmsHandle dms = optedInDms() ? runDms(context, cycle) : null;
            if (optedInSlw()) runSlw(cycle);
            watch(dms, cycle);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.info("D50F DMS off: interrupted (ACC OFF)");
        } catch (Throwable failure) {
            logger.warn("D50F DMS off: aborted: " + failure);
        }
    }

    /** The first pass; returns the handle for the watch, or null when DMS can't be reached. */
    private static DmsHandle runDms(Context context, long cycle) throws InterruptedException {
        if (!Dilink5SdkInjector.ensure(context)) {
            logger.warn("D50F DMS off: skipped: SDK not loaded");
            return null;
        }
        int[][] ids = resolveIds();
        Integer studyId = settingId("SETTING_DMS_STUDY_CONFIG");
        if (ids == null || studyId == null) {
            logger.warn("D50F DMS off: skipped: DMS feature ids not in this framework");
            return null;
        }
        Object device = BydDeviceHelper.getDevice(SETTING_DEVICE, context);
        if (device == null) {
            logger.warn("D50F DMS off: skipped: setting device unavailable");
            return null;
        }
        DmsHandle handle = new DmsHandle(device, ids, studyId);
        // Ready = the car reports a DMS (the settings page's own visibility check) and the
        // car is stationary.
        long start = SystemClock.elapsedRealtime();
        while (true) {
            if (!current(cycle)) return null;
            int study = read(device, studyId);
            String motion = motion();
            if (study == 1 && motion == null) break;
            if (SystemClock.elapsedRealtime() - start >= READY_DEADLINE_MS) {
                logger.warn("D50F DMS off: not ready yet (dms config=" + study
                        + (motion != null ? ", " + motion : "") + "); the watch keeps checking");
                return handle;
            }
            Thread.sleep(POLL_MS);
        }
        for (int i = 0; i < SWITCHES.length; i++) {
            if (!applyOne(device, cycle, SWITCHES[i][0], ids[i][0], ids[i][1],
                    Integer.parseInt(SWITCHES[i][3]))) {
                return handle;
            }
        }
        return handle;
    }

    /**
     * Keeps the switches off while the car is stationary after the first pass. A switch that reads
     * ON again is written off again, at most {@link #MAX_REAPPLY} times per ignition.
     */
    private static void watch(DmsHandle dms, long cycle) throws InterruptedException {
        int[] dmsReapplied = new int[SWITCHES.length];
        int slwReapplied = 0;
        long start = SystemClock.elapsedRealtime();
        while (SystemClock.elapsedRealtime() - start < WATCH_MAX_MS) {
            Thread.sleep(WATCH_POLL_MS);
            if (!current(cycle)) return;
            String motion = motion();
            if (motion != null) {
                logger.info("D50F DMS off: car moving (" + motion + "), watch ended");
                return;
            }
            // Only once the car reports its DMS (the settings page's own check): before that a
            // 0 is not a real "on".
            if (dms != null && optedInDms() && read(dms.device, dms.studyId) == 1) {
                for (int i = 0; i < SWITCHES.length; i++) {
                    int state = read(dms.device, dms.ids[i][0]);
                    if (!isOn(SWITCHES[i][0], state) || dmsReapplied[i] >= MAX_REAPPLY) continue;
                    dmsReapplied[i]++;
                    logger.info("D50F DMS off " + SWITCHES[i][0] + ": back on (" + state
                            + "), writing again (" + dmsReapplied[i] + "/" + MAX_REAPPLY + ")");
                    if (!applyOne(dms.device, cycle, SWITCHES[i][0], dms.ids[i][0], dms.ids[i][1],
                            Integer.parseInt(SWITCHES[i][3]))) {
                        return;
                    }
                }
            }
            if (optedInSlw() && slwReapplied < MAX_REAPPLY) {
                Boolean slw = BydDataCollector.getInstance().readSpeedLimitWarningNow();
                if (Boolean.TRUE.equals(slw)) {
                    slwReapplied++;
                    logger.info("D50F SLW off: back on, writing again ("
                            + slwReapplied + "/" + MAX_REAPPLY + ")");
                    if (!slwOff(BydDataCollector.getInstance(), cycle, slw)) return;
                }
            }
        }
        logger.info("D50F DMS off: watch ended after " + (WATCH_MAX_MS / 60_000L) + " min");
    }

    /** Speed-limit warning off: wait for a readable state while stationary, write, verify. */
    private static void runSlw(long cycle) throws InterruptedException {
        BydDataCollector collector = BydDataCollector.getInstance();
        long start = SystemClock.elapsedRealtime();
        Boolean state;
        while (true) {
            if (!current(cycle) || !optedInSlw()) return;
            state = collector.readSpeedLimitWarningNow();
            if (state != null && motion() == null) break;
            if (SystemClock.elapsedRealtime() - start >= READY_DEADLINE_MS) {
                String motion = motion();
                logger.warn("D50F SLW off: skipped: not ready (state="
                        + (state == null ? "unreadable" : state ? "on" : "off")
                        + (motion != null ? ", " + motion : "") + ")");
                return;
            }
            Thread.sleep(POLL_MS);
        }
        // A later restore by the car is caught by watch().
        slwOff(collector, cycle, state);
    }

    /** False when the run must stop (moving, superseded, opt-in cleared). */
    private static boolean slwOff(BydDataCollector collector, long cycle, Boolean state)
            throws InterruptedException {
        if (Boolean.FALSE.equals(state)) {
            logger.info("D50F SLW off: already off");
            return true;
        }
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            if (!current(cycle) || !optedInSlw()) return false;
            String motion = motion();
            if (motion != null) {
                logger.warn("D50F SLW off: stopped: " + motion);
                return false;
            }
            boolean sent = collector.setSpeedLimitWarning(false);
            logger.info("D50F SLW off: set attempt " + attempt + " -> " + sent);
            long until = SystemClock.elapsedRealtime() + READBACK_MS;
            do {
                Thread.sleep(500L);
                if (Boolean.FALSE.equals(collector.readSpeedLimitWarningNow())) {
                    logger.info("D50F SLW off: verified off");
                    return true;
                }
            } while (SystemClock.elapsedRealtime() < until);
            Thread.sleep(2_000L);
        }
        logger.warn("D50F SLW off: not confirmed, readback "
                + collector.readSpeedLimitWarningNow());
        return true;
    }

    /** Returns false when the whole run must stop (moving, superseded, opt-in cleared). */
    private static boolean applyOne(Object device, long cycle, String name, int statusId,
            int setId, int offValue) throws InterruptedException {
        int state = read(device, statusId);
        if (isOff(name, state)) {
            logger.info("D50F DMS off " + name + ": already off (" + state + ")");
            return true;
        }
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            if (!current(cycle)) return false;
            if (!optedInDms()) {
                logger.info("D50F DMS off: opt-in turned off, stopping");
                return false;
            }
            String motion = motion();
            if (motion != null) {
                logger.warn("D50F DMS off: stopped before " + name + ": " + motion);
                return false;
            }
            int code = BydDeviceHelper.sendSetCommandRaw(device, setId, offValue);
            logger.info("D50F DMS off " + name + ": set(" + setId + ", " + offValue
                    + ") attempt " + attempt + " -> " + code);
            long until = SystemClock.elapsedRealtime() + READBACK_MS;
            do {
                Thread.sleep(500L);
                state = read(device, statusId);
                if (isOff(name, state)) {
                    logger.info("D50F DMS off " + name + ": verified off (" + state + ")");
                    Thread.sleep(WRITE_GAP_MS);
                    return true;
                }
            } while (SystemClock.elapsedRealtime() < until);
            Thread.sleep(2_000L);
        }
        logger.warn("D50F DMS off " + name + ": not confirmed, readback " + state);
        return true;
    }

    /** A clean ON reading (not a failed read): master 0/1, warnings 1. */
    static boolean isOn(String name, int state) {
        return "dms".equals(name) ? (state == 0 || state == 1) : state == 1;
    }

    /** Car's own readings: master is on at 0/1 and off at 2; the warnings are 1 on, 2 off. */
    private static boolean isOff(String name, int state) {
        return "dms".equals(name) ? (state == 2 || state == 3) : state == 2;
    }

    private static boolean current(long cycle) {
        return cycleGeneration.get() == cycle && !Thread.currentThread().isInterrupted()
                && available() && !heldForServiceVisit();
    }

    /**
     * True when a hidden Service Mode visit stops the ignition pass and its watch at their next step. An explicit
     * request (the automation action, the owner's dms-off) still runs.
     */
    private static boolean heldForServiceVisit() {
        return MANUAL.get() != Boolean.TRUE && (ServiceVisit.isHiddenInConfig()
                || ServiceModeFeatureGate.isPausedInConfig("vehicle_assistance"));
    }

    /** Null when stationary (known speed at most 3 km/h, or gear P), otherwise the reason. */
    private static String motion() {
        double speed = Double.NaN;
        int gear = BydVehicleData.UNAVAILABLE;
        try {
            BydVehicleData data = BydDataCollector.getInstance().getData();
            if (data != null) {
                if (Double.isFinite(data.speedKmh)) speed = data.speedKmh;
                if (DiLink5AssistOffPlan.isKnownGear(data.gearMode)) gear = data.gearMode;
            }
        } catch (Throwable ignored) {
            // Unknown speed and gear: not stationary.
        }
        return DiLink5AssistOffPlan.isStationary(speed, gear)
                ? null : DiLink5AssistOffPlan.describeMotion(speed, gear);
    }

    private static int read(Object device, int featureId) {
        return BydDeviceHelper.getIntValue(BydDeviceHelper.callGet(device, featureId, int.class));
    }

    /** {status, set} id pairs in {@link #SWITCHES} order, or null if any is missing. */
    private static int[][] resolveIds() {
        int[][] ids = new int[SWITCHES.length][];
        for (int i = 0; i < SWITCHES.length; i++) {
            Integer status = settingId(SWITCHES[i][1]);
            Integer set = settingId(SWITCHES[i][2]);
            if (status == null || set == null) return null;
            ids[i] = new int[]{status, set};
        }
        return ids;
    }

    private static Integer settingId(String name) {
        try {
            Class<?> table = Class.forName(SETTING_IDS, true,
                    Dilink5SdkInjector.class.getClassLoader());
            Field f = table.getField(name);
            return f.getInt(null);
        } catch (Throwable missing) {
            return null;
        }
    }
}
