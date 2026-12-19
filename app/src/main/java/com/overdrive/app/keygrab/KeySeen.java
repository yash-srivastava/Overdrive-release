package com.overdrive.app.keygrab;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Which forwarded key events the dispatcher already saw through {@link KeyGrabBridge}, so the
 * a11y filter gives each forwarded event to the hidden Service Mode exit watch exactly once:
 * the events the bridge ran are skipped there, every other one (an unbound key the daemon passed
 * alone, or one forwarded while the app was away or too late) is watched there.
 *
 * <p>A mark is taken by the matching forwarded event; one that is never taken (the forward was
 * lost) expires after {@link #WINDOW_MS}, so it can't hide a later press.
 */
final class KeySeen {

    static final long WINDOW_MS = 1000;

    /** Key code to whether its current DOWN was passed (forwarded). */
    private final ConcurrentHashMap<Integer, Boolean> passed = new ConcurrentHashMap<>();
    /** Event (code, DOWN/repeat/UP) to when the dispatcher saw it. */
    private final ConcurrentHashMap<Integer, Long> seen = new ConcurrentHashMap<>();

    private static int slot(int code, boolean down, int repeat) {
        return code * 3 + (!down ? 2 : repeat > 0 ? 1 : 0);
    }

    /** The bridge decided a DOWN: forwarded when the app passed it or didn't answer in time. */
    void downDecided(int code, boolean forwarded) {
        passed.put(code, forwarded);
    }

    /** Whether the key's current DOWN was forwarded, so its repeats and UP are too (KeyFlow). */
    boolean downPassed(int code) {
        Boolean p = passed.get(code);
        return p != null && p;
    }

    /** The key's UP was handed to the dispatcher; the next press decides again. */
    void downEnded(int code) {
        passed.remove(code);
    }

    /** The dispatcher saw this event, and its copy will be forwarded. */
    void mark(int code, boolean down, int repeat, long nowMs) {
        seen.put(slot(code, down, repeat), nowMs);
    }

    /** True once for a forwarded event the dispatcher already saw (within the window). */
    boolean take(int code, boolean down, int repeat, long nowMs) {
        Long at = seen.remove(slot(code, down, repeat));
        return at != null && nowMs - at <= WINDOW_MS;
    }
}
