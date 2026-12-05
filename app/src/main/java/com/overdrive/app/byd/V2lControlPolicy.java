package com.overdrive.app.byd;

import org.json.JSONObject;

/**
 * Pure rules for V2L (vehicle to load) start, stop and state, kept free of Android so they can be
 * unit tested. Values were confirmed on a BYD Shark 6 (DiLink 5): {@code CHARGING_VTOL_SET} 1
 * starts and 2 stops; {@code CHARGING_VTOL_STATE} and both {@code getDischargeToggle()} read
 * 0 off, 1 starting, 2 running, 3 stopping; the V2L adapter reads gun state 4 on DiLink 5 (5 on
 * the legacy scale).
 */
public final class V2lControlPolicy {

    /** Unlisted in DrivingSafetyGuard, so the parked check for V2L can never be switched off. */
    public static final String GUARD_KEY = "v2lControl";

    public static final String VTOL_SET = "CHARGING_VTOL_SET";
    public static final String VTOL_STATE = "CHARGING_VTOL_STATE";
    public static final String REMAINING_HOUR = "CHARGING_VTOL_REMAINING_HOUR";
    public static final String REMAINING_MINUTE = "CHARGING_VTOL_REMAINING_MINUTE";

    public static final int START_VALUE = 1;
    public static final int STOP_VALUE = 2;

    public static final int OFF = 0;
    public static final int STARTING = 1;
    public static final int RUNNING = 2;
    public static final int STOPPING = 3;
    public static final int UNKNOWN = -1;

    /** Legacy gun state of the V2L adapter. */
    public static final int GUN_STATE_V2L = 5;

    public static final String REFUSED_NOT_PARKED = "not_parked";
    public static final String REFUSED_NO_ADAPTER = "adapter_not_connected";

    private V2lControlPolicy() {}

    /** Reference car ids, used only when the runtime feature table does not name the feature. */
    public static int fallbackFeatureId(String name) {
        switch (name) {
            case VTOL_SET: return 0x2EA0000B;
            case VTOL_STATE: return 0x46C00038;
            case REMAINING_HOUR: return 0x46100013;
            case REMAINING_MINUTE: return 0x4610001A;
            default: throw new IllegalArgumentException("unknown V2L feature " + name);
        }
    }

    /**
     * Raw {@code getChargingGunState()} on the legacy scale (1 none ... 5 V2L adapter), or
     * {@link #UNKNOWN}. DiLink 5 counts from 0, so its 4 is the adapter; its 0 only counts when
     * the charging adapter was bound, because an unbound adapter also reads 0.
     */
    public static int legacyGunState(Integer raw, boolean diLink5, boolean zeroTrusted) {
        if (raw == null) return UNKNOWN;
        if (diLink5) {
            if (raw == 0) return zeroTrusted ? 1 : UNKNOWN;
            return raw >= 1 && raw <= 4 ? raw + 1 : UNKNOWN;
        }
        return raw >= 1 && raw <= 5 ? raw : UNKNOWN;
    }

    /**
     * The V2L state from up to three readings (feature, device toggle, adapter toggle). Any
     * reading of 1 to 3 wins; 0 counts only when trusted, since an unbound reader also gives 0.
     */
    public static int state(Integer feature, Integer device, Integer adapter, boolean zeroTrusted) {
        Integer[] readings = {feature, device, adapter};
        for (Integer reading : readings) {
            if (reading != null && reading >= STARTING && reading <= STOPPING) return reading;
        }
        if (zeroTrusted) {
            for (Integer reading : readings) {
                if (reading != null && reading == OFF) return OFF;
            }
        }
        return UNKNOWN;
    }

    /** The state as the API names it. */
    public static String stateName(int state) {
        switch (state) {
            case OFF: return "off";
            case STARTING: return "starting";
            case RUNNING: return "running";
            case STOPPING: return "stopping";
            default: return "unknown";
        }
    }

    /**
     * Minutes left on the car's own V2L timer: {@code getDischargeTime()} in milliseconds when it
     * reads above 0, else the hour and minute features. Null when neither reads.
     */
    public static Integer remainingMinutes(Number dischargeTimeMs, Integer hour, Integer minute) {
        if (dischargeTimeMs != null) {
            long millis = dischargeTimeMs.longValue();
            if (millis > 0L && millis <= 24L * 3_600_000L) return (int) (millis / 60_000L);
        }
        if (hour != null && minute != null && hour >= 0 && hour <= 24
                && minute >= 0 && minute <= 59) {
            int minutes = hour * 60 + minute;
            if (minutes > 0) return minutes;
        }
        return null;
    }

    /** True for {"action":"start"}, false for "stop", null for anything else. */
    public static Boolean parseStart(JSONObject body) {
        if (body == null || body.length() != 1) return null;
        Object action = body.opt("action");
        if ("start".equals(action)) return Boolean.TRUE;
        if ("stop".equals(action)) return Boolean.FALSE;
        return null;
    }

    /**
     * Why the write must not be sent, or null when it may go. Every write needs the car confirmed
     * parked; a start also needs the V2L adapter plugged in, as the car would ignore it.
     */
    public static String refusal(boolean start, String movementBlockReason, int legacyGunState) {
        if (movementBlockReason != null) return REFUSED_NOT_PARKED;
        if (start && legacyGunState != GUN_STATE_V2L) return REFUSED_NO_ADAPTER;
        return null;
    }
}
