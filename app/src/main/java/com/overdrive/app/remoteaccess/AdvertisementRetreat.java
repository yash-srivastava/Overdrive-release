package com.overdrive.app.remoteaccess;

/** One short, address-filtered scan. Advertisement and connected RSSI have different scales. */
final class AdvertisementRetreat {
    private long peakAt = -1, firstWeak = -1, lastAt = -1;
    private int peak, weakCount;

    void sample(long at, int dbm) {
        if (at <= lastAt || dbm < -127 || dbm > 0) return;
        if (peakAt < 0 || dbm > peak || at - peakAt > 25_000 || at - lastAt > 4_000) {
            peakAt = at;
            peak = dbm;
        }
        if (dbm > -95 || peak - dbm < 12) {
            weakCount = 0;
            firstWeak = -1;
        } else if (weakCount++ == 0) {
            firstWeak = at;
        }
        lastAt = at;
    }

    long retreatAt(long now) {
        return weakCount >= 3 && lastAt - firstWeak >= 2_000 && lastAt <= now
                && now - lastAt <= 2_500 ? lastAt : -1;
    }
}
