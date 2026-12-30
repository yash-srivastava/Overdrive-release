package com.overdrive.app.keygrab;

import java.util.HashSet;
import java.util.Set;

/**
 * What the grab loop does with one key event, so Android never sees a DOWN without its UP.
 * Read thread only. Times are monotonic milliseconds (the evdev clock set at open).
 *
 * <ul>
 *   <li>Events stamped before the grab reached Android directly: dropped, never doubled.</li>
 *   <li>A DOWN or repeat older than {@link #MAX_AGE_MS} (the loop was held up) is dropped, so a
 *       press can't fire seconds late; its UP is dropped with it.</li>
 *   <li>A key that is not bound is passed without asking the app.</li>
 *   <li>Once a DOWN was forwarded, its repeats and UP are always forwarded, whatever the app
 *       answers later. The app is still told (it keeps gesture state), but can't strand the key.</li>
 *   <li>A DOWN the app consumed: its repeats and UP never reach Android, whatever the app
 *       answers or if it answers too late. The app is still told, so its gesture state sees the UP.</li>
 *   <li>An UP or repeat with no DOWN seen (pressed before the grab): forwarded.</li>
 * </ul>
 */
final class KeyFlow {

    static final long MAX_AGE_MS = 300;

    enum Verdict {
        /** Write to the clone, don't ask the app. */
        FORWARD,
        /** Write to the clone, and tell the app (its answer is ignored). */
        TELL_AND_FORWARD,
        /** Ask the app; forward only if it passes. */
        ASK,
        /** Tell the app (its answer is ignored), don't write to the clone. */
        TELL,
        /** Neither. */
        DROP
    }

    private final long grabAtMs;
    /** Raw codes whose DOWN reached Android. */
    private final Set<Integer> forwarded = new HashSet<>();
    /** Raw codes whose DOWN the app consumed. */
    private final Set<Integer> consumed = new HashSet<>();
    /** Raw codes whose DOWN was dropped (too old). */
    private final Set<Integer> dropped = new HashSet<>();
    /** Raw codes whose DOWN the app was asked about. */
    private final Set<Integer> asked = new HashSet<>();

    KeyFlow(long grabAtMs) { this.grabAtMs = grabAtMs; }

    /** What to do with this event. {@code bound}: the key has an enabled binding. */
    Verdict decide(int raw, int value, long eventMs, long nowMs, boolean bound) {
        if (eventMs < grabAtMs) return Verdict.DROP;
        boolean stale = nowMs - eventMs > MAX_AGE_MS;
        if (value == 1) {
            if (stale) return Verdict.DROP;
            return bound ? Verdict.ASK : Verdict.FORWARD;
        }
        if (forwarded.contains(raw)) return asked.contains(raw) ? Verdict.TELL_AND_FORWARD : Verdict.FORWARD;
        if (dropped.contains(raw)) return Verdict.DROP;
        if (consumed.contains(raw)) return value == 2 && stale ? Verdict.DROP : Verdict.TELL;
        return Verdict.FORWARD;
    }

    /** Records what happened to the event, after {@link #decide}. */
    void done(int raw, int value, Verdict verdict, boolean wasForwarded) {
        if (value == 1) {
            forwarded.remove(raw);
            consumed.remove(raw);
            dropped.remove(raw);
            asked.remove(raw);
            if (verdict == Verdict.DROP) dropped.add(raw);
            else if (wasForwarded) forwarded.add(raw);
            else consumed.add(raw);
            if (verdict == Verdict.ASK) asked.add(raw);
        } else if (value == 0) {
            forwarded.remove(raw);
            consumed.remove(raw);
            dropped.remove(raw);
            asked.remove(raw);
        }
    }

    /** Keys whose DOWN reached Android and whose UP has not yet (for the end of a session). */
    Set<Integer> forwardedDown() { return new HashSet<>(forwarded); }
}
