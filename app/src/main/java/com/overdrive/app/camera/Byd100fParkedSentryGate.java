package com.overdrive.app.camera;

/**
 * BYD100F only (#1911): parked Surveillance (Sentry) does not open the camera unless the owner
 * turned on the experimental opt-in {@link #KEY_OPT_IN} in the {@code surveillance} config
 * section.
 *
 * <p>On the Atto 2 DM-i (BYD100F) the car powers its cameras down a few minutes after locking.
 * When OverDrive's parked stream stalls then, the vendor camera provider aborts in
 * {@code V4L2Wrapper::RequestTimerHandle()} and cameraserver dies with it, so the car's own
 * cameras stay black until a hard reset. The owner's A/B: Sentry off while parked for days never
 * froze them; Sentry on froze them after one night.
 *
 * <p>Driving (ACC ON) is never gated, and other head units are never gated: {@link
 * DiLink100Platform#isByd100f()} is checked first, so they do not even read the setting.
 */
public final class Byd100fParkedSentryGate {

    /** Boolean in the unified config's {@code surveillance} section. Default false. */
    public static final String KEY_OPT_IN = "byd100fParkedSentry";

    /**
     * Test switch, boolean in the same section, default false (#1911): with {@link #KEY_OPT_IN}
     * on, lifts the {@link Byd100fParkedWindow} 4-min cap so testers can see whether the car
     * still powers the cameras down at about 5-6 min. Has no effect without the opt-in.
     */
    public static final String KEY_NO_TIME_LIMIT = "byd100fParkedNoTimeLimit";

    /** One log line per parked cycle when the gate blocks. */
    public static final String BLOCKED_LOG =
            "Surveillance parked on BYD100F: camera not opened (opt-in off, #1911)";

    private static final OncePerCycle BLOCK_LOG = new OncePerCycle();

    private Byd100fParkedSentryGate() {
    }

    /**
     * The decision. True when parked surveillance (and the BYD100F stand-down's unlock reopen)
     * may open the camera.
     *
     * @param byd100f the head unit is a BYD100F
     * @param optIn the owner turned on {@link #KEY_OPT_IN}
     * @param accOff ACC is confirmed OFF (parked); false while driving or not yet known
     */
    public static boolean allowsParkedCamera(boolean byd100f, boolean optIn, boolean accOff) {
        return !byd100f || optIn || !accOff;
    }

    /**
     * True on a BYD100F whose owner has not opted in: parked surveillance must not arm.
     * Callers use it only on parked paths (ACC OFF). Always false on other head units.
     */
    public static boolean blocksParkedSurveillance() {
        if (!DiLink100Platform.isByd100f()) return false;
        return !allowsParkedCamera(true, isOptedIn(), true);
    }

    /**
     * True when the stand-down may count an unlock as its reopen trigger: always on other head
     * units and at ACC ON, and while parked on a BYD100F only with the opt-in.
     */
    static boolean allowsUnlockReopenNow() {
        if (!DiLink100Platform.isByd100f()) return true;
        return allowsParkedCamera(true, isOptedIn(), isParkedNow());
    }

    /** Whether the owner turned on the opt-in. Fail-closed: a read problem counts as off. */
    public static boolean isOptedIn() {
        try {
            return com.overdrive.app.config.UnifiedConfigManager.isByd100fParkedSentryEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Whether the owner turned on the test switch. Fail-closed: a read problem counts as off. */
    public static boolean isNoTimeLimitOn() {
        try {
            return com.overdrive.app.config.UnifiedConfigManager
                    .isByd100fParkedNoTimeLimitEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * True for the first block in the parked cycle {@code accOffGeneration}; the caller logs
     * {@link #BLOCKED_LOG} then. Later blocks in the same cycle return false.
     */
    public static boolean shouldLogBlock(long accOffGeneration) {
        return BLOCK_LOG.first(accOffGeneration);
    }

    private static boolean isParkedNow() {
        try {
            return Boolean.TRUE.equals(com.overdrive.app.daemon.CameraDaemon.admittedAccOffHint());
        } catch (Throwable t) {
            return false;
        }
    }

    /** Remembers the last cycle that was logged. Pure, for JVM tests. */
    static final class OncePerCycle {
        private long lastCycle = Long.MIN_VALUE;

        synchronized boolean first(long cycle) {
            if (cycle == lastCycle) return false;
            lastCycle = cycle;
            return true;
        }
    }
}
