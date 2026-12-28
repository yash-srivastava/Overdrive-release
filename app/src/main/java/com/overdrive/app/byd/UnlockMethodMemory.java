package com.overdrive.app.byd;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;

/**
 * Which unlock method the driver door last answered to, per situation (car on or off, on Wi-Fi or not),
 * so a confirmed unlock starts with it. Only door readbacks teach it. Survives daemon restarts.
 */
public final class UnlockMethodMemory {
    public enum Method { FOUR_DOOR, CLOUD }

    /** One miss can be a car that was asleep; the second in a row forgets the method. */
    static final int MISSES_TO_FORGET = 2;
    /** Suffix of a situation's entry while the cloud was needed there once. */
    private static final String CLOUD_NEEDED = ".cloud_needed";

    private static UnlockMethodMemory shared;

    private final File file;
    private Properties entries;

    UnlockMethodMemory(File file) {
        this.file = file;
    }

    public static synchronized UnlockMethodMemory shared() {
        if (shared == null) {
            shared = new UnlockMethodMemory(com.overdrive.app.util.ScratchRoot.file(".overdrive_unlock_methods"));
        }
        return shared;
    }

    /** The current situation's key. Never throws. */
    public static String situation(BydDataCollector collector) {
        int power;
        try {
            power = collector.readPowerLevelNow();
        } catch (Throwable unavailable) {
            power = -1;
        }
        return situation(power, com.overdrive.app.monitor.WifiStateProbe.connected());
    }

    static String situation(int power, boolean wifiConnected) {
        return (power < 0 ? "unknown" : power == 0 ? "off" : "on") + (wifiConnected ? ".wifi" : ".no_wifi");
    }

    public synchronized boolean leads(String situation, Method method) {
        return method.name().equals(methodOf(entries().getProperty(situation)));
    }

    /** The door went from locked to unlocked on {@code method}. */
    public synchronized void worked(String situation, Method method) {
        put(situation, method.name() + ":0");
        put(situation + CLOUD_NEEDED, null);
    }

    /**
     * The cloud unlocked the door. A car can ignore one local unlock because it was busy, so the cloud goes
     * first only once it was needed twice in a row. True when it leads from now on.
     */
    public synchronized boolean cloudWorked(String situation) {
        if (!leads(situation, Method.CLOUD) && !entries().containsKey(situation + CLOUD_NEEDED)) {
            put(situation + CLOUD_NEEDED, "1");
            return false;
        }
        worked(situation, Method.CLOUD);
        return true;
    }

    /** The door confirmed a local unlock, so the cloud isn't needed here. */
    public synchronized void localWorked(String situation) {
        put(situation + CLOUD_NEEDED, null);
    }

    /** {@code method} went first and the door stayed locked. True when that forgot it. */
    public synchronized boolean missed(String situation, Method method) {
        if (!leads(situation, method)) return false;
        String entry = entries().getProperty(situation);
        int misses = 1;
        try {
            misses += Integer.parseInt(entry.substring(entry.indexOf(':') + 1));
        } catch (NumberFormatException damaged) {
            misses = MISSES_TO_FORGET;
        }
        boolean forget = misses >= MISSES_TO_FORGET;
        put(situation, forget ? null : method.name() + ":" + misses);
        return forget;
    }

    private static String methodOf(String entry) {
        int end = entry == null ? -1 : entry.indexOf(':');
        return end < 0 ? null : entry.substring(0, end);
    }

    private Properties entries() {
        if (entries == null) {
            entries = new Properties();
            try (InputStream in = new FileInputStream(file)) {
                entries.load(in);
            } catch (IOException | RuntimeException unreadable) {
                entries.clear();
            }
        }
        return entries;
    }

    /** Never throws. What cannot be written still counts for this process. */
    private void put(String situation, String entry) {
        Object before = entry == null ? entries().remove(situation) : entries().setProperty(situation, entry);
        if (java.util.Objects.equals(before, entry)) return;
        try (OutputStream out = new FileOutputStream(file)) {
            entries.store(out, null);
        } catch (IOException | RuntimeException unwritable) {
            // Kept in memory only; the next restart learns it again.
        }
    }
}
