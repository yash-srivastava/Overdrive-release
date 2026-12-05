package com.overdrive.app.remoteaccess;

/** Exact CAN384/0/0 envelope decoder. This signal is an event, not a distance. */
public final class KeyFobCanDecoder {
    /** DiLink 3/4: id, two selectors, 8 payload bytes. */
    static final int LEGACY_LENGTH = 14;
    /** BYD100F: id, two selectors, 4-byte MCU time count, 8 payload bytes. */
    static final int TIME_COUNTED_LENGTH = 18;

    private KeyFobCanDecoder() {}

    /** -2 means unrelated; -1 means a malformed matching frame. */
    public static int decodeMask(byte[] frame) {
        return decode(frame, LEGACY_LENGTH, 7);
    }

    /** BYD100F inserts a 4-byte MCU time count after the selectors (18-byte frame). */
    static int decodeTimeCountedMask(byte[] frame) {
        return decode(frame, TIME_COUNTED_LENGTH, 11);
    }

    /**
     * #1860 D50F experiment: the layout is unknown, so only the two known exact lengths decode
     * (14 = DiLink 3/4, 18 = BYD100F). A CAN 384 frame of any other length is malformed (-1),
     * which the evaluator treats as an unknown event, never as presence or absence.
     */
    static int decodeExactLayout(byte[] frame) {
        int header = header(frame);
        if (header != 0) return header;
        if (frame.length == LEGACY_LENGTH) return frame[7] & 0x0c;
        if (frame.length == TIME_COUNTED_LENGTH) return frame[11] & 0x0c;
        return -1;
    }

    /** The layout {@link #decodeExactLayout} used, for diagnostics. */
    static String layout(byte[] frame) {
        if (header(frame) != 0) return "unrelated";
        return frame.length == LEGACY_LENGTH ? "dilink34_14"
                : frame.length == TIME_COUNTED_LENGTH ? "byd100f_18" : "unknown_" + frame.length;
    }

    private static int decode(byte[] frame, int length, int maskAt) {
        int header = header(frame);
        if (header != 0) return header;
        if (frame.length < length) return -1;
        return frame[maskAt] & 0x0c;
    }

    /** 0 for a CAN 384 channel 0 frame, -2 for unrelated, -1 for too short to tell. */
    private static int header(byte[] frame) {
        if (frame == null || frame.length < 6) return -1;
        long id = ((long) (frame[0] & 255) << 24)
                | ((long) (frame[1] & 255) << 16)
                | ((long) (frame[2] & 255) << 8) | (frame[3] & 255);
        return id != 384 || frame[4] != 0 || frame[5] != 0 ? -2 : 0;
    }
}
