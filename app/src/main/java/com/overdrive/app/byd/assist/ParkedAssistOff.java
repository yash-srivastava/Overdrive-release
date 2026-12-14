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
import com.overdrive.app.power.AdbRecoveryLease;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;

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
    public static final String KEY = "assistOffSlwParked";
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
        if (context == null || evaluated || !collector.isAccOn() || !collector.isInitialized()) return;
        evaluated = true;
        try {
            // Claim before reading preferences. Enabling a switch mid-drive must wait for the next ACC edge.
            if (!claim(marker(context), AdbRecoveryLease.currentBootId())) return;
            if (!optedIn() || !supported()) return;
            boolean di5 = DiLink5Platform.isSelected();
            worker = new Thread(() -> run(context, collector, di5), "ParkedAssistOff");
            worker.setDaemon(true);
            worker.start();
        } catch (IOException | RuntimeException | LinkageError failure) {
            logger.warn("SLW startup skipped: " + failure);
        }
    }

    // A producer can restart within a drive. Only ACC OFF or a fresh boot re-arms a startup.
    private static File marker(Context context) {
        String name = ".parked-assist-cycle";
        if (!DiLink5Platform.isSelected()) return new File(ScratchRoot.path(name));
        File dir = context.getFilesDir();
        if (dir == null) throw new IllegalStateException("App storage unavailable");
        return new File(dir, name);
    }

    static boolean claim(File marker, String bootId) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(marker, "rw");
                FileLock lock = file.getChannel().tryLock()) {
            if (lock == null || (file.length() > 0 && bootId.equals(file.readUTF()))) return false;
            file.seek(0);
            file.writeUTF(bootId);
            file.setLength(file.getFilePointer());
            return true;
        }
    }

    public synchronized void stop() {
        Thread old = worker;
        worker = null;
        if (old != null) old.interrupt();
    }

    public synchronized void onAccOff(Context context) {
        stop();
        evaluated = false;
        try {
            File file = marker(context);
            if (!file.delete() && file.exists()) logger.warn("Could not re-arm parked assistance");
        } catch (RuntimeException failure) {
            logger.warn("Parked assistance reset failed: " + failure);
        }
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
        if (reading.speedKmh > 0 || (isKnownGear(reading.gearMode) && reading.gearMode != GEAR_PARK)) {
            return Decision.STOP;
        }
        // The previous ignition's OFF can arrive before the restored power-on state.
        if (reading.gearMode != GEAR_PARK || reading.speedKmh != 0 || !Boolean.TRUE.equals(slw)) {
            return Decision.WAIT;
        }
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
                if (Boolean.TRUE.equals(slw) && !optedIn()) return;
                Decision decision = decide(motion(context, collector, di5), slw);
                if (decision == Decision.STOP) return;
                if (decision == Decision.WAIT) {
                    Thread.sleep(READINESS_POLL_MS);
                    continue;
                }
                if (!current(collector, di5) || SystemClock.elapsedRealtime() >= deadline) return;
                if (!collector.setSpeedLimitWarning(false, false)) {
                    logger.warn("SLW startup request rejected");
                    return;
                }
                long until = Math.min(deadline, SystemClock.elapsedRealtime() + VERIFY_WINDOW_MS);
                do {
                    Thread.sleep(VERIFY_POLL_MS);
                    if (!current(collector, di5) || SystemClock.elapsedRealtime() >= until) break;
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
