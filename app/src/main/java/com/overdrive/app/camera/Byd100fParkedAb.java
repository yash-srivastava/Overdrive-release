package com.overdrive.app.camera;

/**
 * BYD100F only, parked Sentry opt-in on, ACC off (#1911): the A/B that changes how OverDrive keeps
 * the car up while parked and keeps its hands off {@code com.byd.avc}.
 *
 * <p>With the opt-in on, the car powers the AVM cameras down about 5-6 min after switch-off
 * (events 3/5). Field analysis of parked sentry that runs without a time limit on these cars found
 * that it never puts the car into its own sentry mode (special-config pair 782237711/782237728
 * set to 1), never casts the 409 camera/ISP vote, and instead keeps the MCU awake with
 * {@code POWER_KEEP_MCU_WAKEUP_SET = 10} every 5 s while the power level is OFF (one
 * {@code wakeUpMcu()} when it starts). It also never launches {@code com.byd.avc} as a keep-alive
 * or warm-up. The hypothesis under test: asserting the car's own sentry mode is what makes it power
 * the AVM cameras down.
 *
 * <p>While this applies:
 * <ul>
 *   <li>AccSentryDaemon's parked power batch skips the sentry-mode pair and the 409 pair and runs
 *   the MCU keep-awake loop instead ({@code power.Byd100fMcuKeepAwakeLoop});</li>
 *   <li>no AVC keep-alive and no {@code com.byd.avc} warm-up or launch.</li>
 * </ul>
 * The #2176 4-min parked window and the close at the first parked event 3/5 stay as they are, so
 * the A/B shows whether the events still arrive at about 5 min.
 *
 * <p>Other head units, the opt-in off, and ACC on are unchanged: {@link #applies} is false.
 */
public final class Byd100fParkedAb {

    /** Logged once per parked cycle by AccSentryDaemon when the power A/B is applied. */
    public static final String POWER_LOG = "BYD100F parked A/B: car sentry-mode pair and 409 vote"
            + " skipped; MCU keep-awake every 5 s (#1911)";
    /** Logged once per parked cycle when the feature id cannot be read from the firmware. */
    public static final String POWER_FALLBACK_LOG = "BYD100F parked A/B: POWER_KEEP_MCU_WAKEUP_SET"
            + " not found in this firmware — keeping the existing parked power writes (#1911)";
    /** Logged once per parked cycle when an AVC keep-alive or warm-up is skipped. */
    public static final String AVC_SKIP_LOG = "BYD100F parked A/B: no AVC keep-alive or"
            + " com.byd.avc warm-up while parked (#1911)";

    /** MCU keep-awake cadence while the power level is OFF. */
    public static final long MCU_KEEP_AWAKE_INTERVAL_MS = 5_000L;
    /** Value written to POWER_KEEP_MCU_WAKEUP_SET on each tick. */
    public static final int MCU_KEEP_AWAKE_VALUE = 10;
    /** BYD power level OFF (BYDAutoBodyworkDevice). */
    public static final int POWER_LEVEL_OFF = 0;

    private static final Byd100fParkedSentryGate.OncePerCycle AVC_SKIP_ONCE =
            new Byd100fParkedSentryGate.OncePerCycle();

    private Byd100fParkedAb() {
    }

    /**
     * The decision.
     *
     * @param byd100f the head unit is a BYD100F
     * @param optIn the owner turned on the parked Sentry opt-in
     * @param parked ACC is confirmed off (parked holds on); false while driving or unknown
     */
    public static boolean applies(boolean byd100f, boolean optIn, boolean parked) {
        return byd100f && optIn && parked;
    }

    /** True when the MCU keep-awake write is due at this power level (OFF only). */
    public static boolean writesKeepAwakeAt(int powerLevel) {
        return powerLevel == POWER_LEVEL_OFF;
    }

    /**
     * Live check for a caller that already knows it is parked: BYD100F and the opt-in on. The
     * platform is checked first, so other head units never read the setting.
     */
    public static boolean appliesWhenParked() {
        try {
            if (!DiLink100Platform.isByd100f()) return false;
        } catch (Throwable t) {
            return false;
        }
        return applies(true, Byd100fParkedSentryGate.isOptedIn(), true);
    }

    /**
     * Camera-daemon check: true when no AVC keep-alive, warm-up or launch may happen now (BYD100F,
     * opt-in on, ACC confirmed off by the admitted state or by AccMonitor). False when ACC is on
     * or not known, so driving keeps the existing warm-up.
     */
    public static boolean skipsAvcNow() {
        try {
            if (!DiLink100Platform.isByd100f()) return false;
        } catch (Throwable t) {
            return false;
        }
        return applies(true, Byd100fParkedSentryGate.isOptedIn(), isParkedNow());
    }

    /**
     * True for the first AVC skip in this parked cycle; the caller logs {@link #AVC_SKIP_LOG}
     * then. Keyed on the camera daemon's ACC-off edge (one line per process when it is unknown).
     */
    public static boolean shouldLogAvcSkip() {
        long cycle;
        try {
            cycle = com.overdrive.app.daemon.CameraDaemon.admittedAccOffEdgeElapsedMs();
        } catch (Throwable t) {
            cycle = 0L;
        }
        return AVC_SKIP_ONCE.first(cycle);
    }

    /** Parked by either source, and AccMonitor does not authoritatively say ACC is on. */
    static boolean parked(Boolean admittedAccOff, boolean monitorAccKnownOff,
            boolean monitorAccKnownOn) {
        if (monitorAccKnownOn) return false;
        return Boolean.TRUE.equals(admittedAccOff) || monitorAccKnownOff;
    }

    private static boolean isParkedNow() {
        Boolean admitted;
        try {
            admitted = com.overdrive.app.daemon.CameraDaemon.admittedAccOffHint();
        } catch (Throwable t) {
            admitted = null;
        }
        boolean knownOn;
        try {
            knownOn = com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                    && com.overdrive.app.monitor.AccMonitor.isAccOn();
        } catch (Throwable t) {
            knownOn = false;
        }
        return parked(admitted, AvcLaunchGate.accKnownOff(), knownOn);
    }
}
