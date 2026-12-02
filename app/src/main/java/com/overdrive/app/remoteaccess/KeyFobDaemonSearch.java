package com.overdrive.app.remoteaccess;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Daemon-owned physical-key search for BYD100F, where the instrument search needs a
 * signature permission the app UID lacks. The app's fob worker drives one long-lived search per
 * interval by ticking it over the relay; a lapsed lease ends any search in flight.
 */
public final class KeyFobDaemonSearch {
    static final long LEASE_MS = 8_000L;
    private static KeyFobPresenceSearch search;
    private static long intervalMs = -1L;
    private static long leaseUntilMs = -1L;
    private static ScheduledExecutorService lease;

    private KeyFobDaemonSearch() {}

    /** One tick of the shared search (allowed already includes the daemon's consent check). */
    public static synchronized JSONObject tick(Context context, boolean allowed, boolean parkedLocked,
                                               long requestedIntervalMs) throws Exception {
        long now = SystemClock.elapsedRealtime();
        if (search == null || requestedIntervalMs != intervalMs) {
            if (!allowed) return state(now);
            if (search != null) {
                search.close(false);
                if (search.hasCleanupFailure()) return state(now);
            }
            intervalMs = requestedIntervalMs;
            search = new KeyFobPresenceSearch(context, () -> { }, KeyFobDaemonSearch::leased, intervalMs);
            startLease();
        }
        leaseUntilMs = allowed ? now + LEASE_MS : -1L;
        search.tick(now, allowed, parkedLocked);
        return state(now);
    }

    private static boolean leased() {
        return SystemClock.elapsedRealtime() <= leaseUntilMs;
    }

    private static void startLease() {
        if (lease != null) return;
        lease = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "OverDrive-KeyFob-SearchLease");
            thread.setDaemon(true);
            return thread;
        });
        lease.scheduleWithFixedDelay(KeyFobDaemonSearch::expire, LEASE_MS / 2, LEASE_MS / 2,
                TimeUnit.MILLISECONDS);
    }

    private static synchronized void expire() {
        if (search != null && leaseUntilMs >= 0 && !leased()) {
            leaseUntilMs = -1L;
            search.tick(SystemClock.elapsedRealtime(), false, false);
        }
    }

    private static JSONObject state(long now) throws Exception {
        JSONObject state = new JSONObject();
        if (search == null) return state.put("cleanupFailure", false);
        return state.put("observation", search.appendObservation(new JSONObject()))
                .put("runtime", search.runtime())
                .put("cleanupFailure", search.hasCleanupFailure())
                .put("wakeInMs", search.wakeInMs(now));
    }
}
