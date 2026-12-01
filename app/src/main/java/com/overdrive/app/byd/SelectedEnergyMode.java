package com.overdrive.app.byd;

/**
 * The driver's EV/HEV choice on a plug-in hybrid, as the car's cluster shows it, plus the raw
 * witnesses it was decided from (for the feed log).
 *
 * <p>Witnesses, first decisive one wins:
 * <ol>
 *   <li>The cluster's EV and HEV lamps: {@code getEVIndicatorState}/{@code getHEVIndicatorState}
 *       (the 2-in-1 cluster's lamp registers, read like the OK and parking-brake lamps), then
 *       {@code getMalfunctionInfo(MALFUNCTION_EV / MALFUNCTION_HEV)}. A pair decides only when one
 *       lamp is lit and the other is off.</li>
 *   <li>The cluster's energy-mode register, {@code ENERGY_MODE_INSTRUMENT}, which
 *       {@code getEnergyMode()} returns undecoded (DiLink 5 maps its feature 2442 to the same
 *       register). It carries the encoding {@code setEnergyMode()} writes after remapping:
 *       1 EV, 2 HEV, 3 forced EV. It is not the SDK's ENERGY_MODE constants (2 forced EV,
 *       3 HEV): every battery-electric car in the field logs reads 3. 0 means not reported,
 *       as on some DM-i trims.</li>
 * </ol>
 * When nothing decides, no mode is shown. A car without an engine never gets one.
 */
public final class SelectedEnergyMode {
    public static final String FROM_LAMPS = "lamps";
    public static final String FROM_LAMP_TABLE = "lamp-table";
    public static final String FROM_REGISTER = "register";
    public static final String FROM_NONE = "none";

    private static final int U = BydVehicleData.UNAVAILABLE;

    /** No selection: a battery-electric car, or a hybrid that answers nothing. */
    public static final SelectedEnergyMode NONE = new SelectedEnergyMode(U, FROM_NONE, U, U, U, U, U, U);

    /** {@link BydDataCollector#ENERGY_MODE_EV}, {@code _FORCE_EV} or {@code _HEV}; UNAVAILABLE when undecided. */
    public final int mode;
    /** Which witness decided: one of the {@code FROM_*} names. */
    public final String source;
    /** Raw readings, UNAVAILABLE where the car did not answer. */
    public final int evLamp, hevLamp, evTableLamp, hevTableLamp, register;
    /** Raw ENERGY_STATE (live drivetrain), logged next to the selection; it never decides it. */
    public final int energyState;

    private SelectedEnergyMode(int mode, String source, int evLamp, int hevLamp,
            int evTableLamp, int hevTableLamp, int register, int energyState) {
        this.mode = mode;
        this.source = source;
        this.evLamp = evLamp;
        this.hevLamp = hevLamp;
        this.evTableLamp = evTableLamp;
        this.hevTableLamp = hevTableLamp;
        this.register = register;
        this.energyState = energyState;
    }

    public boolean isEv() {
        return mode == BydDataCollector.ENERGY_MODE_EV || mode == BydDataCollector.ENERGY_MODE_FORCE_EV;
    }

    public boolean isHev() {
        return mode == BydDataCollector.ENERGY_MODE_HEV;
    }

    /** The register reads a different choice than the lamps that decided. */
    public boolean registerDisagrees() {
        if (FROM_REGISTER.equals(source) || mode == U) return false;
        int fromRegister = fromRegister(register);
        return fromRegister != U && isHevMode(fromRegister) != isHev();
    }

    /** ENERGY_MODE_INSTRUMENT raw value to an ENERGY_MODE value, or UNAVAILABLE. */
    public static int fromRegister(int raw) {
        switch (raw) {
            case 1: return BydDataCollector.ENERGY_MODE_EV;
            case 2: return BydDataCollector.ENERGY_MODE_HEV;
            case 3: return BydDataCollector.ENERGY_MODE_FORCE_EV;
            default: return U;
        }
    }

    /** A cluster lamp register: 1 lit, 0 or 2 off (the cluster's off code), anything else unknown. */
    public static int lamp(int raw) {
        if (raw == 1) return 1;
        if (raw == 0 || raw == 2) return 0;
        return U;
    }

    /** One lamp lit and the other off decides; both, neither or an unknown lamp does not. */
    public static int fromLamps(int evRaw, int hevRaw) {
        int ev = lamp(evRaw);
        int hev = lamp(hevRaw);
        if (ev == 1 && hev == 0) return BydDataCollector.ENERGY_MODE_EV;
        if (hev == 1 && ev == 0) return BydDataCollector.ENERGY_MODE_HEV;
        return U;
    }

    /**
     * Decides the selection from raw readings (UNAVAILABLE where unread). {@code hybrid} false,
     * a battery-electric car, always gives {@link #NONE}: those cars read register 3 too.
     */
    public static SelectedEnergyMode resolve(boolean hybrid, int evLamp, int hevLamp,
            int evTableLamp, int hevTableLamp, int register, int energyState) {
        if (!hybrid) return NONE;
        int mode = fromLamps(evLamp, hevLamp);
        String source = FROM_LAMPS;
        if (mode == U) {
            mode = fromLamps(evTableLamp, hevTableLamp);
            source = FROM_LAMP_TABLE;
        }
        if (mode == U) {
            mode = fromRegister(register);
            source = FROM_REGISTER;
        }
        if (mode == U) source = FROM_NONE;
        return new SelectedEnergyMode(mode, source, evLamp, hevLamp, evTableLamp, hevTableLamp,
                register, energyState);
    }

    /**
     * ENERGY_STATE as BYD's energy-flow page draws it: 0 idle, 1-6 electric only (drive or
     * regen), 7-33 engine running (parallel, series, fuel drive, generating, idling). Other values
     * give null.
     */
    public static String drivetrainOf(int energyState) {
        if (energyState == 0) return "idle";
        if (energyState >= 1 && energyState <= 6) return "electric";
        if (energyState >= 7 && energyState <= 33) return "engine";
        return null;
    }

    /** What decided, without the live state: "shown=hev source=register lamps=-/- table=-/- register=2". */
    public String witnesses() {
        String shown = isHev() ? "hev" : mode == BydDataCollector.ENERGY_MODE_FORCE_EV ? "force_ev"
                : isEv() ? "ev" : "none";
        return "shown=" + shown + " source=" + source
                + " lamps=" + raw(evLamp) + "/" + raw(hevLamp)
                + " table=" + raw(evTableLamp) + "/" + raw(hevTableLamp)
                + " register=" + raw(register)
                + (registerDisagrees() ? " register-disagrees" : "");
    }

    /** {@link #witnesses()} plus the live drivetrain state: "... register=2 state=23(engine)". */
    public String describe() {
        String drivetrain = drivetrainOf(energyState);
        return witnesses() + " state=" + raw(energyState)
                + (drivetrain != null ? "(" + drivetrain + ")" : "");
    }

    private static boolean isHevMode(int mode) {
        return mode == BydDataCollector.ENERGY_MODE_HEV;
    }

    private static String raw(int value) {
        return value == U ? "-" : Integer.toString(value);
    }
}
