package com.overdrive.app.byd;

import org.json.JSONObject;

import java.util.function.IntSupplier;
import java.util.function.IntUnaryOperator;
import java.util.function.ToIntFunction;

/**
 * Turns the car's own readback of its driver-assist switches into the values the MQTT controls use.
 * A state that cannot be read, or that the car has greyed out, is left out so nothing false is published.
 */
final class ControlStates {

    static final int UNKNOWN = -1;

    private static final int SETTLE_READS = 20;

    private ControlStates() {}

    /**
     * Reads a state after a write until it is {@code wanted}, for up to {@value #SETTLE_READS} reads.
     *
     * @param pause waits before each read; false when interrupted
     * @return the last reading, or {@link #UNKNOWN} when the car doesn't say or the wait was cut short
     */
    static int settle(int wanted, IntSupplier read, java.util.function.BooleanSupplier pause) {
        int now = UNKNOWN;
        for (int i = 0; i < SETTLE_READS; i++) {
            if (!pause.getAsBoolean()) return UNKNOWN;
            now = read.getAsInt();
            if (now == wanted || now == UNKNOWN) break;
        }
        return now;
    }

    /** Whether a write may be reported as done: only a car that still reports something else says no. */
    static boolean took(int wanted, int reading) {
        return reading == wanted || reading == UNKNOWN;
    }

    /** 0 off, 1 on. */
    static int onOff(int raw) {
        return raw == 0 || raw == 1 ? raw : UNKNOWN;
    }

    /** 0 off, 1 or 2 on; 3 is greyed out by the car. */
    static int warningOnOff(int raw) {
        return raw == 0 ? 0 : raw == 1 || raw == 2 ? 1 : UNKNOWN;
    }

    /** ESP reads inverted: 0 on, 1 off. */
    static int espOnOff(int raw) {
        return raw == 0 ? 1 : raw == 1 ? 0 : UNKNOWN;
    }

    /** iTAC reads 0 when it is on, although it is switched with 1 on and 2 off. */
    static int itacOnOff(int raw) {
        return raw == 0 ? 1 : raw == 1 || raw == 2 ? 0 : UNKNOWN;
    }

    /** Closing the windows in rain: 1 on, 2 off; 0 is not available. */
    static int rainOnOff(int raw) {
        return raw == 1 ? 1 : raw == 2 ? 0 : UNKNOWN;
    }

    /** 2 comfort, 0 and 1 the firmer ones; 3 is not available. */
    static String brakeFeel(int raw) {
        return raw == 2 ? "comfort" : raw == 0 || raw == 1 ? "sport" : null;
    }

    static int inRange(int raw, int min, int max) {
        return raw >= min && raw <= max ? raw : UNKNOWN;
    }

    /** The select's word for an app-level index; an index past the last word reads as the last one. */
    static String option(int index, String... words) {
        return index < 0 ? null : words[Math.min(index, words.length - 1)];
    }

    /**
     * @param feature reads an ADAS feature id
     * @param getter  calls a no-argument ADAS getter
     */
    static void putAdas(JSONObject out, IntUnaryOperator feature, ToIntFunction<String> getter) {
        put(out, "adas_aeb", onOff(getter.applyAsInt("getAEBState")));
        put(out, "adas_tsr", onOff(getter.applyAsInt("getSLAState")));
        put(out, "adas_bsd", warningOnOff(getter.applyAsInt("getBSDState")));
        put(out, "esp_state", espOnOff(getter.applyAsInt("getESPState")));
        put(out, "adas_islc", onOff(feature.applyAsInt(BydFeatureIds.ADAS_ISLC_SWITCH_STATUS)));
        put(out, "adas_rcta", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_RTCA_SWITCH_STATE)));
        put(out, "adas_rctb", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_RTCB_SWITCH_STATE)));
        put(out, "adas_fcta", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_FCTA_SWITCH_STATUS)));
        put(out, "adas_fctb", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_FCTB_SWITCH_STATUS)));
        put(out, "adas_tla", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_TLA_SWITCH_STATUS)));
        put(out, "adas_dow", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_DOW_SWITCH_STATE)));
        put(out, "adas_rcw", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_RCW_SWITCH_STATE)));
        put(out, "adas_elka", warningOnOff(feature.applyAsInt(BydFeatureIds.ADAS_ELKA_SWITCH_STATE)));
        put(out, "adas_fcw", inRange(feature.applyAsInt(BydFeatureIds.ADAS_FCW_LEVEL_STATUS), 0, 3));
    }

    /** Adds everything in {@code from} (null = nothing read yet) to {@code out}. */
    static void copy(JSONObject from, JSONObject out) {
        if (from == null) return;
        java.util.Iterator<String> keys = from.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            put(out, key, from.opt(key));
        }
    }

    static void put(JSONObject out, String key, int value) {
        if (value != UNKNOWN) put(out, key, Integer.valueOf(value));
    }

    static void put(JSONObject out, String key, Object value) {
        if (value == null) return;
        try {
            out.put(key, value);
        } catch (org.json.JSONException ignored) {
            // a non-null key with an Integer or String value cannot throw
        }
    }
}
