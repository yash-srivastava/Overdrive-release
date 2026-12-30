package com.overdrive.app.launcher;

/** Tracks the 60-second absence window for one package. */
final class PackageMissingTracker {
    private final long graceMs;
    private long missingSince = -1L;

    PackageMissingTracker(long graceMs) {
        this.graceMs = Math.max(0L, graceMs);
    }

    void observe(boolean installed, long nowMs) {
        if (installed) missingSince = -1L;
        else if (missingSince < 0L) missingSince = nowMs;
    }

    boolean isExpired(long nowMs) {
        return missingSince >= 0L && nowMs - missingSince >= graceMs;
    }
}
