package com.overdrive.app.daemon;

/** One read of the parked mobile-data state and the run/skip rule. Pure. */
final class MobileDataKeepAliveGate {
    /** A value that could not be read: the commands run, as before this gate. */
    static final String UNREADABLE = "unreadable";
    /** How long an always-on read of exactly 1 is reused; any other result is read again next tick. */
    static final long ALWAYS_ON_REUSE_MS = 60_000L;

    // TelephonyManager.isDataEnabled() as "1"/"0", then the trimmed mobile_data_always_on output.
    private final String dataEnabled;
    private final String alwaysOn;

    MobileDataKeepAliveGate(String dataEnabled, String alwaysOn) {
        this.dataEnabled = dataEnabled;
        this.alwaysOn = alwaysOn;
    }

    /** Data is enabled and always-on is exactly 1; anything else runs. */
    boolean isAllOn() {
        return "1".equals(dataEnabled) && "1".equals(alwaysOn);
    }

    /** Blind on the first tick and every 30 ticks, like the Wi-Fi keep-alive. */
    boolean shouldRunEnable(long tick) {
        return tick % WifiKeepAliveGate.BLIND_EVERY_TICKS == 0 || !isAllOn();
    }

    /** A read of 1 taken at {@code readAtMs} (0 = none) still stands at {@code nowMs}. */
    static boolean reuseAlwaysOn(long readAtMs, long nowMs) {
        return readAtMs > 0L && nowMs >= readAtMs && nowMs - readAtMs < ALWAYS_ON_REUSE_MS;
    }

    @Override
    public String toString() {
        return "isDataEnabled " + dataEnabled + ", mobile_data_always_on " + alwaysOn;
    }
}
