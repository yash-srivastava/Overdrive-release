package com.overdrive.app.byd.assist;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.BydFeatureIds;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.AccMonitor;

import org.json.JSONObject;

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
        if (BydFeatureIds.declares("Setting.SETTING_CPD_SWITCH_STATUS", BydFeatureIds.SETTING_CPD_SWITCH_STATUS)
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

    public static EnumSet<Control> supported(JSONObject vehicle) {
        boolean di5 = DiLink5Platform.isSelected();
        return supported(vehicle, di5, D50fDmsOffApplier.available(),
                di5 ? EnumSet.of(Control.SLW) : LegacySdk.CONTROLS);
    }

    static EnumSet<Control> supported(JSONObject vehicle, boolean di5, boolean d50f,
            EnumSet<Control> sdk) {
        if (DiLink5AssistOffGate.modelConfirmedForProfile(
                di5, vehicle.optString("modelId"), vehicle.optString("modelSource"))) {
            return EnumSet.noneOf(Control.class);
        }
        EnumSet<Control> result = EnumSet.copyOf(sdk);
        // A Seal U reports ELKA 1 while the OEM screen shows ON. The IDs alone cannot
        // establish the switch encoding. Keep unverified controls out even after a restore.
        result.retainAll(EnumSet.of(Control.SLW, Control.LDA, Control.CPD));
        if (di5) result.retainAll(EnumSet.of(Control.SLW));
        if (d50f) result.remove(Control.SLW);
        return result;
    }

    static boolean optedIn(JSONObject vehicle, Control control) {
        return Boolean.TRUE.equals(vehicle.opt(key(control)));
    }

    private static boolean stillEnabled(Control control) {
        JSONObject vehicle = UnifiedConfigManager.getVehicle();
        return optedIn(vehicle, control) && supported(vehicle).contains(control);
    }

    /** Repeated ON reports and startup reconciliation are the same ignition. */
    public synchronized void onPowerOn(Context context, BydDataCollector collector) {
        if (context == null || evaluated) return;
        evaluated = true;
        try {
            JSONObject vehicle = UnifiedConfigManager.getVehicle();
            EnumSet<Control> pending = EnumSet.noneOf(Control.class);
            for (Control control : ORDER) {
                if (optedIn(vehicle, control)) pending.add(control);
            }
            if (pending.isEmpty()) return;
            boolean di5 = DiLink5Platform.isSelected();
            pending.retainAll(supported(vehicle));
            if (pending.isEmpty()) return;
            worker = new Thread(() -> run(context, collector, di5, pending), "ParkedAssistOff");
            worker.setDaemon(true);
            worker.start();
        } catch (RuntimeException failure) {
            logger.warn("Startup assistance skipped: " + failure);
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
                if (value == 0) return State.OFF;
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
            case CPD: return state(control, collector.readChildPresenceDetectionNow());
            default: return State.UNKNOWN;
        }
    }

    private static void requestOff(Control control, BydDataCollector collector) {
        switch (control) {
            case SLW: collector.setSpeedLimitWarning(false, false); break;
            case LDA: collector.setLaneAssistMode(0); break;
            case CPD: collector.setChildPresenceDetection(2); break;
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
                    Decision parked = decide(motion(context, collector, di5));
                    if (parked == Decision.STOP) return;
                    if (state == State.OFF || state == State.DELAY) {
                        pending.remove(control);
                        continue;
                    }
                    if (parked == Decision.WAIT || state != State.ON) continue;
                    pending.remove(control);
                    if (!stillEnabled(control)) continue;
                    if (!current(collector, di5) || SystemClock.elapsedRealtime() >= deadline) return;
                    requestOff(control, collector);
                    long until = SystemClock.elapsedRealtime() + VERIFY_WINDOW_MS;
                    boolean confirmed;
                    do {
                        Thread.sleep(VERIFY_POLL_MS);
                        if (!current(collector, di5)
                                || decide(motion(context, collector, di5)) != Decision.SEND) return;
                        confirmed = read(control, context, collector, di5) == State.OFF;
                    } while (!confirmed && SystemClock.elapsedRealtime() < until);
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
