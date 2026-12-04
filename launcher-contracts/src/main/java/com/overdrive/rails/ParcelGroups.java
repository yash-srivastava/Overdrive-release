package com.overdrive.rails;

import android.os.Parcel;

/**
 * Size-prefixed parcel sections. A writer appends fields to a section and never reorders them; a reader reads the
 * fields it knows while they lie inside the section, takes defaults for the rest, and skips what a newer writer added.
 * So a launcher and a core of different versions can always talk. Allocation-free.
 */
final class ParcelGroups {
    private ParcelGroups() {}

    /** Starts a section; pass the result to {@link #end}. */
    static int begin(Parcel p) {
        int start = p.dataPosition();
        p.writeInt(0);
        return start;
    }

    /** Ends the section started at {@code start}, writing its size. */
    static void end(Parcel p, int start) {
        int now = p.dataPosition();
        p.setDataPosition(start);
        p.writeInt(now - start - 4);
        p.setDataPosition(now);
    }

    /** Opens a section; returns its end position. A negative or overlong size reads as an empty section. */
    static int open(Parcel p) {
        int size = p.readInt();
        int start = p.dataPosition();
        int avail = p.dataSize() - start;
        if (size < 0 || size > avail) size = Math.max(0, avail);
        return start + size;
    }

    /** Moves past a section opened with {@link #open}. */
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

    static void readInts(Parcel p, int end, int[] into, int fallback) {
        for (int i = 0; i < into.length; i++) into[i] = readInt(p, end, fallback);
    }

    static void writeInts(Parcel p, int[] values) {
        for (int v : values) p.writeInt(v);
    }
}
