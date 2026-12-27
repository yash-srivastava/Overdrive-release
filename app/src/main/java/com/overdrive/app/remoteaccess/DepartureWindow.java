package com.overdrive.app.remoteaccess;

/** One parked phone. A Near visit arms the next outward crossing without running the radio. */
final class DepartureWindow {
    static final long LIMIT_MS = 45_000;
    private final String address;
    private final int near;
    private int peak = Integer.MIN_VALUE;
    private long started = -1, nearSince = -1, lastStart = -1, lastRead = -1;
    private int scans, strongReads;
    private AdvertisementRetreat retreat;

    DepartureWindow(String address, int near) {
        this.address = address;
        this.near = near;
    }

    boolean connected(long now, int raw) {
        if (lastRead >= 0 && (now < lastRead || now - lastRead > 5_000)) reset();
        lastRead = now;
        if (raw < -127 || raw > 20) {
            reset();
            return false;
        }
        strongReads = raw >= near + 5 ? strongReads + 1 : 0;
        if (strongReads >= 8) scans = 0;
        if (retreat != null) {
            if (raw < near) nearSince = -1;
            else if (nearSince < 0) nearSince = now;
            if (now - started < LIMIT_MS && raw < near + 5
                    && (nearSince < 0 || now - nearSince < 3_000)) return true;
            reset();
        }
        if (raw >= near) {
            peak = Math.max(peak, raw);
        } else if (peak >= near && peak - raw >= 3) {
            peak = Integer.MIN_VALUE;
            // A phone resting at the edge of Near crosses it all night: after three scans,
            // wait longer until it has really been back at the car or disconnected.
            if (lastStart >= 0 && now - lastStart < (scans < 3 ? 60_000 : 600_000)) return false;
            started = lastStart = now;
            scans++;
            retreat = new AdvertisementRetreat();
            return true;
        }
        return false;
    }

    void advertisement(String source, long at, int dbm) {
        if (retreat != null && address.equalsIgnoreCase(source) && at >= started && at - started < LIMIT_MS)
            retreat.sample(at, dbm);
    }

    long disconnected(long at) {
        long result = retreat != null && at >= started && at - started < LIMIT_MS
                ? retreat.retreatAt(at) : -1;
        scans = 0;
        reset();
        return result;
    }

    void reset() {
        peak = Integer.MIN_VALUE;
        nearSince = lastRead = started = -1;
        retreat = null;
    }
}
