package com.overdrive.app.byd;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;

/**
 * The newest DiLink 3/4 SDK reading of selected vehicle signals, from any live read or SDK push. A
 * poller that accepts a value up to maxAgeMs old reuses it instead of making its own binder call; a
 * miss means "read directly", exactly as before. Nothing here blocks or reads the car, so a stuck
 * getter only ever holds the caller that made it. Each value carries the unit factor it was converted
 * with, and a value converted under another factor is never served.
 *
 * <p>Pushes. The SDK pushes these signals when they change, on BydEvents, as feature events on the
 * daemon's generic listeners. Once a signal's push has arrived ({@link #push}), its value is the
 * car's until the next one, so it is served for up to {@link #PUSH_HOLD_MS} whatever a poller's own
 * maxAgeMs: one live read in that time confirms it. A signal is not push-fed until its first push
 * (the car may never send it), while the SDK's queue runs later than {@link #MAX_PUSH_DELAY_MS} (its
 * pushes are old when they land), after the queue was dropped ({@link #forgetPushes}), or once a
 * live read taken at least {@link #PUSH_HOLD_MS} after the last sample disagrees with it (a change
 * went unpushed); it is push-fed again with its next push. A push is stamped as observed when it was
 * queued, its delivery delay before the time it ran.
 */
final class VehicleSignalHub {
    static final int SPEED_KMH = 0;
    static final int BRAKE_PERCENT = 1;
    static final int ENGINE_POWER_KW = 2;
    static final int GEAR = 3;
    /** Raw registers of the light device, as its getters return them. */
    static final int TURN_FLASH = 4;
    static final int STOP_LAMP = 5;
    static final int LOW_BEAM = 6;
    static final int HIGH_BEAM = 7;
    static final int FRONT_FOG = 8;
    static final int REAR_FOG = 9;
    static final int REVERSE_LAMP = 10;
    static final int DRL = 11;
    static final int COUNT = 12;

    /** How long a pushed value stands for the car's without another push or a confirming read. */
    static final long PUSH_HOLD_MS = 1_000L;
    /** An SDK queue later than this makes pushes too old to stand for the car's values. */
    static final long MAX_PUSH_DELAY_MS = 250L;

    private static final String[] NAMES = {"speed", "brake", "power", "gear", "turn", "stop", "low", "high",
            "fogF", "fogR", "reverse", "drl"};

    private static final class Sample {
        final double value;
        final double unit;
        final long observedAtMs;

        Sample(double value, double unit, long observedAtMs) {
            this.value = value;
            this.unit = unit;
            this.observedAtMs = observedAtMs;
        }
    }

    private static final long NOT_PUSHED = Long.MIN_VALUE;

    private final AtomicReferenceArray<Sample> slots = new AtomicReferenceArray<>(COUNT);
    // When each signal's last push was observed while it is push-fed, else NOT_PUSHED.
    private final AtomicLongArray pushFedSinceMs = new AtomicLongArray(COUNT);
    // Since the last summary: pushes taken, live reads offered, and readings served without a read.
    private final AtomicLongArray pushes = new AtomicLongArray(COUNT);
    private final AtomicLongArray reads = new AtomicLongArray(COUNT);
    private final AtomicLongArray served = new AtomicLongArray(COUNT);
    private final LongSupplier elapsedMs;
    private final LongSupplier pushDelayMs;

    VehicleSignalHub(LongSupplier elapsedMs) {
        this(elapsedMs, () -> 0L);
    }

    /** [pushDelayMs]: how late the SDK's event queue delivers now (BydDispatchWatch). */
    VehicleSignalHub(LongSupplier elapsedMs, LongSupplier pushDelayMs) {
        this.elapsedMs = elapsedMs;
        this.pushDelayMs = pushDelayMs;
        for (int i = 0; i < COUNT; i++) pushFedSinceMs.set(i, NOT_PUSHED);
    }

    long now() {
        return elapsedMs.getAsLong();
    }

    /** Records a live reading observed at [observedAtMs] (taken before the read began); an older one never replaces a newer. */
    void offer(int signal, double value, double unit, long observedAtMs) {
        if (!Double.isFinite(value)) return;
        reads.incrementAndGet(signal);
        Sample previous = store(signal, new Sample(value, unit, observedAtMs));
        if (previous != null && pushFedSinceMs.get(signal) != NOT_PUSHED
                && observedAtMs - previous.observedAtMs >= PUSH_HOLD_MS
                && (Double.compare(previous.unit, unit) != 0 || Double.compare(previous.value, value) != 0)) {
            // The car changed and no push said so: back to the pollers' own reads until its next push.
            pushFedSinceMs.set(signal, NOT_PUSHED);
        }
    }

    /** Records an SDK push of [signal], delivered now: observed when it was queued. */
    void push(int signal, double value, double unit) {
        if (!Double.isFinite(value)) return;
        long delay = Math.max(0L, pushDelayMs.getAsLong());
        long observedAtMs = now() - delay;
        pushes.incrementAndGet(signal);
        store(signal, new Sample(value, unit, observedAtMs));
        pushFedSinceMs.set(signal, observedAtMs);
    }

    /** The SDK dropped its queued events: pushes may have been lost, so none stands until the next. */
    void forgetPushes() {
        for (int i = 0; i < COUNT; i++) pushFedSinceMs.set(i, NOT_PUSHED);
    }

    /** Whether [signal] is fed by pushes now. */
    boolean pushFed(int signal) {
        return pushFedSinceMs.get(signal) != NOT_PUSHED && pushDelayMs.getAsLong() <= MAX_PUSH_DELAY_MS;
    }

    /**
     * The shared reading, or NaN when there is none in this unit at most maxAgeMs old, or at most
     * {@link #PUSH_HOLD_MS} old while the signal is push-fed.
     */
    double fresh(int signal, double unit, long maxAgeMs) {
        Sample s = slots.get(signal);
        if (s == null || Double.compare(s.unit, unit) != 0) return Double.NaN;
        long limit = pushFed(signal) ? Math.max(maxAgeMs, PUSH_HOLD_MS) : maxAgeMs;
        long age = now() - s.observedAtMs;
        if (age < 0 || age > limit) return Double.NaN;
        served.incrementAndGet(signal);
        return s.value;
    }

    /**
     * Pushes, live reads and readings served from here since the last call, for the signals that
     * had any ("speed 812p/9r/1203s"), or null when none had. Resets the counts.
     */
    String drainSummary() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < COUNT; i++) {
            long p = pushes.getAndSet(i, 0L);
            long r = reads.getAndSet(i, 0L);
            long s = served.getAndSet(i, 0L);
            if (p == 0 && r == 0 && s == 0) continue;
            if (b.length() > 0) b.append(", ");
            b.append(String.format(Locale.ROOT, "%s %dp/%dr/%ds%s", NAMES[i], p, r, s, pushFed(i) ? "" : " (polled)"));
        }
        return b.length() == 0 ? null : b.toString();
    }

    private Sample store(int signal, Sample next) {
        while (true) {
            Sample current = slots.get(signal);
            if (current != null && current.observedAtMs > next.observedAtMs) return current;
            if (slots.compareAndSet(signal, current, next)) return current;
        }
    }
}
