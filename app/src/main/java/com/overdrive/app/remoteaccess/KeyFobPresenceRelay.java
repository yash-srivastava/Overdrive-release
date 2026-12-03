package com.overdrive.app.remoteaccess;

import com.overdrive.app.remote.RemoteDevViewBridgeAuth;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** App side of {@link KeyFobDaemonSearch}: each worker tick is one signed loopback exchange. */
final class KeyFobPresenceRelay implements KeyFobPresenceSource {
    /** A pending search answers by callback in the daemon; poll it this often. */
    static final long PENDING_POLL_MS = 500L;
    private final BooleanSupplier stillAllowed;
    private final LongSupplier revision;
    private final long intervalMs;
    private JSONObject last;
    private boolean requested;
    private String reason = "disabled";

    KeyFobPresenceRelay(BooleanSupplier stillAllowed, LongSupplier revision, long intervalMs) {
        this.stillAllowed = stillAllowed;
        this.revision = revision;
        this.intervalMs = intervalMs;
    }

    @Override public synchronized void tick(long now, boolean allowed, boolean parkedLocked) {
        boolean wanted = allowed && stillAllowed.getAsBoolean();
        // Nothing to release when the daemon was never asked.
        if (!wanted && !requested) return;
        exchange(wanted, parkedLocked);
    }

    @Override public synchronized void invalidate(String nextReason) {
        if (requested) exchange(false, false);
        reason = nextReason;
    }

    @Override public synchronized void close(boolean explicitRetry) {
        invalidate("disabled");
    }

    @Override public synchronized boolean hasCleanupFailure() {
        return last != null && last.optBoolean("cleanupFailure");
    }

    @Override public synchronized long wakeInMs(long now) {
        if (last == null) return intervalMs;
        JSONObject runtime = last.optJSONObject("runtime");
        if (runtime != null && "pending".equals(runtime.optString("status"))) return PENDING_POLL_MS;
        return Math.max(PENDING_POLL_MS, last.optLong("wakeInMs", intervalMs));
    }

    /** Without a daemon answer the presence fields stay absent, which reads as source unavailable. */
    @Override public synchronized JSONObject appendObservation(JSONObject observation) throws Exception {
        JSONObject remote = last == null ? null : last.optJSONObject("observation");
        if (remote == null) return observation;
        for (Iterator<String> keys = remote.keys(); keys.hasNext(); ) {
            String key = keys.next();
            observation.put(key, remote.get(key));
        }
        return observation;
    }

    @Override public synchronized JSONObject runtime() throws Exception {
        JSONObject runtime = last == null ? null : last.optJSONObject("runtime");
        if (runtime != null) return new JSONObject(runtime.toString()).put("source", "daemon");
        return new JSONObject().put("active", false).put("reason", reason).put("source", "daemon")
                .put("intervalMs", intervalMs).put("timeoutMs", KeyFobPresenceCycle.TIMEOUT_MS);
    }

    private void exchange(boolean wanted, boolean parkedLocked) {
        try {
            last = exchange(revision.getAsLong(), wanted, parkedLocked, intervalMs);
            requested = wanted;
            reason = wanted ? "searching" : "disabled";
        } catch (Throwable unavailable) {
            last = null;
            // Keep asking to release: the daemon lease also ends the search on its own.
            requested = wanted || requested;
            reason = "search_relay_unavailable";
        }
    }

    static JSONObject exchange(long revision, boolean allowed, boolean parkedLocked, long intervalMs)
            throws Exception {
        String requestId = UUID.randomUUID().toString();
        JSONObject request = new JSONObject().put("command", "remoteAccessKeyFobSearchRequest")
                .put("requestId", requestId).put("revision", revision).put("allowed", allowed)
                .put("parkedLocked", parkedLocked).put("intervalMs", intervalMs);
        String response = DiLink5DaemonPowerReader.exchange(RemoteDevViewBridgeAuth.sign(request));
        return search(RemoteDevViewBridgeAuth.verify(response).request, requestId, revision);
    }

    static JSONObject search(JSONObject payload, String requestId, long revision) {
        if (payload == null || !"remoteAccessKeyFobSearchResponse".equals(payload.opt("command"))
                || !requestId.equals(payload.opt("requestId"))
                || payload.optLong("revision", -1L) != revision
                || !(payload.opt("search") instanceof JSONObject))
            throw new SecurityException("Key fob search response does not match");
        if (!Boolean.TRUE.equals(payload.opt("success")))
            throw new IllegalStateException("search_refused");
        return payload.optJSONObject("search");
    }
}
