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
    private String ended = "none";
    private long ranMs;
    private int heard, lastDbm;

    DepartureWindow(String address, int near) {
        this.address = address;
        this.near = near;
    }

    /** @param mayStart false while the car isn't confirmed off: a running scan goes on, a new one waits */
    boolean connected(long now, int raw, boolean mayStart) {
        if (lastRead >= 0 && (now < lastRead || now - lastRead > 5_000)) end("no_readings");
        lastRead = now;
        if (raw < -127 || raw > 20) {
            end("bad_reading");
            return false;
        }
        strongReads = raw >= near + 5 ? strongReads + 1 : 0;
        if (strongReads >= 8) scans = 0;
        if (retreat != null) {
            if (raw < near) nearSince = -1;
            else if (nearSince < 0) nearSince = now;
            if (now - started < LIMIT_MS && raw < near + 5
                    && (nearSince < 0 || now - nearSince < 3_000)) {
                ranMs = now - started;
                return true;
            }
            end(now - started < LIMIT_MS ? "returned" : "time_limit");
            lastRead = now;
        }
        if (raw >= near) {
            peak = Math.max(peak, raw);
        } else if (mayStart && peak >= near && peak - raw >= 3) {
            peak = Integer.MIN_VALUE;
            // A phone resting at the edge of Near crosses it all night: after three scans,
            // wait longer until it has really been back at the car or disconnected.
            if (lastStart >= 0 && now - lastStart < (scans < 3 ? 60_000 : 600_000)) return false;
            started = lastStart = now;
            scans++;
            retreat = new AdvertisementRetreat();
            ranMs = heard = 0;
            return true;
        }
        return false;
    }

    void advertisement(String source, long at, int dbm) {
        if (retreat != null && address.equalsIgnoreCase(source) && at >= started && at - started < LIMIT_MS) {
            retreat.sample(at, dbm);
            heard++;
            lastDbm = dbm;
        }
    }

    long disconnected(long at) {
        long result = retreat != null && at >= started && at - started < LIMIT_MS
                ? retreat.retreatAt(at) : -1;
        scans = 0;
        if (retreat != null) ranMs = at - started;
        end(result >= 0 ? "disconnected_away" : "disconnected");
        return result;
    }

    String summary(long now) {
        if (lastStart < 0) return "none";
        return (retreat != null ? "running," + (now - started) / 1000 : ended + "," + ranMs / 1000)
                + "s,heard" + heard + (heard > 0 ? "," + lastDbm : "");
    }

    void end(String reason) {
        if (retreat != null) ended = reason;
        reset();
    }

    void reset() {
        peak = Integer.MIN_VALUE;
        nearSince = lastRead = started = -1;
        retreat = null;
    }
}
