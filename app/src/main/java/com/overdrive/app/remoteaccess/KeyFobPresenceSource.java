package com.overdrive.app.remoteaccess;

import org.json.JSONObject;

/** What the fob worker needs from the physical-key search, wherever the search runs. */
interface KeyFobPresenceSource {
    void tick(long now, boolean allowed, boolean parkedLocked);

    void invalidate(String nextReason);

    void close(boolean explicitRetry);

    boolean hasCleanupFailure();

    long wakeInMs(long now);

    JSONObject appendObservation(JSONObject observation) throws Exception;

    JSONObject runtime() throws Exception;
}
