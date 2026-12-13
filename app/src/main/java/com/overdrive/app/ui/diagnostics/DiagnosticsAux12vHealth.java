package com.overdrive.app.ui.diagnostics;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.monitor.BatteryMonitor;
import com.overdrive.app.monitor.BatteryPowerData;

/**
 * Maps canonical 12V readings into Diagnostics HEALTH tile state.
 * Uses the same voltage source and thresholds as {@link BatteryPowerData} /
 * {@link BatteryMonitor} (web status bar and performance page).
 */
public final class DiagnosticsAux12vHealth {

    public enum DotKind {
        NEUTRAL,
        ONLINE,
        WARNING,
        CRITICAL
    }

    public static final class State {
        /** {@code null} when no fresh voltage — UI shows the em-dash placeholder. */
        public final Double voltageVolts;
        public final DotKind dotKind;
        /** Subtitle when the pack is in a confirmed low-voltage state. */
        public final boolean showLowWarning;

        State(Double voltageVolts, DotKind dotKind, boolean showLowWarning) {
            this.voltageVolts = voltageVolts;
            this.dotKind = dotKind;
            this.showLowWarning = showLowWarning;
        }
    }

    private DiagnosticsAux12vHealth() {}

    public static State compute(BydVehicleData data, long nowMs) {
        if (data == null) {
            return new State(null, DotKind.NEUTRAL, false);
        }
        return compute(
                data.voltage12v,
                data.voltage12vAtMs,
                data.battery12vLevel,
                nowMs);
    }

    static State compute(
            double voltage12v,
            long voltage12vAtMs,
            int battery12vLevel,
            long nowMs) {
        BatteryPowerData power = null;
        boolean voltageFresh = BatteryMonitor.isVoltageFresh(
                voltage12v, voltage12vAtMs, nowMs);
        if (voltageFresh) {
            BatteryPowerData candidate = new BatteryPowerData(voltage12v);
            if (candidate.isValidRange()) {
                power = candidate;
            }
        }

        boolean levelLow = battery12vLevel == 0;
        boolean levelLowUnconfirmed = levelLow
                && power != null
                && !power.isWarning
                && voltage12v >= BatteryPowerData.WARNING_THRESHOLD_VOLTS;
        boolean effectiveLevelLow = levelLow && !levelLowUnconfirmed;

        boolean lowWarning = (power != null && power.isWarning) || effectiveLevelLow;
        boolean critical = power != null && power.isCritical;

        DotKind dot;
        if (critical) {
            dot = DotKind.CRITICAL;
        } else if (lowWarning) {
            dot = DotKind.WARNING;
        } else if (power != null) {
            dot = DotKind.ONLINE;
        } else if (effectiveLevelLow) {
            dot = DotKind.WARNING;
        } else {
            dot = DotKind.NEUTRAL;
        }

        Double displayVolts = power != null ? power.voltageVolts : null;
        return new State(displayVolts, dot, lowWarning);
    }
}