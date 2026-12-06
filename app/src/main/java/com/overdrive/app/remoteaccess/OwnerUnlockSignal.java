package com.overdrive.app.remoteaccess;

import android.os.SystemClock;

/**
 * #1860: the car's own unlock events seen on the key-fob CAN 384 stream, kept so a proximity
 * unlock is not credited to OverDrive when the owner opened the car themselves. On the Seal D50F
 * the head unit accepts the remote-key unlock frame but the car ignores it. The driver-door
 * readback then turns "unlocked" only because the owner pressed the key's button or touched the
 * door handle, and without this the dashboard reported that as "confirmed".
 *
 * <p>Only the two exact DiLink 3/4 (14-byte) shapes observed at an owner unlock are matched:
 * bytes 6–7 {@code 01 02} (key button) and {@code 20 02} (door handle, keyless entry). Other
 * {@code xx 02} frames seen while the car is unlocked are left alone.
 */
public final class OwnerUnlockSignal {
    public static final String KEY_BUTTON = "key_button";
    public static final String DOOR_HANDLE = "door_handle";

    private static final Object LOCK = new Object();
    private static long lastAtMs = Long.MIN_VALUE;
    private static String lastKind;

    private OwnerUnlockSignal() {}

    /** The owner-unlock kind this CAN 384 frame carries, or null. */
    public static String kindOf(byte[] frame) {
        if (frame == null || frame.length != KeyFobCanDecoder.LEGACY_LENGTH) return null;
        if (frame[0] != 0 || frame[1] != 0 || frame[2] != 1 || (frame[3] & 255) != 0x80
                || frame[4] != 0 || frame[5] != 0) return null;
        if (frame[7] != 0x02) return null;
        if (frame[6] == 0x01) return KEY_BUTTON;
        if (frame[6] == 0x20) return DOOR_HANDLE;
        return null;
    }

    /** Records an owner unlock frame; returns its kind, or null when the frame is not one. */
    public static String observe(byte[] frame) {
        String kind = kindOf(frame);
        if (kind != null) note(kind, SystemClock.elapsedRealtime());
        return kind;
    }

    static void note(String kind, long atMs) {
        synchronized (LOCK) {
            lastAtMs = atMs;
            lastKind = kind;
        }
    }

    /** The kind of the latest owner unlock at or after {@code sinceMs} (elapsed realtime), or null. */
    public static String since(long sinceMs) {
        synchronized (LOCK) {
            return lastKind != null && lastAtMs >= sinceMs ? lastKind : null;
        }
    }

    /** The outcome text for a proximity unlock the owner performed themselves. */
    public static String outcomeText(String kind) {
        return KEY_BUTTON.equals(kind)
                ? "Driver door was unlocked with the key's button, not by OverDrive"
                : "Driver door was unlocked at the door handle, not by OverDrive";
    }

    /** Test hook. */
    static void reset() {
        synchronized (LOCK) {
            lastAtMs = Long.MIN_VALUE;
            lastKind = null;
        }
    }
}
