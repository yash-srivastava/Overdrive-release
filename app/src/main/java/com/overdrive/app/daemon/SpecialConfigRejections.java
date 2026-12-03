package com.overdrive.app.daemon;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Best-effort Special Config keys the HAL has rejected in this daemon process
 * (#1786). Such a key is unsupported on this trim, so it isn't re-sent until the
 * daemon restarts. Only keys the caller marks best-effort are remembered; a
 * rejected functional key (sentry keep-alive, sleep) may be transient and is
 * always retried.
 */
final class SpecialConfigRejections {
    // Sentry ISP keys (OEM set409Value / set409SentryState), written fleet-wide.
    static final int SENTRY_ISP_NEED_409_SET   = 0x4090103E;
    static final int SENTRY_ISP_WORK_STATE_SET = 0x4090103C;

    private final Set<Integer> rejected = ConcurrentHashMap.newKeySet();

    /** True when a best-effort key was already rejected and must not be re-sent. */
    boolean shouldSkip(int configId) {
        return rejected.contains(configId);
    }

    /** Records a rejection; true only the first time this key is remembered. */
    boolean recordRejection(int configId, boolean bestEffort) {
        return bestEffort && rejected.add(configId);
    }

    /** Keys whose rejection means "unsupported here" rather than a transient refusal. */
    static boolean isBestEffort(int configId) {
        return configId == SENTRY_ISP_NEED_409_SET || configId == SENTRY_ISP_WORK_STATE_SET;
    }

    void clear() {
        rejected.clear();
    }
}
