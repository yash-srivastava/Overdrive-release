package com.overdrive.app.automation;

import androidx.annotation.Nullable;

import com.overdrive.app.automation.condition.EventData;
import com.overdrive.app.automation.value.Value;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The automation signals the OverDrive Launcher's Home shows now (its Car value tiles), so core reads them exactly as
 * an automation would, and only while they show. One more way a signal is read (Invariant 2b of
 * AUTOMATION-PUBLISH-INVARIANTS): a shown key counts as referenced ({@link Automations#isEventReferenced}), so its
 * self-gated publisher runs, and {@link Automations#update} stores it while no rule is enabled (a store, never a firing:
 * the editor seed's rule). Nothing is published for the Home that isn't published for automations: no new owner.
 *
 * <p>A value is shown only once it was published while shown ({@link #read}): a value stored before, while nothing
 * listened, may be stale. Newly shown keys are seeded once from what core has now ({@link Seeder}). Every publish of a
 * shown key moves {@link #version}, so the widgets extension reads the state map only after one.
 *
 * <p>Empty (the default, and whenever the Home shows none), every hook here is one volatile read.
 */
public final class HomeSignals {
    /** Seeds newly shown keys from what core has now (the snapshot, the event sources); set by the daemon. */
    public interface Seeder {
        void seed(Set<EventData> added);
    }

    private static volatile Set<EventData> shown = Collections.emptySet();
    private static final ConcurrentHashMap<EventData, Boolean> fresh = new ConcurrentHashMap<>();
    private static final AtomicLong version = new AtomicLong();
    @Nullable private static volatile Seeder seeder;

    private HomeSignals() {}

    /** Puts the seeder in force (the daemon's, which reads the snapshot and the event sources). */
    public static void setSeeder(@Nullable Seeder s) {
        seeder = s;
    }

    /**
     * The Home shows exactly {@code next} now. Keys no longer shown lose their freshness; newly shown ones are seeded.
     * Returns the newly shown keys. Any thread; the pollers' refresh and the seed run on the caller's.
     */
    public static Set<EventData> set(Set<EventData> next) {
        Set<EventData> added;
        synchronized (HomeSignals.class) {
            Set<EventData> was = shown;
            Set<EventData> now = next == null || next.isEmpty() ? Collections.<EventData>emptySet()
                    : Collections.unmodifiableSet(new HashSet<>(next));
            if (now.equals(was)) return Collections.emptySet();
            added = new HashSet<>(now);
            added.removeAll(was);
            shown = now;
            fresh.keySet().retainAll(now);
            version.incrementAndGet();
        }
        try {
            // the self-gated pollers start, stop or change pace for the keys that came and went
            Automations.homeSignalsChanged();
        } catch (Throwable ignored) {
            // a poller refresh that failed leaves the old schedule; the next change retries
        }
        Seeder s = seeder;
        if (s != null && !added.isEmpty()) {
            try {
                s.seed(added);
            } catch (Throwable ignored) {
                // best effort: the keys still show once their publisher next speaks
            }
        }
        return added;
    }

    /** Whether the Home shows any signal now. */
    public static boolean any() {
        return !shown.isEmpty();
    }

    /** Whether the Home shows {@code key} now. */
    public static boolean shown(EventData key) {
        Set<EventData> s = shown;
        return !s.isEmpty() && key != null && s.contains(key);
    }

    /** The signals shown now (an unmodifiable copy). */
    public static Set<EventData> snapshot() {
        return shown;
    }

    /** {@link Automations#update}: {@code key}'s publisher just spoke (stored or unchanged). */
    static void published(EventData key) {
        if (!shown(key)) return;
        fresh.put(key, Boolean.TRUE);
        version.incrementAndGet();
    }

    /** Moves on every publish of a shown key and every change of the set: nothing to read while it stands still. */
    public static long version() {
        return version.get();
    }

    /**
     * Signals relayed from the app process and stored whatever reads them (Automations.publishExternalEvent's
     * forceStore): the state map always holds their latest word, so it is shown without waiting for the next change.
     */
    private static final Set<String> RELAYED = new HashSet<>(java.util.Arrays.asList("callState", "btState", "btDeviceName"));

    /**
     * The value a Home tile shows for {@code key}: the automation state's, once it was published while shown (else
     * null: not known yet; a relayed signal's at once), null when it expired, as a condition reads it.
     */
    @Nullable
    public static Value read(EventData key) {
        if (key == null || !shown(key)) return null;
        if (!fresh.containsKey(key) && !RELAYED.contains(key.getType())) return null;
        return Automations.getStateValue(key);
    }

    /** Tests: forget everything. */
    static void resetForTest() {
        synchronized (HomeSignals.class) {
            shown = Collections.emptySet();
            fresh.clear();
            version.set(0L);
        }
        seeder = null;
    }
}
