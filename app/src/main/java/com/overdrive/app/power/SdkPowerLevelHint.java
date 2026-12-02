package com.overdrive.app.power;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Cross-process DiLink 5 hint: the BYD SDK's own power level, read in the app process (#1522).
 *
 * <p>On a Sealion 7 the daemon can stay in sentry, holding OFF against a weak
 * {@code PowerMode DisPlay on} reading, when no {@code ACC_ON}/{@code IGN_ON} broadcast arrives:
 * after a head-unit-only reboot in READY, and after some ordinary park→start cycles. The car's
 * vendor power properties aren't readable from shell or the app, but
 * {@code BYDAutoBodyworkDevice.getPowerLevel()} in the app process answered 2 (ON) with the car on
 * and 0 (OFF) once it was switched off. This file carries that reading to the daemon, the same way
 * {@link IgnitionBroadcastHint} carries the ignition broadcasts, so it can be the independent
 * second source that admits a weak ON.
 *
 * <p>Edge, not level: besides the level, the app records {@code onSinceElapsedMs}, when it last saw
 * the level rise to ON (or first saw ON after a gap in its own readings, e.g. the head unit slept
 * while parked). The daemon accepts the hint only if that rise post-dates its current sentry
 * entry, so an SDK reading that lags a switch-off by a few seconds can't flip a fresh park back to
 * ON. Clock domain and sanity rules are those of {@link IgnitionBroadcastHint}.
 */
public final class SdkPowerLevelHint {

    public static final String FILE_NAME = "sdk_power_level_hint";
    /** How long a published reading counts as current. */
    public static final long MAX_AGE_MS = 30_000L;
    /** The app rewrites an unchanged reading at this cadence so it stays fresh. */
    static final long REPUBLISH_MS = 10_000L;
    /** A longer gap between the app's own readings means it wasn't watching: a new ON is a new edge. */
    static final long GAP_RESET_MS = 30_000L;
    static final int LEVEL_ON = 2;

    private SdkPowerLevelHint() {}

    /** Parsed hint. */
    public static final class Stamp {
        public final long elapsedMs;
        public final long wallMs;
        public final int level;
        public final long onSinceElapsedMs;

        Stamp(long elapsedMs, long wallMs, int level, long onSinceElapsedMs) {
            this.elapsedMs = elapsedMs;
            this.wallMs = wallMs;
            this.level = level;
            this.onSinceElapsedMs = onSinceElapsedMs;
        }
    }

    // ── App process ────────────────────────────────────────────────────────

    /** App-side edge tracker; pure so it can be tested without I/O. */
    static final class Tracker {
        int lastLevel = -1;
        long lastObservedAtMs;
        long onSinceMs;
        long lastPublishedAtMs;

        /** @return true when the reading should be written now. */
        boolean observe(int level, long nowMs) {
            if (level < 0 || level > 3) return false;
            boolean on = level >= LEVEL_ON;
            boolean gap = lastObservedAtMs <= 0L || nowMs - lastObservedAtMs > GAP_RESET_MS;
            boolean wasOn = lastLevel >= LEVEL_ON;
            if (on && (gap || !wasOn)) onSinceMs = nowMs;
            if (!on) onSinceMs = 0L;
            boolean changed = level != lastLevel;
            lastLevel = level;
            lastObservedAtMs = nowMs;
            boolean due = changed || lastPublishedAtMs <= 0L || nowMs - lastPublishedAtMs >= REPUBLISH_MS;
            if (due) lastPublishedAtMs = nowMs;
            return due;
        }
    }

    private static final Tracker TRACKER = new Tracker();

    /**
     * Records one SDK power level reading (0 OFF, 1 ACC, 2 ON, 3 OK). Anything else is ignored.
     * Writes only on a change or every {@link #REPUBLISH_MS}; call from a background thread.
     */
    public static void observe(Context context, int level) {
        if (context == null) return;
        long now = SystemClock.elapsedRealtime();
        Stamp stamp;
        synchronized (TRACKER) {
            if (!TRACKER.observe(level, now)) return;
            stamp = new Stamp(now, System.currentTimeMillis(), TRACKER.lastLevel, TRACKER.onSinceMs);
        }
        publish(context, stamp);
    }

    static boolean publish(Context context, Stamp stamp) {
        File tmp = null;
        try {
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            File dir = app.getExternalFilesDir(null);
            if (dir == null) return false;
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            File target = new File(dir, FILE_NAME);
            tmp = new File(dir, FILE_NAME + ".tmp." + Thread.currentThread().getId());
            String value = stamp.elapsedMs + " " + stamp.wallMs + " " + stamp.level + " " + stamp.onSinceElapsedMs;
            try (FileOutputStream out = new FileOutputStream(tmp, false)) {
                out.write(value.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
            if (!IgnitionBroadcastHint.replaceAtomically(tmp, target)) return false;
            try {
                target.setReadable(true, false);
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable failure) {
            return false;
        } finally {
            if (tmp != null && tmp.exists()) {
                try {
                    tmp.delete();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ── Daemon process ─────────────────────────────────────────────────────

    /**
     * True when the app's latest SDK power level is ON (2) or OK (3), is younger than
     * {@link #MAX_AGE_MS}, and rose to ON after {@code notBeforeElapsedMs} (the current sentry entry;
     * 0 on a cold start). Never true for 0/1: OFF stays decided by the existing evidence.
     */
    public static boolean admitsOn(long notBeforeElapsedMs) {
        return admitsOn(readStamp(), notBeforeElapsedMs,
                SystemClock.elapsedRealtime(), System.currentTimeMillis());
    }

    static boolean admitsOn(Stamp stamp, long notBeforeElapsedMs, long nowElapsedMs, long nowWallMs) {
        if (stamp == null || stamp.elapsedMs <= 0L) return false;
        if (stamp.level < LEVEL_ON || stamp.level > 3) return false;
        long age = nowElapsedMs - stamp.elapsedMs;
        if (age < 0L || age > MAX_AGE_MS) return false;
        if (Math.abs(nowWallMs - stamp.wallMs) > IgnitionBroadcastHint.WALL_SANITY_MS) return false;
        return stamp.onSinceElapsedMs > 0L && stamp.onSinceElapsedMs > notBeforeElapsedMs;
    }

    /** Compact diagnostic for the daemon log. */
    public static String describeLatest(long notBeforeElapsedMs) {
        Stamp s = readStamp();
        if (s == null) return "missing-or-unreadable";
        long age = SystemClock.elapsedRealtime() - s.elapsedMs;
        String base = "level=" + s.level + ",ageMs=" + age;
        if (s.level >= LEVEL_ON && s.onSinceElapsedMs > 0L && s.onSinceElapsedMs <= notBeforeElapsedMs) {
            return base + ",on-predates-sentry";
        }
        return base;
    }

    static Stamp readStamp() {
        String rel = "/Android/data/" + com.overdrive.app.BuildConfig.APPLICATION_ID + "/files/" + FILE_NAME;
        for (File candidate : new File[] {new File("/storage/emulated/0" + rel), new File("/sdcard" + rel)}) {
            Stamp parsed = readStamp(candidate);
            if (parsed != null) return parsed;
        }
        return null;
    }

    static Stamp readStamp(File candidate) {
        try {
            if (candidate == null || !candidate.isFile()) return null;
            String value = new String(Files.readAllBytes(candidate.toPath()), StandardCharsets.US_ASCII).trim();
            return parse(value);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Stamp parse(String value) {
        if (value == null || value.isEmpty() || value.length() > 96) return null;
        String[] p = value.trim().split("\\s+");
        if (p.length != 4) return null;
        try {
            return new Stamp(Long.parseLong(p[0]), Long.parseLong(p[1]),
                    Integer.parseInt(p[2]), Long.parseLong(p[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
