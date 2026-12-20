package com.overdrive.app.byd.assist;

import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;

import java.util.function.Supplier;

/**
 * Per-control write/readback specification of the DiLink 5 assist-off profile.
 *
 * <p>Routes are the SDK method names on {@code android.hardware.bydauto.dipilot.BYDAutoDiPilotDevice},
 * invoked by name through {@code BydDeviceHelper} — never raw Binder transaction codes. The codes
 * recorded during on-car validation are kept here as a cross-check only:
 * <pre>
 *   setCpdStatus                     tx 185   getCpdStatus                       tx 187
 *   setLaneAssistType                tx 12    getLaneAssistType                  tx 11
 *   setEmergencyLaneAssistanceState  tx 35    getEmergencyLaneAssistance32FState tx 79
 * </pre>
 * Value conventions (one car, one firmware). The readback proves "off", not "unchanged": every
 * write is readback-checked, but the write itself still executes, so on an untested trim a wrong
 * value can move the mode to a different non-off value and be reported {@code failed}:
 * <ul>
 *   <li>CPD: getter 1 = on, 3 = on (Delay), 2 = off, 0 = adapter not connected yet; write 2 = off.</li>
 *   <li>LDA/LKA mode: write 1 = off; getter reads 0 when off (3 = warning + prevent).</li>
 *   <li>ELKA: write 1 = off; car-tested reads 1 or 2 on, 0 off, 3 not fitted, on the {@code 32F}
 *       or the {@code 2F0} bus ({@link #combineElkaRead}).</li>
 *   <li>SLW (ISLA): write 1 = off; per-frame getters ({@code 2B4}/{@code 2D5}) read 0 when off,
 *       1 when on ({@link #combineSlwRead}). A 1 on either frame is on; off needs an exact 0 on
 *       the frame the car sends. The Sealion 7's 2B4 also reads 2, which has no defined meaning.</li>
 *   <li>Speed-limit change chime: car-tested write 1 = off (2 = on); getter reads 0 on, 1 off.</li>
 *   <li>DMS: no DiPilot getter/setter tracks the real switch; it goes through the raw-Parcel
 *       settings client, read back through its callback ({@link DiLink5DmsSettingsClient}).</li>
 * </ul>
 * The lane and SLW getters are ambiguous right after power-on: 0 means both "off" and "car service
 * not connected". A 0 is therefore trusted only once readiness (CPD getter 1 or 2, on the Sealion 7
 * profile also 3) was observed in the same ignition cycle. CPD's own 0 is never an off state.
 */
public final class DiLink5AssistOffControls {

    /** Same sentinel as {@code BydVehicleData.UNAVAILABLE}; kept local so this class stays pure. */
    public static final int READ_UNAVAILABLE = Integer.MIN_VALUE;

    /** Readback-driven route of one control. DMS has none (settings Binder client). */
    public static final class Spec {
        public final Control control;
        public final String setter;
        public final String getter;
        /** Optional second getter: ELKA's 2F0 bus or SLW's 2D5 frame. */
        public final String fallbackGetter;
        /** The value the setter takes to switch the feature off. */
        public final int offWriteValue;
        /** The getter value that means "off" (subject to {@link #zeroIsTrustworthy}). */
        public final int offReadback;

        Spec(Control control, String setter, String getter, int offWriteValue, int offReadback) {
            this(control, setter, getter, null, offWriteValue, offReadback);
        }

        Spec(Control control, String setter, String getter, String fallbackGetter,
                int offWriteValue, int offReadback) {
            this.control = control;
            this.setter = setter;
            this.getter = getter;
            this.fallbackGetter = fallbackGetter;
            this.offWriteValue = offWriteValue;
            this.offReadback = offReadback;
        }
    }

    public static final Spec CPD =
            new Spec(Control.CPD, "setCpdStatus", "getCpdStatus", 2, 2);
    public static final Spec LDA =
            new Spec(Control.LDA, "setLaneAssistType", "getLaneAssistType", 1, 0);
    public static final Spec ELKA = new Spec(Control.ELKA,
            "setEmergencyLaneAssistanceState", "getEmergencyLaneAssistance32FState",
            "getEmergencyLaneAssistance2F0State", 1, 0);
    public static final Spec SLW = new Spec(Control.SLW,
            "setIntelligentSpeedLimitAlertState",
            "getIntelligentSpeedLimitAlert2B4State",
            "getIntelligentSpeedLimitAlert2D5State",
            1, 0);
    public static final Spec CHIME = new Spec(Control.CHIME,
            "setTSRLitSpdChgSwitchState", "getTSRLitSpdChgSwitchState", 1, 1);

    private DiLink5AssistOffControls() {}

    /** The DiPilot route for a control, or {@code null} when it has none (DMS). */
    public static Spec spec(Control control) {
        if (control == null) return null;
        switch (control) {
            case CPD: return CPD;
            case LDA: return LDA;
            case ELKA: return ELKA;
            case SLW: return SLW;
            case CHIME: return CHIME;
            default: return null;
        }
    }

    /** A clean ON read of SLW (combined) or the chime, never a failed or unknown one. */
    public static boolean isOn(Control control, int read) {
        return control == Control.SLW ? read == 1 : control == Control.CHIME && read == 0;
    }

    /**
     * Combines two binary (0=off, 1=on) per-frame getters fail-closed: an ON (1) on either frame
     * always wins, OFF (0) requires at least one 0 and no 1, and anything else is unavailable.
     */
    public static int combineBinaryRead(int primary, int fallback) {
        if (primary == 1 || fallback == 1) return 1;
        if (primary == 0 || fallback == 0) return 0;
        return READ_UNAVAILABLE;
    }

    /**
     * DI5 SLW (ISLA). On (1) when EITHER frame reads 1. Off (0) needs an exact 0 on the frame the
     * car sends: 2D5 when it has message index 141 (CAN 0x2D5), else 2B4; on both while
     * {@code has2d5Frame} gives null. Anything else (2, a failed read) is unavailable. The
     * supplier is asked only when the two frames disagree.
     */
    public static int combineSlwRead(int bus2b4, int bus2d5, Supplier<Boolean> has2d5Frame) {
        if (bus2b4 == 1 || bus2d5 == 1) return 1;
        if (bus2b4 == 0 && bus2d5 == 0) return 0;
        Boolean has2d5 = has2d5Frame == null ? null : has2d5Frame.get();
        if (has2d5 == null) return READ_UNAVAILABLE;
        return (has2d5 ? bus2d5 : bus2b4) == 0 ? 0 : READ_UNAVAILABLE;
    }

    /**
     * ELKA reads on (1) when EITHER bus reads 1 or 2. Off (0) needs a 0 on the bus the car itself
     * reads: 2F0 when it has message index 143 (CAN 0x2F0), else 32F. Anything else is unknown, so
     * an off request is written and confirmed.
     */
    public static int combineElkaRead(int bus32f, int bus2f0, boolean has2f0Bus) {
        if (bus32f == 1 || bus32f == 2 || bus2f0 == 1 || bus2f0 == 2) return 1;
        return (has2f0Bus ? bus2f0 : bus32f) == 0 ? 0 : READ_UNAVAILABLE;
    }

    /** CPD getter 1 or 2 means the assist adapter is connected to the car. */
    public static boolean isReadinessRead(int cpdRead) {
        return cpdRead == 1 || cpdRead == 2;
    }

    /** Sealion 7 profile: CPD also reads 3 (on, Delay) once the adapter is connected. */
    public static boolean isSealion7ReadinessRead(int cpdRead) {
        return isReadinessRead(cpdRead) || cpdRead == 3;
    }

    /**
     * Whether a zero readback may be read as "off". Only after readiness was observed this cycle,
     * and never for CPD (whose 0 is "not ready") or DMS (no getter).
     */
    public static boolean zeroIsTrustworthy(Control control, boolean readinessObserved) {
        if (control == null) return false;
        switch (control) {
            case LDA:
            case ELKA:
            case SLW:
                return readinessObserved;
            default:
                return false;
        }
    }

    /** True when {@code read} proves the control is off under the rules above. */
    public static boolean isOff(Control control, int read, boolean readinessObserved) {
        Spec spec = spec(control);
        if (spec == null || read == READ_UNAVAILABLE) return false;
        if (read != spec.offReadback) return false;
        return read != 0 || zeroIsTrustworthy(control, readinessObserved);
    }
}
