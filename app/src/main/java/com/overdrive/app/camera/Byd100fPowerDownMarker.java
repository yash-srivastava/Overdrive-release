package com.overdrive.app.camera;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * BYD100F (#1911): remembers across a camera-daemon restart that the car powered the cameras
 * down in this parked cycle, so the new daemon does not open the camera again.
 *
 * <p>The record is keyed to the kernel boot id: a reboot invalidates it. ACC ON clears it (the
 * stand-down's end, or a restarted daemon that finds ACC ON). An unlock does not, see
 * {@link Byd100fCameraRecovery}. Pure file IO with the path passed in, so it runs in JVM tests.
 */
final class Byd100fPowerDownMarker {

    static final String FILE_NAME = "overdrive_byd100f_camera_power_down";
    private static final String HEADER = "overdrive-byd100f-power-down-v1";
    private static final long MAX_BYTES = 256L;

    /** {@link #restoreDecision} results. */
    static final int RESTORE_NONE = 0;
    static final int RESTORE_CLEAR = 1;
    static final int RESTORE_HOLD = 2;

    private final File file;
    private final String header;

    Byd100fPowerDownMarker(File file) {
        this(file, HEADER);
    }

    /**
     * Same record format under another header, for another boot-scoped value (#1911: the parked
     * Sentry window keeps the ACC-off edge, see {@link Byd100fParkedWindow}).
     */
    Byd100fPowerDownMarker(File file, String header) {
        this.file = file;
        this.header = header;
    }

    /**
     * What a newly started daemon does with the record before its first camera open.
     *
     * @param markerBootId boot id stored in the record, or null when there is none (or it is
     *     unreadable)
     * @param markerPresent a file exists at the path (readable or not)
     * @param bootId the running kernel's boot id, or null when unknown
     * @param accOff admitted ACC state: TRUE parked, FALSE ACC ON, null not known yet
     * @return {@link #RESTORE_HOLD} to keep the camera closed, {@link #RESTORE_CLEAR} to delete a
     *     record that no longer applies, {@link #RESTORE_NONE} when there is nothing to do
     */
    static int restoreDecision(String markerBootId, boolean markerPresent, String bootId,
            Boolean accOff) {
        if (!markerPresent) return RESTORE_NONE;
        if (markerBootId == null || !validBootId(bootId) || !markerBootId.equals(bootId)) {
            return RESTORE_CLEAR;  // unreadable, from another boot, or the boot is unknown
        }
        if (Boolean.FALSE.equals(accOff)) return RESTORE_CLEAR;  // ACC ON: the cycle is over
        // Parked, or not known yet: hold. An ACC ON report ends the hold at the next look.
        return RESTORE_HOLD;
    }

    boolean exists() {
        return file.exists();
    }

    /** The stored boot id, or null when there is no valid record. */
    String readBootId() {
        String[] lines = readLines();
        return lines == null ? null : lines[1];
    }

    /** The value stored with the boot id ({@link #write}'s second argument), or -1 when none. */
    long readValue() {
        String[] lines = readLines();
        if (lines == null) return -1L;
        try {
            return Long.parseLong(lines[2].trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private String[] readLines() {
        try {
            if (!file.isFile() || file.length() <= 0L || file.length() > MAX_BYTES) return null;
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String[] lines = text.split("\n", -1);
            if (lines.length < 3 || !header.equals(lines[0]) || !validBootId(lines[1])) {
                return null;
            }
            return lines;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Atomically writes the record; false when the boot id is unknown or the write failed. */
    boolean write(String bootId, long wallMs) {
        if (!validBootId(bootId)) return false;
        File tmp = null;
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
            tmp = File.createTempFile(file.getName() + ".", ".tmp", parent);
            byte[] data = (header + "\n" + bootId + "\n" + wallMs + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.getFD().sync();
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.io.IOException noAtomicMove) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return bootId.equals(readBootId());
        } catch (Throwable t) {
            return false;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp.toPath());
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Deletes the record; true when none is left. */
    boolean clear() {
        try {
            Files.deleteIfExists(file.toPath());
            return !file.exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private static final java.util.regex.Pattern BOOT_ID = java.util.regex.Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    static boolean validBootId(String bootId) {
        return bootId != null && BOOT_ID.matcher(bootId).matches();
    }

    /** The running kernel's boot id, or null when unreadable. */
    static String currentBootId() {
        try {
            byte[] raw = Files.readAllBytes(new File("/proc/sys/kernel/random/boot_id").toPath());
            if (raw.length > 128) return null;
            String id = new String(raw, StandardCharsets.US_ASCII).trim();
            return validBootId(id) ? id : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
