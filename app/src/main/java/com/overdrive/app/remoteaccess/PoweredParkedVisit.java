package com.overdrive.app.remoteaccess;

import org.json.JSONObject;

/** One phone's witnessed driver exit. The unlock authority is process-local. */
public final class PoweredParkedVisit {
    private enum Phase { WAITING, OCCUPIED, OPEN, EXITED, LOCKED, RETURNED }
    private Phase phase = Phase.WAITING;
    private long ignition, park, seat, openedAt, doorEdge, lastRead = -1;
    private long visitStarted;
    private final String address;
    private final PoweredParkedRelock relock;
    private boolean recovered;
    private int driverArea;
    private boolean closed, returnArmed, nearSeen;
    private Object writer;
    private long generation;

    public PoweredParkedVisit(String address, PoweredParkedRelock relock) {
        this.address = address;
        this.relock = relock;
    }

    public boolean owesRelock() { return relock.owed(address); }

    public void reset(String reason) {
        relock.reset(address, reason);
        phase = Phase.WAITING;
        writer = null;
        returnArmed = nearSeen = recovered = false;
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
                || readyEpoch <= 0 || gearNs <= 0 || seatNs <= 0 || (area != 1 && area != 4)) {
            reset("cabin_unavailable");
            return 0;
        }
        if (lastRead >= 0 && (time < lastRead || time - lastRead > staleMs || readyEpoch != ignition
                || gearNs != park || area != driverArea || seatNs < seat)) reset("cabin_epoch_changed");
        boolean occupied = cabin.optBoolean("occupied");
        if (occupied && owesRelock()) {
            if (relock.observationPredatesReturn(time)) {
                reset("older_cabin_read");
                return 0;
            }
            endRelock("driver_occupied");
        }
        if (owesRelock() && !relock.cabin(time, staleMs, area, gearNs, seatNs, readyEpoch)) {
            reset("parked_cabin_continuity_unknown");
            return 0;
        }
        if (owesRelock() && phase == Phase.WAITING) {
            phase = Phase.RETURNED;
            recovered = true;
            // A restarted observer has no reliable evidence that a peer predates the visit.
            visitStarted = 0;
        }
        boolean afterReturn = owesRelock();
        if (doors == null || doors.length < 6) {
            if (afterReturn) relock.doors(edge, false);
            reset("doors_unavailable");
            return 0;
        }
        int driver = area == 1 ? 0 : 1;
        closed = true;
        for (int i = 0; i < 6; i++) {
            if (doors[i] == 0) continue;
            if (!afterReturn && (doors[i] != 1 || i != driver)) {
                reset("unexpected_door");
                return 0;
            }
            closed = false;
        }
        if (afterReturn) relock.doors(edge, closed);
        boolean open = doors[driver] == 1;
        if (active() && (occupied || lastRead >= 0 && seatNs != seat)) {
            reset("seat_changed");
            if (owesRelock()) return 0;
        } else if (active() && !afterReturn && (!closed || edge != doorEdge)) reset("door_activity");
        if (phase == Phase.WAITING && occupied && closed && driverInput) {
            phase = Phase.OCCUPIED;
            visitStarted = time;
        } else if (phase == Phase.OCCUPIED && !occupied && !open) reset("exit_not_witnessed");
        else if (phase == Phase.OCCUPIED && open && occupied) {
            phase = Phase.OPEN;
            openedAt = time;
        } else if (phase == Phase.OPEN && !open) {
            if (!occupied && seatNs / 1_000_000L >= openedAt) phase = Phase.EXITED;
            else reset("exit_not_witnessed");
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
        if (!current(visit, edge, now, staleMs) || writer != null || relock.writingUnlock()) return false;
        return returning ? phase == Phase.LOCKED && relock.ownsLock(address) && !recovered && returnArmed
                : phase == Phase.RETURNED && owesRelock() || phase == Phase.EXITED && nearSeen;
    }

    public boolean noEntryRelockDue(long visit, long edge, long now, long staleMs, long graceMs) {
        return phase == Phase.RETURNED && owesRelock() && relock.noEntryDue(now, graceMs)
                && permits(visit, false, edge, now, staleMs);
    }

    public boolean current(long visit, long edge, long now, long staleMs) {
        return active() && visit == generation + 1 && edge == doorEdge && closed
                && BluetoothProximityDecisionGuard.fresh(lastRead, now, staleMs);
    }

    public boolean reservedReturn(Object command, long visit, long edge, long now, long staleMs) {
        return writer == command && phase == Phase.LOCKED && relock.reserved(command)
                && current(visit, edge, now, staleMs);
    }

    public boolean beginWrite(Object command, boolean unlocking, long now, long expires) {
        if (writer != null || relock.writingUnlock()) return false;
        if (unlocking && (phase != Phase.LOCKED || recovered || !returnArmed
                || !relock.beginUnlock(address, command, now, doorEdge, expires))) return false;
        writer = command;
        return true;
    }

    public void endRelock(String reason) {
        if (owesRelock() || relock.ownsLock(address)) {
            relock.clear(reason);
            reset(reason);
        }
    }

    /** Only a known unlocked reading after this visit's confirmed departure lock starts an owner return. */
    public boolean observeLock(boolean locked, boolean unlocked, boolean unlockEdgeChanged, long readAt, long now,
            JSONObject cabin, long readyEpoch, long staleMs) {
        if (owesRelock()) {
            if (relock.observeReturnState(locked, unlocked, readAt)) reset("return_ended");
            return false;
        }
        if (!relock.ownsLock(address) || writer != null || cabin == null || readyEpoch <= 0
                || !BluetoothProximityDecisionGuard.fresh(cabin.optLong("readMs", -1), now, staleMs)) return false;
        if (phase == Phase.LOCKED && locked && unlockEdgeChanged) {
            endRelock("owned_lock_changed");
            return false;
        }
        if (!unlocked || !Boolean.FALSE.equals(cabin.opt("occupied"))
                || !relock.keyReturn(address, readAt, now, cabin.optLong("readMs"), cabin.optInt("area"),
                        cabin.optLong("parkNs"), cabin.optLong("seatNs"), readyEpoch)) return false;
        if (phase == Phase.LOCKED) phase = Phase.RETURNED;
        return true;
    }

    /** Called only after a locally issued write and independent vehicle confirmation. */
    public void confirmed(Object command, long visit, boolean unlocking, boolean timedRelock, long now) {
        if (unlocking) relock.confirmedUnlock(command, now);
        if (!active() || visit != generation + 1 || command == null || writer != command) return;
        writer = null;
        if (unlocking) {
            phase = Phase.RETURNED;
        } else {
            relock.ownedLock(address, now, lastRead, doorEdge, driverArea, park, seat, ignition);
            phase = Phase.LOCKED;
            returnArmed = !timedRelock;
        }
    }

    public void discardUnconfirmedWrite(Object command) {
        relock.finishWrite(command);
        if (command != null && writer == command) reset("unconfirmed_write");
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
