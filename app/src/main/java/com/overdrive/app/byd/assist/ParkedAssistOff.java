package com.overdrive.app.byd.assist;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.BydFeatureIds;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.AccMonitor;

import org.json.JSONObject;

import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.GEAR_PARK;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.READINESS_DEADLINE_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.READINESS_POLL_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.VERIFY_POLL_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.VERIFY_WINDOW_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.isKnownGear;

/** One parked SLW request per ignition on cars without a dedicated startup profile. */
public final class ParkedAssistOff {
    private static final DaemonLogger logger = DaemonLogger.getInstance("ParkedAssistOff");
    // Previously inert profile settings (including restored backups) cannot opt another car in.
    static final String KEY = "assistOffSlwParked";
    private boolean evaluated;
    private volatile Thread worker;

    /** Keep the existing SLW preference and worker on the Sealion 7 and D50F. */
    public static String preferenceKey(JSONObject vehicle) {
        return preferenceKey(vehicle, DiLink5Platform.isSelected(), D50fDmsOffApplier.available());
    }

    static String preferenceKey(JSONObject vehicle, boolean di5, boolean d50f) {
        boolean dedicated = d50f || DiLink5AssistOffGate.modelConfirmedForProfile(
                di5, vehicle.optString("modelId"), vehicle.optString("modelSource"));
        return dedicated ? DiLink5AssistOffProfile.KEY_SLW : KEY;
    }

    static boolean optedIn(JSONObject vehicle, boolean di5, boolean d50f) {
        return Boolean.TRUE.equals(vehicle.opt(KEY)) && KEY.equals(preferenceKey(vehicle, di5, d50f));
    }

    /** Never write a fallback feature ID at ignition. DiLink 5 uses the live adapter. */
    public static boolean supported() {
        return DiLink5Platform.isSelected() || (BydFeatureIds.declares(
                "Adas.ADAS_SLW_FUNC_SWITCH_STATE", BydFeatureIds.ADAS_SLW_FUNC_SWITCH_STATE)
                && BydFeatureIds.declares("Adas.ADAS_SLW_FUNC_SWITCH_STATE_SET",
                        BydFeatureIds.ADAS_SLW_FUNC_SWITCH_STATE_SET));
    }

    private static boolean optedIn() {
        return optedIn(UnifiedConfigManager.getVehicle(), DiLink5Platform.isSelected(),
                D50fDmsOffApplier.available());
    }

    /** Repeated ON reports and startup reconciliation are the same ignition. */
    public synchronized void onPowerOn(Context context, BydDataCollector collector) {
        if (context == null || evaluated) return;
        evaluated = true;
        try {
            if (!optedIn() || !supported()) return;
            boolean di5 = DiLink5Platform.isSelected();
            worker = new Thread(() -> run(context, collector, di5), "ParkedAssistOff");
            worker.setDaemon(true);
            worker.start();
        } catch (RuntimeException failure) {
            logger.warn("SLW startup skipped: " + failure);
        }
    }

    /** Revoke any in-flight attempt before the next ignition. */
    public synchronized void cancel() {
        Thread old = worker;
        worker = null;
        evaluated = false;
        if (old != null) old.interrupt();
    }

    private boolean current(BydDataCollector collector, boolean di5) {
        return worker == Thread.currentThread() && !Thread.currentThread().isInterrupted()
                && collector.isAccOn() && collector.isInitialized()
                && DiLink5Platform.isSelected() == di5
                && (di5 || (AccMonitor.isAccStateAuthoritative() && AccMonitor.isAccOn()));
    }

    private static DiLink5AssistOffStationaryReader.Reading motion(
            Context context, BydDataCollector collector, boolean di5) {
        if (!di5) {
            return new DiLink5AssistOffStationaryReader.Reading(
                    collector.readSpeedNowKmh(), collector.readGearNow());
        }
        // Require live adapter readings. A snapshot from the previous drive cannot authorize a write.
        return DiLink5AssistOffStationaryReader.resolve(context, Double.NaN, BydVehicleData.UNAVAILABLE);
    }

    enum Decision { WAIT, STOP, SEND }

    static Decision decide(DiLink5AssistOffStationaryReader.Reading reading, Boolean slw) {
        if (reading.speedKmh > 0 || (isKnownGear(reading.gearMode) && reading.gearMode != GEAR_PARK)
                || Boolean.FALSE.equals(slw)) return Decision.STOP;
        if (reading.gearMode != GEAR_PARK || reading.speedKmh != 0 || slw == null) return Decision.WAIT;
        return Decision.SEND;
    }

    private static Boolean read(Context context, BydDataCollector collector, boolean di5) {
        return di5 ? DiLink5AssistOffApplier.readParkedSlw(context, collector)
                : collector.readSpeedLimitWarningNow();
    }

    private void run(Context context, BydDataCollector collector, boolean di5) {
        try {
            long deadline = SystemClock.elapsedRealtime() + READINESS_DEADLINE_MS;
            while (current(collector, di5) && optedIn()) {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    logger.info("SLW startup skipped: switch or parked state unavailable");
                    return;
                }
                Boolean slw = read(context, collector, di5);
                Decision decision = decide(motion(context, collector, di5), slw);
                if (decision == Decision.STOP) return;
                if (decision == Decision.WAIT) {
                    Thread.sleep(READINESS_POLL_MS);
                    continue;
                }
                if (!optedIn() || !current(collector, di5)
                        || SystemClock.elapsedRealtime() >= deadline) return;
                collector.setSpeedLimitWarning(false, false);
                long until = SystemClock.elapsedRealtime() + VERIFY_WINDOW_MS;
                do {
                    Thread.sleep(VERIFY_POLL_MS);
                    if (!current(collector, di5)) return;
                    if (Boolean.FALSE.equals(read(context, collector, di5))) {
                        logger.info("SLW verified off");
                        return;
                    }
                } while (SystemClock.elapsedRealtime() < until);
                logger.warn("SLW off not confirmed");
                return;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | LinkageError failure) {
            logger.warn("SLW startup aborted: " + failure);
        }
    }
}
