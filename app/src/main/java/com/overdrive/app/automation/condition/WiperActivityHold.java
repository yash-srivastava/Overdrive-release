package com.overdrive.app.automation.condition;

import java.util.function.LongSupplier;

/**
 * Wipers Active from the wiper motor reading, which stops between the strokes of intermittent and automatic wiping:
 * raw, it read off and on again with every stroke (on 1.5-2 s, off 1.5-15 s in the field), so a rule with an else
 * branch ran both branches every few seconds. Held here, it is active from the first stroke until the wipers have
 * been still for {@link #STILL_MS}. Any thread.
 */
final class WiperActivityHold {
    /** How long the wipers must stay still after the last active reading to count as stopped. */
    static final long STILL_MS = 30_000L;

    private final LongSupplier clock;
    private boolean active;
    private long lastActiveMs;

    WiperActivityHold(LongSupplier clock) {
        this.clock = clock;
    }

    /** The held reading for a raw one: 1 moving, 0 still; anything else (unavailable) passes through unchanged. */
    synchronized int next(int raw) {
        if (raw == 1) {
            active = true;
            lastActiveMs = clock.getAsLong();
            return 1;
        }
        if (raw != 0) return raw;
        if (active && clock.getAsLong() - lastActiveMs >= STILL_MS) active = false;
        return active ? 1 : 0;
    }
}
