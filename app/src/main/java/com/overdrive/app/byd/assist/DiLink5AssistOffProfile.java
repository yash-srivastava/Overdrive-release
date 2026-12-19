package com.overdrive.app.byd.assist;

import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;

import org.json.JSONObject;

/**
 * Immutable snapshot of the per-control opt-ins of the DiLink 5 assist-off profile.
 *
 * <p>Persisted as flat booleans in the unified {@code vehicle} section next to
 * {@code modelId}/{@code modelSource} ({@code assistOffCpd}, {@code assistOffLda},
 * {@code assistOffElka}, {@code assistOffDms}, {@code assistOffSlw}, {@code assistOffChime}), all
 * default {@code false}, plus the DMS choice {@link #KEY_DMS_MODE}.
 * Pure Java: the applier, the API handlers and the JVM tests share this one reader.
 */
public final class DiLink5AssistOffProfile {

    /** Flat {@code vehicle}-section keys, one per control, seeded {@code false} by the config. */
    public static final String KEY_CPD = Control.CPD.configKey();
    public static final String KEY_LDA = Control.LDA.configKey();
    public static final String KEY_ELKA = Control.ELKA.configKey();
    public static final String KEY_DMS = Control.DMS.configKey();
    public static final String KEY_SLW = Control.SLW.configKey();
    public static final String KEY_CHIME = Control.CHIME.configKey();
    /**
     * Owner opt-in, default {@code false}: apply the selected controls as soon as the car is ready
     * even when it is already moving. Not a control and not counted by {@link #anyEnabled()}.
     */
    public static final String KEY_WHILE_DRIVING = "assistOffWhileDriving";
    /** JSON / UI key of {@link #KEY_WHILE_DRIVING} inside the {@code assistOff} object. */
    public static final String JSON_WHILE_DRIVING = "whileDriving";
    /** What the DMS control turns off: {@link #DMS_ALL} (default) or {@link #DMS_DISTRACTION}. */
    public static final String KEY_DMS_MODE = "assistOffDmsMode";
    /** JSON / UI key of {@link #KEY_DMS_MODE} inside the {@code assistOff} object. */
    public static final String JSON_DMS_MODE = "dmsMode";
    public static final String DMS_ALL = "all";
    /** Distraction alerts only: monitoring and fatigue stay on, attention off. */
    public static final String DMS_DISTRACTION = "distraction";

    private static final DiLink5AssistOffProfile DISABLED =
            new DiLink5AssistOffProfile(false, false, false, false, false);

    /** Every control off — the default and the value for a missing section. */
    public static DiLink5AssistOffProfile disabled() {
        return DISABLED;
    }

    public final boolean cpd;
    public final boolean lda;
    public final boolean elka;
    public final boolean dms;
    public final boolean slw;
    public final boolean chime;
    /** The DMS choice is {@link #DMS_DISTRACTION} rather than all off. */
    public final boolean dmsDistractionOnly;

    public DiLink5AssistOffProfile(boolean cpd, boolean lda, boolean elka, boolean dms) {
        this(cpd, lda, elka, dms, false);
    }

    public DiLink5AssistOffProfile(
            boolean cpd, boolean lda, boolean elka, boolean dms, boolean slw) {
        this(cpd, lda, elka, dms, slw, false, false);
    }

    public DiLink5AssistOffProfile(boolean cpd, boolean lda, boolean elka, boolean dms,
            boolean slw, boolean chime, boolean dmsDistractionOnly) {
        this.cpd = cpd;
        this.lda = lda;
        this.elka = elka;
        this.dms = dms;
        this.slw = slw;
        this.chime = chime;
        this.dmsDistractionOnly = dmsDistractionOnly;
    }

    /** Reads the flat opt-in keys from a {@code vehicle} section; anything missing is off. */
    public static DiLink5AssistOffProfile fromVehicle(JSONObject vehicle) {
        if (vehicle == null) return DISABLED;
        return new DiLink5AssistOffProfile(
                vehicle.optBoolean(keyFor(Control.CPD), false),
                vehicle.optBoolean(keyFor(Control.LDA), false),
                vehicle.optBoolean(keyFor(Control.ELKA), false),
                vehicle.optBoolean(keyFor(Control.DMS), false),
                vehicle.optBoolean(keyFor(Control.SLW), false),
                vehicle.optBoolean(keyFor(Control.CHIME), false),
                DMS_DISTRACTION.equals(dmsModeFromVehicle(vehicle)));
    }

    /** The while-driving opt-in from a {@code vehicle} section; missing or non-boolean is off. */
    public static boolean whileDrivingFromVehicle(JSONObject vehicle) {
        return vehicle != null && vehicle.optBoolean(KEY_WHILE_DRIVING, false);
    }

    /** The DMS choice from a {@code vehicle} section; anything but {@link #DMS_DISTRACTION} is all. */
    public static String dmsModeFromVehicle(JSONObject vehicle) {
        return vehicle != null && DMS_DISTRACTION.equals(vehicle.opt(KEY_DMS_MODE))
                ? DMS_DISTRACTION : DMS_ALL;
    }

    /** Whether {@code value} is a DMS choice the API may store. */
    public static boolean isDmsMode(Object value) {
        return DMS_ALL.equals(value) || DMS_DISTRACTION.equals(value);
    }

    /** The flat {@code vehicle}-section key that persists one control's opt-in. */
    public static String keyFor(Control control) {
        return control == null ? null : control.configKey();
    }

    public boolean isEnabled(Control control) {
        if (control == null) return false;
        switch (control) {
            case CPD: return cpd;
            case LDA: return lda;
            case ELKA: return elka;
            case DMS: return dms;
            case SLW: return slw;
            case CHIME: return chime;
            default: return false;
        }
    }

    public boolean anyEnabled() {
        return cpd || lda || elka || dms || slw || chime;
    }

    /** {@code {cpd, lda, elka, dms, slw, chime}} keyed by {@link Control#key()}. */
    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        try {
            for (Control c : Control.values()) {
                json.put(c.key(), isEnabled(c));
            }
        } catch (Throwable ignored) {
            // Booleans under fixed keys cannot fail to serialize.
        }
        return json;
    }

    @Override
    public String toString() {
        return toJson().toString();
    }
}
