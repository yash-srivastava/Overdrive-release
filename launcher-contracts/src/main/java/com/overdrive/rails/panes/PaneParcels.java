package com.overdrive.rails.panes;

import android.os.Parcel;

/**
 * Size-prefixed parcel sections for the panes parcelables, as the rails' own: a writer only appends fields, a reader
 * takes defaults for fields it does not find and skips fields a newer writer added. Allocation-free.
 */
final class PaneParcels {
    private PaneParcels() {}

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

    static long readLong(Parcel p, int end, long fallback) {
        return p.dataPosition() + 8 <= end ? p.readLong() : fallback;
    }

    static float readFloat(Parcel p, int end, float fallback) {
        return p.dataPosition() + 4 <= end ? p.readFloat() : fallback;
    }

    static String readString(Parcel p, int end) {
        return p.dataPosition() + 4 <= end ? p.readString() : null;
    }
}
