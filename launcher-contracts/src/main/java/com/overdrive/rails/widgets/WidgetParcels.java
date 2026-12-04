package com.overdrive.rails.widgets;

import android.os.Parcel;

/**
 * Size-prefixed parcel sections, as the rails' own parcelables use them: a writer only appends fields to a section; a
 * reader reads what lies inside it, takes defaults for the rest and skips what a newer writer added.
 */
final class WidgetParcels {
    private WidgetParcels() {}

    static int begin(Parcel p) {
        int start = p.dataPosition();
        p.writeInt(0);
        return start;
    }

    static void end(Parcel p, int start) {
        int now = p.dataPosition();
        p.setDataPosition(start);
        p.writeInt(now - start - 4);
        p.setDataPosition(now);
    }

    static int open(Parcel p) {
        int size = p.readInt();
        int start = p.dataPosition();
        int avail = p.dataSize() - start;
        if (size < 0 || size > avail) size = Math.max(0, avail);
        return start + size;
    }

    static void close(Parcel p, int end) {
        p.setDataPosition(end);
    }

    static int readInt(Parcel p, int end, int fallback) {
        return p.dataPosition() + 4 <= end ? p.readInt() : fallback;
    }

    static float readFloat(Parcel p, int end, float fallback) {
        return p.dataPosition() + 4 <= end ? p.readFloat() : fallback;
    }

    static long readLong(Parcel p, int end, long fallback) {
        return p.dataPosition() + 8 <= end ? p.readLong() : fallback;
    }

    static String readString(Parcel p, int end) {
        return p.dataPosition() + 4 <= end ? p.readString() : null;
    }

    /** Writes a count, then [count] floats. */
    static void writeFloats(Parcel p, float[] v, int count) {
        int n = v == null ? 0 : Math.min(count, v.length);
        p.writeInt(n);
        for (int i = 0; i < n; i++) p.writeFloat(v[i]);
    }

    /** Reads what {@link #writeFloats} wrote into {@code into}; returns the count kept. */
    static int readFloats(Parcel p, int end, float[] into) {
        int n = readInt(p, end, 0);
        int kept = 0;
        for (int i = 0; i < n; i++) {
            float f = readFloat(p, end, Float.NaN);
            if (kept < into.length) into[kept++] = f;
        }
        return kept;
    }
}
