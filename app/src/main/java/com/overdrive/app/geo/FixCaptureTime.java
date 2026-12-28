package com.overdrive.app.geo;

import android.location.LocationManager;
import android.os.SystemClock;

/**
 * A GNSS fix's capture time on the boot clock (elapsedRealtime). Some head units stamp GNSS fixes on the
 * uptime clock, which stops in deep sleep; read as boot-clock times, their live fixes look as old as the
 * time slept since boot.
 */
public final class FixCaptureTime {

    /** A fix this close to now, by its own UTC time and by the uptime clock, is live. */
    static final long LIVE_MS = 30_000L;
    /** Clock read order and truncation: an uptime stamp may read this far ahead of the uptime clock. */
    static final long SLACK_MS = 2_000L;
    /** The fix's UTC age and its uptime-clock age agree this closely when the stamp is on the uptime clock. */
    static final long AGREE_MS = 10_000L;
    /** Under this much sleep since boot, a boot-clock stamp of a live fix can read as an uptime stamp. */
    static final long MIN_SLEEP_MS = 2 * LIVE_MS;

    /** Time slept since boot, ms; moves only with a real sleep, so one fix always maps to one time. -1 = unread. */
    private static volatile long slept = -1L;

    private FixCaptureTime() {}

    /** {@code stampMs} (the fix's elapsed stamp, ms) on the boot clock; 0 stays 0. */
    public static long onBootClock(String provider, long stampMs, long fixUtcMs) {
        long boot = SystemClock.elapsedRealtime();
        long s = nextSlept(slept, boot - SystemClock.uptimeMillis());
        slept = s;
        return onBootClock(provider, stampMs, fixUtcMs, boot, s, System.currentTimeMillis());
    }

    /** The sleep total to use: the cached one unless the clocks moved apart by more than read wobble. */
    static long nextSlept(long cachedMs, long liveMs) {
        return cachedMs < 0L || Math.abs(liveMs - cachedMs) > SLACK_MS ? liveMs : cachedMs;
    }

    /**
     * A GNSS stamp is moved over from the uptime clock only when the unit has slept and the fix is live,
     * with its UTC age and uptime-clock age in agreement; anything else is returned unchanged.
     */
    static long onBootClock(String provider, long stampMs, long fixUtcMs, long nowBootMs, long sleptMs,
                            long nowWallMs) {
        if (!LocationManager.GPS_PROVIDER.equals(provider)) return stampMs;
        if (stampMs <= 0L || fixUtcMs <= 0L || sleptMs < MIN_SLEEP_MS) return stampMs;
        long utcAge = nowWallMs - fixUtcMs;
        long uptimeAge = nowBootMs - sleptMs - stampMs;
        if (Math.abs(utcAge) > LIVE_MS || uptimeAge < -SLACK_MS || uptimeAge > LIVE_MS
                || Math.abs(utcAge - uptimeAge) > AGREE_MS) {
            return stampMs;
        }
        return Math.min(stampMs + sleptMs, nowBootMs);
    }
}
