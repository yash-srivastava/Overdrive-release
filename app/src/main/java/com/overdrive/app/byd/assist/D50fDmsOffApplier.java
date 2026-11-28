package com.overdrive.app.byd.assist;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.dilink5.Dilink5SdkInjector;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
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
        String model = Build.MODEL;
        return model != null && model.trim().toUpperCase(Locale.US).startsWith("D50F");
    }

    /** Whether the DMS-off toggle applies to this head unit (DiLink 5 mode on D50F). */
    public static boolean available() {
        return DiLink5Platform.isSelected() && isD50fPlatform();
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
        synchronized (LOCK) {
            if (evaluatedCycle == cycle) return;
            evaluatedCycle = cycle;
        }
        if (!optedIn()) return;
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

    private static boolean optedIn() {
        try {
            return UnifiedConfigManager.getVehicle()
                    .optBoolean(DiLink5AssistOffProfile.KEY_DMS, false);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static void run(Context context, long cycle, String trigger) {
        logger.info("D50F DMS off: cycle " + cycle + " (" + trigger + ")");
        try {
            if (!Dilink5SdkInjector.ensure(context)) {
                logger.warn("D50F DMS off: skipped: SDK not loaded");
                return;
            }
            int[][] ids = resolveIds();
            Integer studyId = settingId("SETTING_DMS_STUDY_CONFIG");
            if (ids == null || studyId == null) {
                logger.warn("D50F DMS off: skipped: DMS feature ids not in this framework");
                return;
            }
            Object device = BydDeviceHelper.getDevice(SETTING_DEVICE, context);
            if (device == null) {
                logger.warn("D50F DMS off: skipped: setting device unavailable");
                return;
            }
            // Ready = the car reports a DMS (the settings page's own visibility check) and the
            // car is stationary.
            long start = SystemClock.elapsedRealtime();
            while (true) {
                if (!current(cycle)) return;
                int study = read(device, studyId);
                String motion = motion();
                if (study == 1 && motion == null) break;
                if (SystemClock.elapsedRealtime() - start >= READY_DEADLINE_MS) {
                    logger.warn("D50F DMS off: skipped: not ready (dms config=" + study
                            + (motion != null ? ", " + motion : "") + ")");
                    return;
                }
                Thread.sleep(POLL_MS);
            }
            for (int i = 0; i < SWITCHES.length; i++) {
                if (!applyOne(device, cycle, SWITCHES[i][0], ids[i][0], ids[i][1],
                        Integer.parseInt(SWITCHES[i][3]))) {
                    return;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.info("D50F DMS off: interrupted (ACC OFF)");
        } catch (Throwable failure) {
            logger.warn("D50F DMS off: aborted: " + failure);
        }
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
            if (!optedIn()) {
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

    /** Car's own readings: master is on at 0/1 and off at 2; the warnings are 1 on, 2 off. */
    private static boolean isOff(String name, int state) {
        return "dms".equals(name) ? (state == 2 || state == 3) : state == 2;
    }

    private static boolean current(long cycle) {
        return cycleGeneration.get() == cycle && !Thread.currentThread().isInterrupted()
                && available();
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
