package com.overdrive.app.ui.diagnostics;

import com.overdrive.app.monitor.BatteryPowerData;

import org.json.JSONObject;

/**
 * Maps daemon-published 12V readings into Diagnostics HEALTH tile state.
 * Uses the same voltage source and thresholds as {@link BatteryPowerData} /
 * the web sidebar ({@code GET /status} {@code battery} block).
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

    /**
     * Parses the {@code battery} object from {@code GET /status} — same fields
     * the web sidebar uses ({@code voltage}, {@code available}, {@code isStale}, {@code level}).
     */
    public static State computeFromStatusBattery(JSONObject battery) {
        if (battery == null) {
            return new State(null, DotKind.NEUTRAL, false);
        }
        final boolean available = battery.optBoolean("available", false);
        final boolean isStale = battery.optBoolean("isStale", true);
        final double voltage = battery.isNull("voltage")
                ? Double.NaN
                : battery.optDouble("voltage", Double.NaN);
        final String level = battery.optString("level", "UNKNOWN");
        final boolean voltageFresh = available
                && !isStale
                && Double.isFinite(voltage)
                && voltage > 0.0;
        final boolean levelLow = voltageFresh && "LOW".equals(level);
        return compute(voltageFresh, voltage, levelLow);
    }

    static State compute(boolean voltageFresh, double voltageVolts, boolean levelLow) {
        BatteryPowerData power = null;
        if (voltageFresh) {
            BatteryPowerData candidate = new BatteryPowerData(voltageVolts);
            if (candidate.isValidRange()) {
                power = candidate;
            }
        }

        boolean levelLowUnconfirmed = levelLow
                && power != null
                && !power.isWarning
                && voltageVolts >= BatteryPowerData.WARNING_THRESHOLD_VOLTS;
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