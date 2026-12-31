package com.overdrive.app.byd.assist;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.BydFeatureIds;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.config.VehicleModelSelection;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.AccMonitor;
import com.overdrive.app.power.AdbRecoveryLease;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.util.EnumSet;

import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.GEAR_PARK;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.READINESS_DEADLINE_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.READINESS_POLL_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.VERIFY_POLL_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.VERIFY_WINDOW_MS;
import static com.overdrive.app.byd.assist.DiLink5AssistOffPlan.isKnownGear;

/** One request per selected switch on each ignition, only with live P and zero speed. */
public final class ParkedAssistOff {
    private static final DaemonLogger logger = DaemonLogger.getInstance("ParkedAssistOff");
    private static final Control[] ORDER = {Control.SLW, Control.LDA, Control.CPD};
    private boolean evaluated;
    private volatile Thread worker;

    public static String key(Control control) {
        return control.configKey() + "Parked";
    }

    private static EnumSet<Control> legacyControls() {
        EnumSet<Control> controls = EnumSet.noneOf(Control.class);
        if (BydFeatureIds.declares("Adas.ADAS_SLW_FUNC_SWITCH_STATE", BydFeatureIds.ADAS_SLW_FUNC_SWITCH_STATE)
                && BydFeatureIds.declares("Adas.ADAS_SLW_FUNC_SWITCH_STATE_SET", BydFeatureIds.ADAS_SLW_FUNC_SWITCH_STATE_SET)) {
            controls.add(Control.SLW);
        }
        if (BydFeatureIds.SETTING_CPD_CONFIG > 0
                && BydFeatureIds.declares("Setting.SETTING_CPD_SWITCH_STATUS", BydFeatureIds.SETTING_CPD_SWITCH_STATUS)
                && BydFeatureIds.declares("Setting.SETTING_CPD_SWITCH_STATUS_SET", BydFeatureIds.SETTING_CPD_SWITCH_STATUS_SET)) {
            controls.add(Control.CPD);
        }
        try {
            Class<?> adas = Class.forName("android.hardware.bydauto.adas.BYDAutoADASDevice");
            adas.getMethod("getLKSMode");
            adas.getMethod("setLKSMode", int.class);
            controls.add(Control.LDA);
        } catch (ReflectiveOperationException | LinkageError | SecurityException absent) {
            // The other controls use feature IDs, independent of lane mode.
        }
        return controls;
    }

    private static class LegacySdk {
        static final EnumSet<Control> CONTROLS = legacyControls();
    }

    /** Wait for live equipment data at ignition, but never offer an unconfirmed CPD switch. */
    public static EnumSet<Control> supported(JSONObject vehicle) {
        EnumSet<Control> controls = candidates(vehicle);
        return filterEquipment(controls, !controls.contains(Control.CPD)
                || BydDataCollector.getInstance().hasChildPresenceDetection());
    }

    public static EnumSet<Control> supported(JSONObject vehicle, boolean cpdEquipped) {
        return filterEquipment(candidates(vehicle), cpdEquipped);
    }

    static EnumSet<Control> filterEquipment(EnumSet<Control> controls, boolean cpdEquipped) {
        if (!cpdEquipped) controls.remove(Control.CPD);
        return controls;
    }

    private static EnumSet<Control> candidates(JSONObject vehicle) {
        boolean di5 = DiLink5Platform.isSelected();
        return supported(vehicle, di5, D50fDmsOffApplier.available(),
                di5 ? EnumSet.of(Control.SLW) : LegacySdk.CONTROLS);
    }

    static EnumSet<Control> supported(JSONObject vehicle, boolean di5, boolean d50f,
            EnumSet<Control> sdk) {
        if (d50f || DiLink5AssistOffGate.modelConfirmedForProfile(
                di5, vehicle.optString("modelId"), vehicle.optString("modelSource"))) {
            return EnumSet.noneOf(Control.class);
        }
        EnumSet<Control> result = EnumSet.copyOf(sdk);
        // The SDK shares tables across models. A declared setter alone does not establish its encoding.
        String model = vehicle.optString("modelId");
        String source = VehicleModelSelection.normalizeSource(vehicle.optString("modelSource"), model);
        if (di5 || !VehicleModelSelection.SOURCE_USER.equals(source) || !"seal-u-dmi".equals(model)) {
            result.retainAll(EnumSet.of(Control.SLW));
        } else {
            result.retainAll(EnumSet.of(Control.SLW, Control.LDA, Control.CPD));
        }
        return result;
    }

    static boolean optedIn(JSONObject vehicle, Control control) {
        return Boolean.TRUE.equals(vehicle.opt(key(control)));
    }

    private static boolean stillEnabled(Control control) {
        JSONObject vehicle = UnifiedConfigManager.getVehicle();
        return optedIn(vehicle, control) && candidates(vehicle).contains(control);
    }

    /** Repeated ON reports and startup reconciliation are the same ignition. */
    public synchronized void onPowerOn(Context context, BydDataCollector collector) {
        if (context == null || evaluated || !collector.isAccOn() || !collector.isInitialized()) return;
        // A Service Mode pause changes nothing on the car by itself. Asked before this ignition is claimed.
        if (ServiceVisit.isHiddenInConfig()
                || ServiceModeFeatureGate.isPausedInConfig("vehicle_assistance")) return;
        evaluated = true;
        try {
            // Claim before reading preferences. Enabling a switch mid-drive must wait for the next ACC edge.
            if (!claim(marker(context), AdbRecoveryLease.currentBootId())) return;
            JSONObject vehicle = UnifiedConfigManager.getVehicle();
            EnumSet<Control> pending = EnumSet.noneOf(Control.class);
            for (Control control : ORDER) {
                if (optedIn(vehicle, control)) pending.add(control);
            }
            if (pending.isEmpty()) return;
            boolean di5 = DiLink5Platform.isSelected();
            pending.retainAll(candidates(vehicle));
            if (pending.isEmpty()) return;
            worker = new Thread(() -> run(context, collector, di5, pending), "ParkedAssistOff");
            worker.setDaemon(true);
            worker.start();
        } catch (IOException | RuntimeException | LinkageError failure) {
            logger.warn("Startup assistance skipped: " + failure);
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
                && (di5 || (AccMonitor.isAccStateAuthoritative() && AccMonitor.isAccOn()))
                && !ServiceVisit.isHiddenInConfig()
                && !ServiceModeFeatureGate.isPausedInConfig("vehicle_assistance");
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
    enum State { ON, OFF, DELAY, UNKNOWN }

    static Decision decide(DiLink5AssistOffStationaryReader.Reading reading) {
        if (reading.speedKmh > 0 || (isKnownGear(reading.gearMode) && reading.gearMode != GEAR_PARK)) {
            return Decision.STOP;
        }
        if (reading.gearMode != GEAR_PARK || reading.speedKmh != 0) return Decision.WAIT;
        return Decision.SEND;
    }

    static State state(Control control, int value) {
        switch (control) {
            case LDA:
                // A zero before a live nonzero mode can be an unpopulated SDK response.
                if (value == 0) return State.UNKNOWN;
                return value >= 1 && value <= 3 ? State.ON : State.UNKNOWN;
            case CPD:
                if (value == 3) return State.DELAY;
                if (value == 2) return State.OFF;
                return value == 1 ? State.ON : State.UNKNOWN;
            default: return State.UNKNOWN;
        }
    }

    private static State read(Control control, Context context, BydDataCollector collector, boolean di5) {
        switch (control) {
            case SLW:
                Boolean slw = di5 ? DiLink5AssistOffApplier.readParkedSlw(context, collector)
                        : collector.readSpeedLimitWarningNow();
                return slw == null ? State.UNKNOWN : slw ? State.ON : State.OFF;
            case LDA: return state(control, collector.getLaneAssistMode());
            case CPD: return collector.hasChildPresenceDetection()
                    ? state(control, collector.readChildPresenceDetectionNow()) : State.UNKNOWN;
            default: return State.UNKNOWN;
        }
    }

    private static boolean requestOff(Control control, BydDataCollector collector) {
        switch (control) {
            case SLW: return collector.setSpeedLimitWarning(false, false);
            case LDA: return collector.setLaneAssistMode(0);
            case CPD: return collector.setChildPresenceDetection(2);
            default: throw new IllegalArgumentException(control.key());
        }
    }

    private void run(Context context, BydDataCollector collector, boolean di5, EnumSet<Control> pending) {
        try {
            long deadline = SystemClock.elapsedRealtime() + READINESS_DEADLINE_MS;
            while (current(collector, di5) && !pending.isEmpty()) {
                for (Control control : ORDER) {
                    if (!pending.contains(control)) continue;
                    if (!current(collector, di5)) return;
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        logger.info("Startup assistance timed out waiting for " + pending);
                        return;
                    }
                    if (!stillEnabled(control)) {
                        pending.remove(control);
                        continue;
                    }
                    State state = read(control, context, collector, di5);
                    if (state == State.ON && !stillEnabled(control)) {
                        pending.remove(control);
                        continue;
                    }
                    if (state == State.ON && control == Control.CPD && !collector.hasChildPresenceDetection()) {
                        state = State.UNKNOWN;
                    }
                    Decision parked = decide(motion(context, collector, di5));
                    if (parked == Decision.STOP) return;
                    // OFF can be stale during power-up. Delayed CPD is a distinct user choice.
                    if (state == State.DELAY) {
                        pending.remove(control);
                        continue;
                    }
                    if (parked == Decision.WAIT || state != State.ON) continue;
                    if (!current(collector, di5) || SystemClock.elapsedRealtime() >= deadline) return;
                    pending.remove(control);
                    if (!requestOff(control, collector)) {
                        logger.warn(control + " startup request rejected");
                        continue;
                    }
                    long until = Math.min(deadline, SystemClock.elapsedRealtime() + VERIFY_WINDOW_MS);
                    boolean confirmed = false;
                    while (!confirmed && SystemClock.elapsedRealtime() < until) {
                        Thread.sleep(VERIFY_POLL_MS);
                        if (!current(collector, di5)) return;
                        if (SystemClock.elapsedRealtime() >= until) break;
                        Decision check = decide(motion(context, collector, di5));
                        if (check == Decision.STOP) return;
                        if (check == Decision.WAIT) continue;
                        // LDA reached this point only after a live active mode and an accepted write.
                        confirmed = control == Control.LDA ? collector.getLaneAssistMode() == 0
                                : read(control, context, collector, di5) == State.OFF;
                    }
                    if (confirmed) logger.info(control + " verified off");
                    else logger.warn(control + " off not confirmed");
                }
                if (!pending.isEmpty()) Thread.sleep(READINESS_POLL_MS);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | LinkageError failure) {
            logger.warn("Startup assistance aborted: " + failure);
        }
    }
}
