package com.overdrive.app.telemetry;

/**
 * Bounded cache of pre-rendered glowing overlay icons, keyed by the icon mask, its
 * colour and the sub-pixel offset it lands on (compared exactly, so a hit draws the
 * same pixels). When full, the least recently used entry is replaced. Raster worker
 * thread only.
 */
final class GlowIconCache<V> {

    interface Renderer<V> {
        /** Renders one icon, or returns null to have it drawn directly this time. */
        V render(Object icon, int color, float dx, float dy);
    }

    private static final class Entry {
        final Object icon;
        final int color;
        final int dxBits;
        final int dyBits;
        final Object value;
        long lastUse;

        Entry(Object icon, int color, int dxBits, int dyBits, Object value, long lastUse) {
            this.icon = icon;
            this.color = color;
            this.dxBits = dxBits;
            this.dyBits = dyBits;
            this.value = value;
            this.lastUse = lastUse;
        }
    }

    private final Entry[] entries;
    private int size;
    private long clock;

    GlowIconCache(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        entries = new Entry[capacity];
    }

    @SuppressWarnings("unchecked")
    V get(Object icon, int color, float dx, float dy, Renderer<V> renderer) {
        int dxBits = Float.floatToIntBits(dx);
        int dyBits = Float.floatToIntBits(dy);
        long now = ++clock;
        int count = Math.min(size, entries.length);
        for (int i = 0; i < count; i++) {
            Entry e = entries[i];
            if (e != null && e.icon == icon && e.color == color
                    && e.dxBits == dxBits && e.dyBits == dyBits) {
                e.lastUse = now;
                return (V) e.value;
            }
        }
        V value = renderer.render(icon, color, dx, dy);
        if (value == null) return null;
        Entry fresh = new Entry(icon, color, dxBits, dyBits, value, now);
        if (count < entries.length) {
            entries[count] = fresh;
            size = count + 1;
        } else {
            // Least recently used slot; an empty slot is taken first.
            int oldest = 0;
            long oldestUse = Long.MAX_VALUE;
            for (int i = 0; i < entries.length; i++) {
                Entry e = entries[i];
                long use = e == null ? Long.MIN_VALUE : e.lastUse;
                if (use < oldestUse) {
                    oldestUse = use;
                    oldest = i;
                }
            }
            entries[oldest] = fresh;
        }
        return value;
    }

    int size() {
        return size;
    }
}
