package com.overdrive.app.rails.widgets;

import androidx.annotation.Nullable;

import com.overdrive.app.automation.condition.EventData;
import com.overdrive.glasskit.car.CarSignals;
import com.overdrive.rails.widgets.WidgetsContract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Car values (WidgetsContract 8): the readings of the catalog keys ({@link CarSignals}) the launchers' Homes show that
 * only core has, read once each however many tiles show them, and sent as changes (WidgetsState.SECTION_VALUES).
 *
 * <p>Two kinds of key: an automation reading ({@link CarSignals.Signal#auto}), read from the automation state exactly as
 * a condition reads it once its publisher spoke while shown ({@link com.overdrive.app.automation.HomeSignals}: the key
 * joins the Home's set, so its self-gated publisher runs and stores it); and a Widget Builder core reading (the pedals
 * and motors, RoadSense's hazard, the terrain: WidgetsContract.signalGroup), read with the builder's values for the
 * asked groups only, once a second. The state is read only after a publish ({@link Source#version}), and every
 * {@link #RECHECK_MS} for readings that expire. With no key asked nothing is read, nothing is registered.
 *
 * <p>Worker thread only (the widgets extension's), but [Source.show] may hand the set to another thread.
 */
final class CarValues {
    /** Where readings come from: the daemon's ({@link #DAEMON}) or a test's. */
    interface Source {
        /** The Widget Builder's values for the asked groups (CustomWidgetsApiHandler.homeValues). */
        Map<String, ?> builder(boolean pedals, boolean road, boolean terrain);

        /** An automation reading's raw value (an Integer, a String, …) as the Home may show it, or null. */
        @Nullable Object automation(EventData address);

        /** Moves whenever a shown reading was published (nothing to read while it stands still). */
        long version();

        /** The automation readings the Home shows now; may run later, on another thread. */
        void show(Set<EventData> addresses);

        /** The address of an automation reading, or null when it doesn't parse. */
        @Nullable EventData address(String auto);
    }

    /** Readings that can expire (and expiring is no publish) are read again this often while shown. */
    static final long RECHECK_MS = 30_000L;
    /** The builder's core readings while shown: once a second (WidgetsHost's tick). */
    static final long BUILDER_MS = 1_000L;

    private final Source src;

    // the union of the keys asked, and what they read
    private String[] keys = new String[0];
    private final LinkedHashMap<String, EventData> autoKeys = new LinkedHashMap<>();
    private final ArrayList<String> builderKeys = new ArrayList<>();
    private int builderGroups;

    // what was sent last, per key (a null value is "no reading")
    private final HashMap<String, Object> current = new HashMap<>();
    private boolean fullDue;
    private long readVersion = Long.MIN_VALUE;
    private long readAt;
    private long builderAt;
    private int controls;

    CarValues(Source src) {
        this.src = src;
    }

    /** Whether any key is asked, or the empty set still has to go out once. */
    boolean active() {
        return keys.length > 0 || fullDue;
    }

    /** The keys asked now. */
    String[] keys() {
        return keys;
    }

    /** The automation readings asked now (tests). */
    Set<EventData> addresses() {
        return Collections.unmodifiableSet(new HashSet<>(autoKeys.values()));
    }

    /** The builder groups asked now (WidgetsContract.INTEREST_SIGNALS_*). */
    int builderGroups() {
        return builderGroups;
    }

    /**
     * The keys every launcher asks for together ({@code union}, deduplicated, valid). Only core's own readings are
     * kept (a key the launcher computes itself, or one this core doesn't know, is ignored). True when it changed: the
     * next {@link #poll} sends the whole set.
     */
    boolean setKeys(String[] union) {
        LinkedHashMap<String, EventData> autos = new LinkedHashMap<>();
        ArrayList<String> builders = new ArrayList<>();
        ArrayList<String> kept = new ArrayList<>();
        int groups = 0;
        for (String k : union == null ? new String[0] : union) {
            CarSignals.Signal s = CarSignals.INSTANCE.of(k);
            if (s == null || s.getSource() != CarSignals.Source.CORE || kept.contains(k)) continue;
            int g = WidgetsContract.signalGroup(k);
            if (g != 0) {
                builders.add(k);
                groups |= g;
                kept.add(k);
                continue;
            }
            EventData a = s.getAuto() != null ? src.address(s.getAuto()) : null;
            if (a == null) continue;
            autos.put(k, a);
            kept.add(k);
        }
        String[] next = kept.toArray(new String[0]);
        if (Arrays.equals(next, keys)) return false;
        boolean addressesChanged = !new HashSet<>(autos.values()).equals(new HashSet<>(autoKeys.values()));
        keys = next;
        autoKeys.clear();
        autoKeys.putAll(autos);
        builderKeys.clear();
        builderKeys.addAll(builders);
        builderGroups = groups;
        current.keySet().retainAll(kept);
        fullDue = true;
        readVersion = Long.MIN_VALUE;
        builderAt = 0L;
        if (addressesChanged) src.show(new HashSet<>(autos.values()));
        return true;
    }

    /** The controls' counter the section carries (WidgetsState.valuesControls); a move sends a section. */
    void setControls(int version) {
        if (version == controls) return;
        controls = version;
        fullDue = true;
    }

    int controls() {
        return controls;
    }

    /**
     * Reads what is due at uptime {@code now} ({@code debug}: the emulator's scripted car instead, every time) and
     * returns the readings that changed since the last call, or null when none did and no whole set is due. After a
     * non-null return, {@link #takeFull} says whether it is the whole set.
     */
    @Nullable
    Map<String, Object> poll(long now, @Nullable DebugCarHooks debug) {
        if (keys.length == 0) {
            if (!fullDue) return null;
            current.clear();
            return new LinkedHashMap<>();
        }
        LinkedHashMap<String, Object> read = new LinkedHashMap<>();
        if (debug != null) {
            debug.values(keys, read, now);
            for (String k : keys) if (!read.containsKey(k)) read.put(k, null);
        } else {
            long v = src.version();
            boolean autosDue = !autoKeys.isEmpty() && (v != readVersion || now - readAt >= RECHECK_MS || now < readAt);
            if (autosDue) {
                readVersion = v;
                readAt = now;
                for (Map.Entry<String, EventData> e : autoKeys.entrySet()) {
                    CarSignals.Signal s = CarSignals.INSTANCE.of(e.getKey());
                    read.put(e.getKey(), s == null ? null : convert(s, src.automation(e.getValue())));
                }
            }
            boolean buildersDue = builderGroups != 0 && (builderAt == 0L || now - builderAt >= BUILDER_MS || now < builderAt);
            if (buildersDue) {
                builderAt = now;
                Map<String, ?> m = null;
                try {
                    m = src.builder((builderGroups & WidgetsContract.INTEREST_SIGNALS_PEDALS) != 0,
                            (builderGroups & WidgetsContract.INTEREST_SIGNALS_ROAD) != 0,
                            (builderGroups & WidgetsContract.INTEREST_SIGNALS_TERRAIN) != 0);
                } catch (Throwable t) {
                    m = null;
                }
                for (String k : builderKeys) {
                    CarSignals.Signal s = CarSignals.INSTANCE.of(k);
                    read.put(k, s == null || m == null ? null : convert(s, m.get(k)));
                }
            }
        }
        boolean full = fullDue;
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : read.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (!full && current.containsKey(k) && Objects.equals(current.get(k), v)) continue;
            current.put(k, v);
            out.put(k, v);
        }
        if (full) {
            // the whole set: every asked key, read now or as last read
            LinkedHashMap<String, Object> all = new LinkedHashMap<>();
            for (String k : keys) all.put(k, current.containsKey(k) ? current.get(k) : null);
            return all;
        }
        return out.isEmpty() ? null : out;
    }

    /** Whether the readings {@link #poll} just returned are the whole set (and the next are changes). */
    boolean takeFull() {
        boolean f = fullDue;
        fullDue = false;
        return f;
    }

    /** Every asked key with its last reading: the whole set, for a launcher that just attached. */
    Map<String, Object> current() {
        LinkedHashMap<String, Object> all = new LinkedHashMap<>();
        for (String k : keys) all.put(k, current.get(k));
        return all;
    }

    /**
     * {@code raw} (an automation value or a builder reading) as the catalog's reading of {@code s}: a Double in its unit
     * (an automation number times {@link CarSignals.Signal#getAutoScale}), a Boolean (its yes and no words), an option's
     * word or a number for an enum, text; null when it isn't one.
     */
    @Nullable
    static Object convert(CarSignals.Signal s, @Nullable Object raw) {
        if (raw == null) return null;
        switch (s.getType()) {
            case NUMBER: {
                double d;
                if (raw instanceof Number) d = ((Number) raw).doubleValue();
                else {
                    try {
                        d = Double.parseDouble(raw.toString().trim());
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }
                if (Double.isNaN(d) || Double.isInfinite(d)) return null;
                double scale = s.getAutoScale();
                // decivolts and hundredths of a g as volts and g, without the binary fraction's tail (0.57, not 0.5700…1)
                return scale == 1.0 ? d : Math.round(d * scale * 1e6) / 1e6;
            }
            case BOOL: {
                if (raw instanceof Boolean) return raw;
                String w = raw.toString().trim();
                if (w.equals(s.getOnWord())) return Boolean.TRUE;
                if (w.equals(s.getOffWord())) return Boolean.FALSE;
                return null;
            }
            case ENUM: {
                if (raw instanceof Number) {
                    double d = ((Number) raw).doubleValue();
                    return s.option(raw) != null && !Double.isNaN(d) ? d : null;
                }
                CarSignals.Option o = s.option(raw.toString().trim());
                return o != null ? o.getValue() : null;
            }
            case TEXT: {
                String t = raw.toString().trim();
                return t.isEmpty() ? null : t;
            }
            default:
                return null;
        }
    }

    /** The keys of {@code keys} this core reads itself (CarSignals CORE), the rest left out. */
    static List<String> coreKeys(String[] keys) {
        ArrayList<String> out = new ArrayList<>();
        if (keys == null) return out;
        for (String k : keys) {
            CarSignals.Signal s = CarSignals.INSTANCE.of(k);
            if (s != null && s.getSource() == CarSignals.Source.CORE && !out.contains(k)) out.add(k);
        }
        return out;
    }

    // ── the daemon's source ──────────────────────────────────────────────────────────────────────────────────────

    /** The daemon's readings: the builder's values, the automation state through HomeSignals. */
    static final Source DAEMON = new Source() {
        private final java.util.concurrent.ExecutorService shows = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "RailsWidgetsValues");
            t.setDaemon(true);
            return t;
        });

        @Override
        public Map<String, ?> builder(boolean pedals, boolean road, boolean terrain) {
            return com.overdrive.app.server.CustomWidgetsApiHandler.homeValues(pedals, road, terrain);
        }

        @Nullable
        @Override
        public Object automation(EventData address) {
            com.overdrive.app.automation.value.Value v = com.overdrive.app.automation.HomeSignals.read(address);
            if (v == null) return null;
            Object raw = v instanceof com.overdrive.app.automation.value.BaseValue
                    ? ((com.overdrive.app.automation.value.BaseValue<?>) v).getValue() : v.toString();
            return raw;
        }

        @Override
        public long version() {
            return com.overdrive.app.automation.HomeSignals.version();
        }

        @Override
        public void show(Set<EventData> addresses) {
            // the pollers' refresh and the seed of newly shown keys can read the car: never on the widgets worker
            final Set<EventData> next = new HashSet<>(addresses);
            try {
                shows.execute(() -> {
                    HomeSeeder.install();
                    com.overdrive.app.automation.HomeSignals.set(next);
                });
            } catch (RuntimeException rejected) {
                // stopping
            }
        }

        @Nullable
        @Override
        public EventData address(String auto) {
            return com.overdrive.app.automation.AutomationCondition.resolveSignalAddress(auto);
        }
    };
}
