package com.overdrive.app.automation.condition;

import com.overdrive.app.monitor.PhoneLink;

/**
 * When the daemon's own Bluetooth read may publish btState / btDeviceName, beside the app
 * process's relay of the same two signals.
 *
 * <p>The relay is the fast path (broadcasts, profile proxies), so while it is alive it wins: the
 * daemon publishes only an edge the app has not relayed within {@link #GRACE_MS}, and never
 * overrides a value the app restated since. Once the app has been silent for {@link #APP_LIVE_MS}
 * (its process is gone, e.g. after switch-off) the daemon publishes the edges it reads. A standing
 * disagreement without an edge is left alone, so a daemon that reads wrong can't flip a value back
 * and forth against the app.
 *
 * <p>A change counts only once two reads in a row agree on it. Pure; the poll worker calls it with
 * its own clock.
 */
final class PhoneLinkArbiter {
    enum Action { NONE, SEED, PUBLISH }

    /** The app re-asserts every 60 s while a Bluetooth rule exists: silent longer, its process is gone. */
    static final long APP_LIVE_MS = 90_000L;
    /** How long a live app has to relay an edge the daemon read before the daemon publishes it. */
    static final long GRACE_MS = 4_000L;
    /** With nothing published yet, how long to give the app (whose re-assert is 60 s) before seeding. */
    static final long STARTUP_WAIT_MS = 75_000L;

    private long appRelayAt = Long.MIN_VALUE / 2;
    private long startedAt;
    private PhoneLink.Snapshot last;
    private PhoneLink.Snapshot candidate;
    private long pendingSince = -1;
    private String reason = "";

    PhoneLinkArbiter(long now) {
        reset(now);
    }

    /** The poll (re)started: its first read is a new baseline. */
    synchronized void reset(long now) {
        startedAt = now;
        last = null;
        candidate = null;
        pendingSince = -1;
    }

    /** The app process relayed btState or btDeviceName. */
    synchronized void onAppRelay(long now) {
        appRelayAt = now;
    }

    synchronized boolean appLive(long now) {
        return now - appRelayAt <= APP_LIVE_MS;
    }

    /** Why the last non-NONE decision was made, for the log. */
    synchronized String reason() {
        return reason;
    }

    /**
     * @param state the published btState, or null while nothing has published it
     * @param name the published btDeviceName, or null
     */
    synchronized Action decide(PhoneLink.Snapshot read, String state, String name, long now) {
        if (read == null || !read.known) return Action.NONE;
        boolean first = last == null;
        boolean linkEdge = false;
        boolean nameChange = false;
        if (first) {
            last = read;
        } else if (!same(read, last)) {
            if (candidate == null || !same(read, candidate)) {
                candidate = read; // once; the next read confirms or drops it
                return Action.NONE;
            }
            linkEdge = !read.sameLink(last);
            nameChange = !linkEdge;
            last = read;
            candidate = null;
        } else {
            candidate = null;
        }
        boolean live = appLive(now);
        String wantState = read.stateWord();
        String wantName = read.publishedName();
        boolean nameDiffers = name == null || !name.equals(wantName);
        if (state != null && state.equals(wantState)) {
            pendingSince = -1;
            // A live app owns the name. Otherwise follow a change this read saw, but never to a bare address.
            if (!live && nameDiffers && (linkEdge || nameChange) && !addressOnly(read)) {
                return decided(Action.PUBLISH, "name changed, app silent");
            }
            return Action.NONE;
        }
        if (state == null) {
            if (live || now - startedAt < STARTUP_WAIT_MS) return Action.NONE;
            return decided(Action.SEED, "nothing published, app silent");
        }
        if (!live) {
            if (first) return decided(Action.SEED, "baseline, app silent");
            if (linkEdge || pendingSince >= 0) {
                pendingSince = -1;
                return decided(Action.PUBLISH, "app silent");
            }
            return Action.NONE;
        }
        if (linkEdge) pendingSince = now;
        if (pendingSince < 0) return Action.NONE;
        if (appRelayAt >= pendingSince) {
            pendingSince = -1; // the app spoke since and still says otherwise: it wins
            return Action.NONE;
        }
        if (now - pendingSince < GRACE_MS) return Action.NONE;
        pendingSince = -1;
        return decided(Action.PUBLISH, "app did not relay it");
    }

    private Action decided(Action action, String why) {
        reason = why;
        return action;
    }

    private static boolean same(PhoneLink.Snapshot a, PhoneLink.Snapshot b) {
        return a.sameLink(b) && a.publishedName().equals(b.publishedName());
    }

    private static boolean addressOnly(PhoneLink.Snapshot read) {
        return read.connected && read.device != null && read.device.name == null;
    }
}
