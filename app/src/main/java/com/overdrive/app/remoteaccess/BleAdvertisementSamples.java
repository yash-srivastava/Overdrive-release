package com.overdrive.app.remoteaccess;

/** Request-local diagnostic samples; never used as trusted phone evidence. */
final class BleAdvertisementSamples {
    private final long startNanos;
    private final long endNanos;
    private long latestNanos = -1;
    private int count;
    private int latest;
    private boolean failed;
    private boolean closed;

    BleAdvertisementSamples(long startNanos, long endNanos) {
        this.startNanos = startNanos;
        this.endNanos = endNanos;
    }

    synchronized void add(long timestampNanos, int rssi) {
        if (closed || failed || timestampNanos < startNanos || timestampNanos > endNanos
                || rssi < -127 || rssi > 20) return;
        count++;
        if (timestampNanos >= latestNanos) {
            latestNanos = timestampNanos;
            latest = rssi;
        }
    }

    synchronized void fail() {
        if (!closed) failed = true;
    }

    synchronized Result finish() {
        closed = true;
        return new Result(failed, failed ? 0 : count, failed || count == 0 ? null : latest);
    }

    static final class Result {
        final boolean failed;
        final int count;
        final Integer latestRssi;

        Result(boolean failed, int count, Integer latestRssi) {
            this.failed = failed;
            this.count = count;
            this.latestRssi = latestRssi;
        }
    }
}
