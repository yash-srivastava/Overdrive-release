package com.overdrive.app.remoteaccess;

/** Connected RSSI and advertisement RSSI have different scales. */
final class AdvertisementRetreat {
    private long peakAt = -1, firstWeak = -1, lastAt = -1;
    private int peak, weakCount;
    private long dropAt = -1;

    void sample(long at, int dbm) {
        if (at <= lastAt || dbm < -127 || dbm > 0) return;
        if (peakAt < 0 || at - peakAt > 25_000 || at - lastAt > 4_000) {
            dropAt = -1;
            peakAt = at;
            peak = dbm;
        } else if (dbm > peak) {
            if (dbm - peak >= 6) dropAt = -1;
            peakAt = at;
            peak = dbm;
        }
        // Starting outside Near misses the strongest advertisements. Require a 12 dB
        // fall and a sustained weak tail that retains at least 6 dB of that decline.
        if (peak - dbm >= 12) dropAt = at;
        if (dropAt < 0 || at - dropAt > 10_000 || dbm > -95 || peak - dbm < 6) {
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
