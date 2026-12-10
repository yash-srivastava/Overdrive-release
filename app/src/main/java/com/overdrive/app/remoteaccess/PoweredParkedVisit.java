package com.overdrive.app.remoteaccess;

import org.json.JSONObject;

/** One phone's witnessed driver exit. All times are monotonic and state is process-local. */
public final class PoweredParkedVisit {
    private enum Phase { WAITING, OCCUPIED, OPEN, EXITED, LOCKED, RETURNED }
    private Phase phase = Phase.WAITING;
    private long ignition, park, seat, openedAt, doorEdge, lastRead = -1;
    private long visitStarted, unlockedAt;
    private int driverArea;
    private boolean closed, entrySeen, returnArmed, nearSeen;
    private Object writer;
    private long generation;

    public void reset() {
        phase = Phase.WAITING;
        writer = null;
        entrySeen = returnArmed = nearSeen = false;
        lastRead = -1;
        generation++;
    }

    public long observe(JSONObject cabin, int[] doors, long edge, long readyEpoch, boolean driverInput,
            long now, long staleMs) {
        long time = cabin == null ? -1 : cabin.optLong("readMs", -1);
        int area = cabin == null ? 0 : cabin.optInt("area");
        long gearNs = cabin == null ? 0 : cabin.optLong("parkNs");
        long seatNs = cabin == null ? 0 : cabin.optLong("seatNs");
        if (cabin == null || !(cabin.opt("occupied") instanceof Boolean)
                || !BluetoothProximityDecisionGuard.fresh(time, now, staleMs)
                || readyEpoch <= 0 || gearNs <= 0 || seatNs <= 0 || (area != 1 && area != 4)
                || doors == null || doors.length < 6) {
            reset();
            return 0;
        }
        if (lastRead >= 0 && (time < lastRead || time - lastRead > staleMs || readyEpoch != ignition
                || gearNs != park || area != driverArea || seatNs < seat)) reset();
        boolean afterReturn = phase == Phase.RETURNED || phase == Phase.LOCKED && writer != null;
        int driver = area == 1 ? 0 : 1;
        closed = true;
        for (int i = 0; i < 6; i++) {
            if (doors[i] == 0) continue;
            if (doors[i] != 1 || (i != driver && !afterReturn)) {
                reset();
                return 0;
            }
            closed = false;
        }
        boolean occupied = cabin.optBoolean("occupied");
        boolean open = doors[driver] == 1;
        if (active() && (occupied || seatNs != seat)) reset();
        else if (active() && (!closed || edge != doorEdge)) {
            if (afterReturn) entrySeen = true;
            else reset();
        }
        if (phase == Phase.WAITING && occupied && closed && driverInput) {
            phase = Phase.OCCUPIED;
            visitStarted = time;
        } else if (phase == Phase.OCCUPIED && !occupied && !open) reset();
        else if (phase == Phase.OCCUPIED && open && occupied) {
            phase = Phase.OPEN;
            openedAt = time;
        } else if (phase == Phase.OPEN && !open) {
            if (!occupied && seatNs / 1_000_000L >= openedAt) phase = Phase.EXITED;
            else reset();
        }
        lastRead = time;
        park = gearNs;
        ignition = readyEpoch;
        seat = seatNs;
        driverArea = area;
        doorEdge = edge;
        return active() ? generation + 1 : 0;
    }

    private boolean active() {
        return phase == Phase.EXITED || phase == Phase.LOCKED || phase == Phase.RETURNED;
    }

    public void signal(ProximityEvaluator.Snapshot reading) {
        if (reading.state == ProximityEvaluator.State.NEAR && reading.candidate == ProximityEvaluator.State.UNKNOWN)
            nearSeen = true;
        // A no-entry relock suppresses return unlock until the phone actually departs again.
        if (phase == Phase.LOCKED && reading.lockCandidate) returnArmed = true;
    }

    public boolean permits(long visit, boolean returning, long edge, long now, long staleMs) {
        if (!current(visit, edge, now, staleMs) || writer != null) return false;
        return returning ? phase == Phase.LOCKED && returnArmed
                : phase == Phase.RETURNED || phase == Phase.EXITED && nearSeen;
    }

    public boolean noEntryRelockDue(long visit, long edge, long now, long staleMs, long graceMs) {
        return phase == Phase.RETURNED && !entrySeen && now - unlockedAt >= graceMs
                && permits(visit, false, edge, now, staleMs);
    }

    public boolean current(long visit, long edge, long now, long staleMs) {
        return active() && visit == generation + 1 && edge == doorEdge && closed
                && BluetoothProximityDecisionGuard.fresh(lastRead, now, staleMs);
    }

    public void beginWrite(Object command) { writer = command; }

    /** Called only after a locally issued write and independent vehicle confirmation. */
    public void confirmed(Object command, long visit, boolean unlocking, boolean timedRelock, long now) {
        if (!active() || visit != generation + 1 || command == null || writer != command) return;
        writer = null;
        if (unlocking) {
            phase = Phase.RETURNED;
            unlockedAt = now;
        } else {
            phase = Phase.LOCKED;
            entrySeen = false;
            returnArmed = !timedRelock;
        }
    }

    public void discardUnconfirmedWrite(Object command) {
        if (command != null && writer == command) reset();
    }

    public boolean unexpectedLockState(boolean locked, boolean unlockEdgeChanged) {
        if (writer != null) return false;
        return phase == Phase.LOCKED && (!locked || unlockEdgeChanged) || phase == Phase.RETURNED && locked;
    }

    public boolean sameCabin(JSONObject cabin) {
        return cabin != null && Boolean.FALSE.equals(cabin.opt("occupied"))
                && cabin.optInt("area") == driverArea && cabin.optLong("parkNs") == park
                && cabin.optLong("seatNs") == seat;
    }

    /** An absent peer may have been connected on an earlier drive. A drop during this visit needs Away proof. */
    public boolean peerAllowsLock(boolean confirmedAway, long disconnectedSince, long peerLastConnected, long now) {
        return confirmedAway || disconnectedSince >= 0 && peerLastConnected < visitStarted
                && (disconnectedSince <= visitStarted
                    || now - disconnectedSince >= MultiPhoneProximityPolicy.ABSENT_PHONE_GRACE_MS);
    }

    public boolean sameIgnition(long epoch) { return ignition == epoch && epoch > 0; }
}
