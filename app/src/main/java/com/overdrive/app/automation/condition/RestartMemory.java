package com.overdrive.app.automation.condition;

import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * What the automations last saw, kept across daemon restarts so a restart is not mistaken for a
 * change in the car: the head unit's boot the {@code boot} trigger last fired for, and the power
 * side the last {@code power} edge reported in that boot. The daemon restarts on updates, crashes and watchdog
 * relaunches while the car sits unchanged; without this each restart ran the "on boot" rules and
 * re-ran the "power turns off/on" rules for a state the car was already in.
 *
 * <p>Small text files under {@link ScratchRoot}. Every read and write is best-effort: a missing or
 * unreadable file means "unknown", which keeps the previous behaviour (fire).
 */
final class RestartMemory {
    static final String BOOT_FILE = "automation_boot_id";
    static final String POWER_FILE = "automation_power_side";
    private static final String BOOT_ID = "/proc/sys/kernel/random/boot_id";

    private RestartMemory() {}

    /** The kernel's id for the current head-unit boot, or null when it cannot be read. */
    static String currentBootId() {
        String id = read(new File(BOOT_ID));
        return id == null || id.isEmpty() ? null : id;
    }

    /** True when the {@code boot} trigger already fired for this head-unit boot. */
    static boolean bootAlreadyFired(File dir, String bootId) {
        return bootId != null && bootId.equals(read(new File(dir, BOOT_FILE)));
    }

    static void markBootFired(File dir, String bootId) {
        if (bootId != null) write(new File(dir, BOOT_FILE), bootId);
    }

    /**
     * The power side last delivered to the rules in head-unit boot {@code bootId}, or null when
     * unknown: no file, another boot (the daemon may have died before the next edge, so a new
     * boot always fires), an unreadable boot id, or a file without one.
     */
    static Boolean lastPowerOn(File dir, String bootId) {
        if (bootId == null) return null;
        String stored = read(new File(dir, POWER_FILE));
        if (stored == null) return null;
        String[] parts = stored.split(" ", 2);
        if (parts.length != 2 || !bootId.equals(parts[1])) return null;
        if ("on".equals(parts[0])) return Boolean.TRUE;
        if ("off".equals(parts[0])) return Boolean.FALSE;
        return null;
    }

    /** Stores the side with the boot it was seen in ("on <boot id>"); nothing without a boot id. */
    static void rememberPowerOn(File dir, boolean on, String bootId) {
        if (bootId != null) write(new File(dir, POWER_FILE), (on ? "on " : "off ") + bootId);
    }

    /** The live scratch directory the memory files go in. */
    static File dir() {
        return ScratchRoot.file("");
    }

    private static String read(File f) {
        try {
            if (!f.isFile()) return null;
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void write(File f, String value) {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(value.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Throwable t) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) tmp.delete();
    }
}
