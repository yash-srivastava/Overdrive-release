package com.overdrive.app.monitor;

/** {@link AccMonitor}'s package-private decisions, for tests in other packages. */
public final class AccMonitorForTest {
    private AccMonitorForTest() {}

    /** Whether the end of a hidden Service Mode visit runs the cluster's ACC-on auto-starts again. */
    public static boolean resumesClusterAfterServiceVisit(boolean hidden, boolean accKnown, boolean accOn) {
        return AccMonitor.resumesClusterAfterServiceVisit(hidden, accKnown, accOn);
    }
}
