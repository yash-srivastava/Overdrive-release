package com.overdrive.app.byd;

import com.overdrive.app.diagnostics.VehicleTrace;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicIntegerArray;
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
 * <p>On-change trust. The car pushes these signals when they change, on BydEvents, as feature events on
 * the daemon's generic listeners. While a signal is trusted, its newest sample (pushed or read) stands
 * for the car's value for up to {@link #PUSH_HOLD_MS} whatever a poller's own maxAgeMs, and past that
 * one live read confirms it: a car standing still is read about once a second, not at each poller's
 * rate. A signal is trusted
 * <ul>
 *   <li>from the start when a change it missed costs at most one late value ({@link #trustedFromStart}:
 *   the speed, the fogs, the reversing lamp, the DRL);</li>
 *   <li>once its device has delivered any event, or it was pushed itself, when a short change matters
 *   (the brake pedal, the stop lamp, the beams, the turn lamps: a tap shorter than the hold would go
 *   unseen if the car pushed nothing);</li>
 *   <li>never for the power and the gear (no pushes).</li>
 * </ul>
 * A live read taken at least {@link #PUSH_HOLD_MS} after the sample before it that disagrees with it
 * means a change went unpushed: that signal is polled at each poller's own rate until its next push.
 * Nothing is trusted while the SDK's queue runs later than {@link #MAX_PUSH_DELAY_MS} (pushes are old
 * when they land; a push is stamped as observed when it was queued). When the queue is dropped
 * ({@link #forgetPushes}) every sample is read again and the devices must deliver again.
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

    /** The devices whose events feed the signals. */
    static final int SPEED_DEVICE = 0;
    static final int LIGHT_DEVICE = 1;
    private static final int DEVICES = 2;

    /** How long a sample stands for the car's value without another push or a confirming read. */
    static final long PUSH_HOLD_MS = 1_000L;
    /** An SDK queue later than this makes pushes too old to stand for the car's values. */
    static final long MAX_PUSH_DELAY_MS = 250L;
    /** The summary's window. */
    static final long SUMMARY_MS = 60_000L;

    private static final String[] NAMES = {"speed", "brake", "power", "gear", "turn", "stop", "low", "high",
            "fogF", "fogR", "reverse", "drl"};
    private static final String[] DEVICE_NAMES = {"speed device", "light device"};

    private static final int NEVER = 0;
    private static final int FROM_START = 1;
    private static final int WITH_DEVICE = 2;
    /** Each signal's trust (see the class doc) and its device. */
    private static final int[] TRUST = {FROM_START, WITH_DEVICE, NEVER, NEVER, WITH_DEVICE, WITH_DEVICE,
            WITH_DEVICE, WITH_DEVICE, FROM_START, FROM_START, FROM_START, FROM_START};
    private static final int[] DEVICE_OF = {SPEED_DEVICE, SPEED_DEVICE, -1, -1, LIGHT_DEVICE, LIGHT_DEVICE,
            LIGHT_DEVICE, LIGHT_DEVICE, LIGHT_DEVICE, LIGHT_DEVICE, LIGHT_DEVICE, LIGHT_DEVICE};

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

    private final AtomicReferenceArray<Sample> slots = new AtomicReferenceArray<>(COUNT);
    // 1 once a read disagreed with a held sample (a change went unpushed), until the signal's next push.
    private final AtomicIntegerArray revoked = new AtomicIntegerArray(COUNT);
    // 1 once the signal was pushed itself, until the queue is dropped.
    private final AtomicIntegerArray pushedSinceDrop = new AtomicIntegerArray(COUNT);
    // 1 once the device delivered any event, until the queue is dropped.
    private final AtomicIntegerArray deviceDelivers = new AtomicIntegerArray(DEVICES);
    // The window's counts: pushes taken, live reads offered, readings served without a read, device events.
    private final AtomicLongArray pushes = new AtomicLongArray(COUNT);
    private final AtomicLongArray reads = new AtomicLongArray(COUNT);
    private final AtomicLongArray served = new AtomicLongArray(COUNT);
    private final AtomicLongArray deviceEvents = new AtomicLongArray(DEVICES);
    private final EventIds[] eventIds = {new EventIds(), new EventIds()};
    private final LongSupplier elapsedMs;
    private final LongSupplier pushDelayMs;
    private long windowStartMs = Long.MIN_VALUE; // guarded by this

    VehicleSignalHub(LongSupplier elapsedMs) {
        this(elapsedMs, () -> 0L);
    }

    /** [pushDelayMs]: how late the SDK's event queue delivers now (BydDispatchWatch). */
    VehicleSignalHub(LongSupplier elapsedMs, LongSupplier pushDelayMs) {
        this.elapsedMs = elapsedMs;
        this.pushDelayMs = pushDelayMs;
    }

    long now() {
        return elapsedMs.getAsLong();
    }

    /** Whether a change of [signal] that the car did not push costs at most one late value. */
    static boolean trustedFromStart(int signal) {
        return TRUST[signal] == FROM_START;
    }

    /** Records a live reading observed at [observedAtMs] (taken before the read began); an older one never replaces a newer. */
    void offer(int signal, double value, double unit, long observedAtMs) {
        if (!Double.isFinite(value)) return;
        reads.incrementAndGet(signal);
        Sample previous = store(signal, new Sample(value, unit, observedAtMs));
        if (previous != null && TRUST[signal] != NEVER
                && observedAtMs - previous.observedAtMs >= PUSH_HOLD_MS
                && (Double.compare(previous.unit, unit) != 0 || Double.compare(previous.value, value) != 0)) {
            // The car changed and no push said so: back to the pollers' own reads until its next push.
            revoked.set(signal, 1);
        }
    }

    /** Records an SDK push of [signal], delivered now: observed when it was queued. */
    void push(int signal, double value, double unit) {
        if (!Double.isFinite(value)) return;
        long delay = Math.max(0L, pushDelayMs.getAsLong());
        long observedAtMs = now() - delay;
        pushes.incrementAndGet(signal);
        store(signal, new Sample(value, unit, observedAtMs));
        pushedSinceDrop.set(signal, 1);
        revoked.set(signal, 0);
        int device = DEVICE_OF[signal];
        if (device >= 0) deviceDelivers.set(device, 1);
    }

    /** [device] delivered an event with feature [id] (any id: it shows that its events reach this process). */
    void deviceEvent(int device, int id) {
        deviceEvents.incrementAndGet(device);
        deviceDelivers.set(device, 1);
        eventIds[device].note(id);
    }

    /** The SDK dropped its queued events: every sample is read again, and the devices must deliver again. */
    void forgetPushes() {
        for (int i = 0; i < COUNT; i++) {
            pushedSinceDrop.set(i, 0);
            slots.set(i, null);
        }
        for (int d = 0; d < DEVICES; d++) deviceDelivers.set(d, 0);
    }

    /** Whether [signal]'s samples stand for the car's for {@link #PUSH_HOLD_MS} now. */
    boolean pushFed(int signal) {
        if (TRUST[signal] == NEVER || revoked.get(signal) != 0) return false;
        if (pushDelayMs.getAsLong() > MAX_PUSH_DELAY_MS) return false;
        if (TRUST[signal] == FROM_START) return true;
        return pushedSinceDrop.get(signal) != 0 || deviceDelivers.get(DEVICE_OF[signal]) != 0;
    }

    /**
     * The shared reading, or NaN when there is none in this unit at most maxAgeMs old, or at most
     * {@link #PUSH_HOLD_MS} old while the signal is trusted.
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
     * Every {@link #SUMMARY_MS}: what the window saw, or null before the window ends and for a window in which nothing
     * was read, served, pushed or delivered. Zeros are shown, so a car that pushes nothing says so:
     * "Vehicle signals, 60 s: speed device 0 events, light device 12 events (ids 26976x12); pushed/read/served:
     * speed 0/61/539, brake 0/600/0 (polled), ...". "(polled)" marks a signal not trusted at the end of the window.
     */
    String summaryIfDue() {
        long now = now();
        synchronized (this) {
            if (windowStartMs == Long.MIN_VALUE || now < windowStartMs) {
                windowStartMs = now;
                return null;
            }
            if (now - windowStartMs < SUMMARY_MS) return null;
            long secs = (now - windowStartMs) / 1000L;
            windowStartMs = now;
            return drain(secs);
        }
    }

    private String drain(long secs) {
        boolean any = false;
        StringBuilder devices = new StringBuilder();
        for (int d = 0; d < DEVICES; d++) {
            long n = deviceEvents.getAndSet(d, 0L);
            String ids = eventIds[d].drain();
            any |= n > 0;
            if (devices.length() > 0) devices.append(", ");
            devices.append(DEVICE_NAMES[d]).append(' ').append(n).append(n == 1 ? " event" : " events");
            if (!ids.isEmpty()) devices.append(" (ids ").append(ids).append(')');
        }
        long totalPushed = 0, totalRead = 0, totalServed = 0;
        StringBuilder signals = new StringBuilder();
        for (int i = 0; i < COUNT; i++) {
            long p = pushes.getAndSet(i, 0L);
            long r = reads.getAndSet(i, 0L);
            long s = served.getAndSet(i, 0L);
            totalPushed += p;
            totalRead += r;
            totalServed += s;
            if (p == 0 && r == 0 && s == 0) continue;
            any = true;
            if (signals.length() > 0) signals.append(", ");
            signals.append(String.format(Locale.ROOT, "%s %d/%d/%d%s", NAMES[i], p, r, s, pushFed(i) ? "" : " (polled)"));
        }
        VehicleTrace.signals(secs, totalPushed, totalRead, totalServed);
        if (!any) return null;
        return "Vehicle signals, " + secs + " s: " + devices + "; pushed/read/served: "
                + (signals.length() == 0 ? "none" : signals);
    }

    private Sample store(int signal, Sample next) {
        while (true) {
            Sample current = slots.get(signal);
            if (current != null && current.observedAtMs > next.observedAtMs) return current;
            if (slots.compareAndSet(signal, current, next)) return current;
        }
    }

    /** The first few feature ids a device delivered in the window, with their counts, for the summary. */
    private static final class EventIds {
        private static final int KEEP = 6;
        private final int[] ids = new int[KEEP];
        private final int[] counts = new int[KEEP];
        private int size;
        private int others;

        synchronized void note(int id) {
            for (int i = 0; i < size; i++) {
                if (ids[i] == id) {
                    counts[i]++;
                    return;
                }
            }
            if (size < KEEP) {
                ids[size] = id;
                counts[size++] = 1;
            } else {
                others++;
            }
        }

        synchronized String drain() {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < size; i++) {
                if (b.length() > 0) b.append(' ');
                b.append(ids[i]).append('x').append(counts[i]);
            }
            if (others > 0) b.append(b.length() > 0 ? " " : "").append("+").append(others);
            size = 0;
            others = 0;
            return b.toString();
        }
    }
}
