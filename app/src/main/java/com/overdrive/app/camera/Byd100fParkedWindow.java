package com.overdrive.app.camera;

/**
 * BYD100F only, parked Sentry opt-in on (#1911): the camera may stream while parked only during
 * the first {@link #WINDOW_MS} after the ACC-off edge, so OverDrive is never streaming when the
 * car powers the AVM cameras down (about 5-6 min after switch-off).
 *
 * <p>The 12 Dec field log (v70.3): at 15:19 the camera was still streaming when the car powered
 * the cameras down, kept streaming through it for 66 s, and the next ACC ON open got HAL event 8
 * until a reboot. In the cycle before, the camera was closed within 2 s of the power-down and the
 * ACC ON open was fine.
 *
 * <p>Timing: elapsedRealtime of the admitted ACC ON-to-OFF edge in this camera daemon
 * ({@code CameraDaemon.admittedAccOffEdgeElapsedMs()}). It is persisted with the kernel boot id
 * ({@link #FILE_NAME}) so a daemon restarted in the same parked cycle opens only for what is left
 * of the window. Fail-closed: when a parked daemon cannot know the edge (no record from this
 * boot, e.g. it started while parked), the window counts as over and the camera stays closed
 * until ACC ON. A stale record from an earlier cycle is older than the real edge, so it can only
 * shorten the window, never lengthen it.
 *
 * <p>When the window is over the camera goes through the same hold as the car's power-down
 * ({@link Byd100fCameraRecovery#enterPowerDown}): closed once, no reopen, rebuild or com.byd.avc
 * launch, persisted across a daemon restart, ended only by ACC ON. Pure decisions here, all
 * clocks passed in, so they run in JVM tests.
 */
public final class Byd100fParkedWindow {

    /** How long after the ACC-off edge the parked camera may stream: 4 min. */
    public static final long WINDOW_MS = 240_000L;

    static final String FILE_NAME = "overdrive_byd100f_parked_window";
    static final String HEADER = "overdrive-byd100f-parked-window-v1";

    /** Logged once per parked cycle, when the window closes the camera. */
    public static final String WINDOW_END_LOG = "BYD100F: parked Sentry window ended 4 min after"
            + " switch-off, before the car powers the cameras down — camera closed until ACC on"
            + " (#1911)";
    /** Logged instead when the switch-off time is not known (daemon started while parked). */
    public static final String EDGE_UNKNOWN_LOG = "BYD100F: parked Sentry window — switch-off"
            + " time not known (camera daemon started while parked) — camera closed until ACC on"
            + " (#1911)";

    /** {@link #decision} results. */
    public static final int NOT_GATED = 0;
    public static final int OPEN = 1;
    public static final int ENDED = 2;
    public static final int EDGE_UNKNOWN = 3;
    /**
     * The owner's test switch {@link Byd100fParkedSentryGate#KEY_NO_TIME_LIMIT} lifts the 4-min
     * cap: parked, opt-in on, the camera may stay open past {@link #WINDOW_MS}. Never closes.
     */
    public static final int LIFTED = 4;

    /** Logged once per parked cycle when the test switch lifts the cap. */
    public static final String NO_LIMIT_LOG =
            "BYD100F parked test: 4-minute limit lifted (#1911)";

    private Byd100fParkedWindow() {
    }

    /**
     * @param applies the head unit is a BYD100F on an AVMCamera path
     * @param accOffHint admitted ACC state: TRUE parked, FALSE ACC ON, null not known
     * @param optIn the parked Sentry opt-in is on
     * @param offEdgeMs elapsedRealtime of this parked cycle's ACC-off edge, 0 when not known
     * @param nowMs elapsedRealtime now
     * @return {@link #NOT_GATED} (ACC ON or unknown, opt-in off, other head units: unchanged),
     *     {@link #OPEN} inside the window, {@link #ENDED} after it, {@link #EDGE_UNKNOWN} when
     *     parked without a known edge (treated as ended)
     */
    public static int decision(boolean applies, Boolean accOffHint, boolean optIn,
            long offEdgeMs, long nowMs) {
        return decision(applies, accOffHint, optIn, false, offEdgeMs, nowMs);
    }

    /**
     * {@link #decision(boolean, Boolean, boolean, long, long)} with the owner's test switch.
     *
     * @param noTimeLimit the test switch {@link Byd100fParkedSentryGate#KEY_NO_TIME_LIMIT} is
     *     on: where the cap would apply the result is {@link #LIFTED} (no 4-min cap, and no
     *     fail-closed for an unknown switch-off time, as there is no window to time). Ignored
     *     when the cap does not apply (ACC ON or unknown, opt-in off, other head units).
     */
    public static int decision(boolean applies, Boolean accOffHint, boolean optIn,
            boolean noTimeLimit, long offEdgeMs, long nowMs) {
        if (!applies || !Boolean.TRUE.equals(accOffHint) || !optIn) return NOT_GATED;
        if (noTimeLimit) return LIFTED;
        if (offEdgeMs <= 0L || offEdgeMs > nowMs) return EDGE_UNKNOWN;
        return nowMs - offEdgeMs >= WINDOW_MS ? ENDED : OPEN;
    }

    /**
     * True when an ACC ON edge came after this cycle's switch-off, though the admitted state
     * still says parked (the two come from different sources and can be a moment apart). The
     * hold must not start then: it would take that ACC ON as its baseline and stay closed for
     * the whole drive.
     *
     * @param lastAccOnEdgeMs AccMonitor's latest OFF-to-ON edge (the hold's end signal), 0 none
     * @param offEdgeMs this cycle's admitted ACC-off edge, 0 when not known
     * @param monitorOffEdgeMs AccMonitor's latest ON-to-OFF edge, 0 none
     */
    public static boolean accOnSinceSwitchOff(long lastAccOnEdgeMs, long offEdgeMs,
            long monitorOffEdgeMs) {
        return lastAccOnEdgeMs > 0L && lastAccOnEdgeMs > offEdgeMs
                && lastAccOnEdgeMs > monitorOffEdgeMs;
    }

    /** True when the decision means the parked camera must be closed and held until ACC ON. */
    public static boolean closes(int decision) {
        return decision == ENDED || decision == EDGE_UNKNOWN;
    }

    /** Ms of the window left at {@code nowMs} (0 when over or the edge is not known). */
    public static long remainingMs(long offEdgeMs, long nowMs) {
        if (offEdgeMs <= 0L || offEdgeMs > nowMs) return 0L;
        return Math.max(0L, WINDOW_MS - (nowMs - offEdgeMs));
    }

    /** The line to log for a closing decision. */
    public static String closeLog(int decision) {
        return decision == EDGE_UNKNOWN ? EDGE_UNKNOWN_LOG : WINDOW_END_LOG;
    }

    /**
     * The ACC-off edge CameraDaemon keeps for the parked cycle an admitted transition starts.
     * Only a genuine ON-to-OFF transition seen by this process has one; the first ACC report of
     * a new process (previous state unknown) and every ACC ON report clear it (0).
     *
     * @param previousAccIsOff admitted state before the transition (TRUE parked, FALSE ACC ON,
     *     null none yet)
     * @param accIsOff the newly admitted state
     * @param admittedAtMs elapsedRealtime the transition was admitted
     * @param sourceEdgeMs elapsedRealtime the source saw the edge, 0 when not given; used when it
     *     is earlier (a shorter window, never a longer one)
     */
    public static long admittedOffEdge(Boolean previousAccIsOff, boolean accIsOff,
            long admittedAtMs, long sourceEdgeMs) {
        if (!accIsOff || !Boolean.FALSE.equals(previousAccIsOff)) return 0L;
        return sourceEdgeMs > 0L && sourceEdgeMs <= admittedAtMs ? sourceEdgeMs : admittedAtMs;
    }

    /**
     * The edge to time the window from: this process's own edge, else a record written by an
     * earlier daemon in the same boot. 0 when neither is usable.
     *
     * @param inProcessEdgeMs {@link #admittedOffEdge} of this process, 0 when none
     * @param recordBootId boot id in the record, null when there is none
     * @param recordEdgeMs edge in the record, -1 when none
     * @param bootId the running kernel's boot id, null when unknown
     */
    static long resolveOffEdge(long inProcessEdgeMs, String recordBootId, long recordEdgeMs,
            String bootId, long nowMs) {
        if (inProcessEdgeMs > 0L && inProcessEdgeMs <= nowMs) return inProcessEdgeMs;
        if (recordBootId == null || !Byd100fPowerDownMarker.validBootId(bootId)
                || !recordBootId.equals(bootId)) {
            return 0L;
        }
        return recordEdgeMs > 0L && recordEdgeMs <= nowMs ? recordEdgeMs : 0L;
    }
}
