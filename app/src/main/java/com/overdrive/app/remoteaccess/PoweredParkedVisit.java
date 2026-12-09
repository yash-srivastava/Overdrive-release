package com.overdrive.app.remoteaccess;

import org.json.JSONObject;

/** One phone's witnessed driver exit. All times are monotonic and state is process-local. */
public final class PoweredParkedVisit {
    private enum Phase { WAITING, OCCUPIED, OPEN, EXITED }
    private Phase phase = Phase.WAITING;
    private long ignition, park, seat, openedAt, doorEdge, lastRead = -1;
    private int driverArea;
    private boolean ownsLock;
    private long generation;

    public void reset() {
        phase = Phase.WAITING;
        ownsLock = false;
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
        int driver = area == 1 ? 0 : 1;
        for (int i = 0; i < 6; i++) {
            if (doors[i] != 0 && (i != driver || doors[i] != 1)) {
                reset();
                return 0;
            }
        }
        boolean occupied = cabin.optBoolean("occupied");
        boolean open = doors[driver] == 1;
        if (lastRead >= 0 && (time < lastRead || time - lastRead > staleMs || readyEpoch != ignition
                || gearNs != park || area != driverArea || seatNs < seat)) reset();
        if (phase == Phase.EXITED && (occupied || open || edge != doorEdge || seatNs != seat)) reset();
        if (phase == Phase.WAITING && occupied && !open && driverInput) phase = Phase.OCCUPIED;
        else if (phase == Phase.OCCUPIED && !occupied && !open) reset();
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
        return phase == Phase.EXITED ? generation + 1 : 0;
    }

    public boolean permits(long visit, boolean returning, long edge, long now, long staleMs) {
        return current(visit, edge, now, staleMs) && ownsLock == returning;
    }

    public boolean current(long visit, long edge, long now, long staleMs) {
        return phase == Phase.EXITED && visit == generation + 1 && edge == doorEdge
                && BluetoothProximityDecisionGuard.fresh(lastRead, now, staleMs);
    }

    /** Called only for a write this visit made and the vehicle independently confirmed. */
    public void confirmed(long visit, boolean unlocking) {
        if (phase == Phase.EXITED && visit == generation + 1) {
            if (unlocking) reset();
            else ownsLock = true;
        }
    }

    public boolean sameCabin(JSONObject cabin) {
        return cabin != null && Boolean.FALSE.equals(cabin.opt("occupied"))
                && cabin.optInt("area") == driverArea && cabin.optLong("parkNs") == park
                && cabin.optLong("seatNs") == seat;
    }

    public boolean ownsLock() { return ownsLock; }

    public boolean sameIgnition(long epoch) { return ignition == epoch && epoch > 0; }
}
