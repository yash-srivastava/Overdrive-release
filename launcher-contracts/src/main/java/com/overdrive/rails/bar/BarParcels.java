package com.overdrive.rails.bar;

import android.os.Parcel;

/**
 * The bar parcels' size-prefixed sections (the rails' rule): a writer only appends fields, a reader takes defaults for
 * fields its peer lacks and skips fields it doesn't know, so mixed versions always talk. Allocation-free.
 */
final class BarParcels {
    private BarParcels() {}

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

    /** Opens a section; returns its end. A negative or overlong size reads as what is left. */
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

    static boolean readBoolean(Parcel p, int end, boolean fallback) {
        return p.dataPosition() + 4 <= end ? p.readInt() != 0 : fallback;
    }

    static long readLong(Parcel p, int end, long fallback) {
        return p.dataPosition() + 8 <= end ? p.readLong() : fallback;
    }

    static String readString(Parcel p, int end) {
        return p.dataPosition() + 4 <= end ? p.readString() : null;
    }

    static String[] readStrings(Parcel p, int end) {
        if (p.dataPosition() + 4 > end) return EMPTY;
        int n = p.readInt();
        if (n <= 0 || n > 64) return EMPTY;
        String[] out = new String[n];
        for (int i = 0; i < n; i++) out[i] = p.dataPosition() + 4 <= end ? p.readString() : null;
        return out;
    }

    static void writeStrings(Parcel p, String[] values) {
        int n = values == null ? 0 : Math.min(values.length, 64);
        p.writeInt(n);
        for (int i = 0; i < n; i++) p.writeString(values[i]);
    }

    static final String[] EMPTY = new String[0];
}
