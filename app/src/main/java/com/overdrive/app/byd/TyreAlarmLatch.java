package com.overdrive.app.byd;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Per-corner state machine behind the tyre pressure push notification (corners are
 * FL, FR, RL, RR). A persisting alarm notifies once per severity step and re-arms
 * after the reading has been past the limit by {@link #REARM_HYSTERESIS_KPA} for
 * {@link #REARM_STREAK} consecutive valid polls, so a tyre hovering at the limit
 * stays latched. A kPa reading in the opposite direction, or a changed axle limit,
 * starts a new alarm. The latched level survives a restart through {@link #saveTo}
 * and {@link #restoreFrom}, but only once the caller confirmed the push was
 * delivered ({@link #markDelivered}) and the clock was trustworthy. Not
 * thread-safe; the caller serialises access.
 */
final class TyreAlarmLatch {

    /** Consecutive confirmed reads before a kPa-only alarm fires. */
    static final int FIRE_STREAK = 2;
    /** Consecutive normal reads before a latch re-arms. */
    static final int REARM_STREAK = 2;
    /**
     * Margin past the limit that counts as recovered. Larger than the TPMS read
     * jitter (about 2 kPa) yet far below the 20+ kPa of a real top-up, so inflating
     * a tyre always clears it.
     */
    static final int REARM_HYSTERESIS_KPA = 5;
    /**
     * Consecutive invalid-kPa reads after which kPa is a dead channel rather than a
     * dropout, so a proven-live enum's 0 may re-arm the latch again. Kept comfortably
     * above the dropout lengths seen in practice.
     */
    static final int KPA_DEAD_STREAK = 4;
    /** A persisted latch older than this is not trusted after a restart. */
    static final long RESTORE_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    /** Earlier than this the head unit's clock is still at its 1970 cold-boot value. */
    private static final long CLOCK_FLOOR_MS = com.overdrive.app.parking.ParkingSession.CLOCK_FLOOR_MS;

    /** What one evaluation decided; null when nothing happened. */
    static final class Result {
        /** 0 = no notification; 1 = WARN; 2 = CRITICAL. */
        final int fireLevel;
        /** Direction of the alarm that fired; meaningful when fireLevel > 0. */
        final boolean over;
        /** True when this evaluation re-armed the latch. */
        final boolean rearmed;

        private Result(int fireLevel, boolean over, boolean rearmed) {
            this.fireLevel = fireLevel;
            this.over = over;
            this.rearmed = rearmed;
        }
    }

    // The latch stores the NOTIFIED severity level (0=none, 1=WARN, 2=CRITICAL).
    private final int[] latchedLevel = new int[4];
    private final boolean[] latchedOver = new boolean[4];
    private final long[] latchedAtMs = new long[4];
    // The limit the alarm fired against, so a changed limit can re-arm the wheel.
    private final int[] latchedLimitKpa = new int[4];
    // Only a delivered fire is written to disk; an undelivered one is kept in memory.
    private final boolean[] delivered = new boolean[4];
    private boolean dirty;
    private boolean persistenceDisabled;
    // Monotone-threshold debounce: consecutive confirmed reads at or above each
    // severity. warnStreak counts level>=1 reads, critStreak counts level>=2.
    // A severity fires only once ITS OWN streak meets the required count, so a
    // lone transient deflation spike bumps critStreak to 1 (no CRITICAL) while
    // warnStreak stays continuous (WARN still holds), and a tyre flapping right
    // at the CRITICAL boundary still fires WARN without firing a flappy CRITICAL.
    private final int[] warnStreak = new int[4];
    private final int[] critStreak = new int[4];
    private final int[] normalStreak = new int[4];
    // Per corner: has the firmware pressureState enum EVER reported non-zero?
    // On the stuck-at-0 firmwares the kPa fallback exists to serve, this stays false
    // forever, so a bare enum==0 is NOT accepted as proof-of-normal for re-arm
    // (only a valid kPa reading is).
    private final boolean[] enumEverWorked = new boolean[4];
    // Per corner: consecutive reads where kPa was INVALID (getter null / sentinel)
    // while the corner was still being evaluated. A short dropout must HOLD the
    // latch; once kPa has been dead for KPA_DEAD_STREAK reads, a proven enum's 0
    // may re-arm instead, so a dead kPa channel cannot suppress every future alarm.
    private final int[] kpaInvalidStreak = new int[4];

    /**
     * Judge one reading.
     *
     * @param kPa         pressure, or a non-positive / UNAVAILABLE value for no data
     * @param pState      firmware pressureState enum, or a negative value for no data
     * @param lowWarnKpa  under-pressure WARN floor for this corner's axle
     * @param highWarnKpa over-pressure WARN ceiling for this corner's axle
     * @param lowAlertKpa deflated / CRITICAL threshold
     */
    Result evaluate(int i, int kPa, int pState, int lowWarnKpa, int highWarnKpa,
                    int lowAlertKpa, long nowMs) {
        // kPa is valid only when the getter answered with a real reading.
        // BydVehicleData.UNAVAILABLE (Integer.MIN_VALUE) and the -1 dropout
        // sentinel both mean "no pressure data". <=0 is never a real tyre.
        boolean kPaValid = kPa > 0 && kPa != BydVehicleData.UNAVAILABLE;
        boolean enumOver = BydVehicleData.isTyreOverpressureState(pState);
        boolean enumUnder = BydVehicleData.isTyreUnderpressureState(pState);
        boolean stateValid =
                pState == BydVehicleData.TYRE_PRESSURE_STATE_NORMAL
                        || enumOver || enumUnder;
        boolean enumAlarm = enumOver || enumUnder;
        if (enumAlarm) enumEverWorked[i] = true;
        // Track kPa channel liveness: reset on any valid reading, count up while
        // it's invalid. A single valid read clears the "dead" state.
        if (kPaValid) kpaInvalidStreak[i] = 0;
        else if (kpaInvalidStreak[i] < Integer.MAX_VALUE) kpaInvalidStreak[i]++;

        // No usable signal at all this poll: don't advance either streak so a
        // dropout neither fires nor re-arms; hold the latch as-is.
        if (!kPaValid && !stateValid) return null;

        // A changed limit makes the latched alarm stale: judge the wheel afresh
        // against the new limit instead of waiting for a margin that may never come.
        if (latchedLevel[i] != 0
                && latchedLimitKpa[i] != (latchedOver[i] ? highWarnKpa : lowWarnKpa)) {
            unlatch(i);
        }

        // Severity = max(firmware enum, kPa fallback). The kPa net is what
        // catches firmwares whose pressureState stays stuck at 0. Direction
        // (under/over) is taken from kPa when we have a real reading; the enum's
        // 1=OVER/2=UNDER is only a fallback for the direction when kPa is absent.
        int level = 0;
        boolean under = false, over = false;
        if (enumAlarm) {
            level = 1;
            over = enumOver;
            under = enumUnder;
        }
        if (kPaValid) {
            if (kPa <= lowAlertKpa) { level = 2; under = true; over = false; }
            else if (kPa < lowWarnKpa) { level = Math.max(level, 1); under = true; over = false; }
            else if (kPa > highWarnKpa) { level = Math.max(level, 1); over = true; under = false; }
            // else: kPa is in the normal band. It does NOT clear an enum alarm
            // (level stays 1 from enumAlarm above).
        }

        if (level == 0) {
            // Normal reading, but re-arm ONLY on positive proof of normal, not
            // mere absence of an alarm. kPa is ground truth, the enum is only
            // trusted where kPa isn't answering:
            //   - kPa valid and in-band -> confirmed normal.
            //   - kPa dead (invalid for >= KPA_DEAD_STREAK reads) but a proven-live
            //     enum reads 0 -> confirmed normal.
            //   - kPa merely dropped out briefly -> NOT confirmed, even if a proven
            //     enum reads 0: hold the latch instead.
            //   - stuck-at-0 enum never proven + kPa invalid -> NOT confirmed.
            boolean kPaDead = kpaInvalidStreak[i] >= KPA_DEAD_STREAK;
            boolean normalConfirmed = kPaValid
                    || (stateValid && enumEverWorked[i] && kPaDead);
            if (!normalConfirmed) return null; // hold latch + streaks; no re-arm, no reset

            warnStreak[i] = 0;
            critStreak[i] = 0;
            if (latchedLevel[i] != 0) {
                // Hysteresis: inside the margin the tyre is "not yet recovered" and the
                // re-arm count restarts. Without kPa there is no margin to apply.
                // A band narrower than twice the margin caps it at half the band.
                int margin = Math.max(0, Math.min(REARM_HYSTERESIS_KPA, (highWarnKpa - lowWarnKpa) / 2));
                boolean cleared = !kPaValid || (latchedOver[i]
                        ? kPa <= highWarnKpa - margin
                        : kPa >= lowWarnKpa + margin);
                if (!cleared) {
                    normalStreak[i] = 0;
                } else if (++normalStreak[i] >= REARM_STREAK) {
                    unlatch(i);
                    return new Result(0, false, true);
                }
            }
            return null;
        }

        // Abnormal reading. Advance monotone per-severity streaks: any abnormal
        // read (level>=1) advances warnStreak; only a deflated read (level==2)
        // advances critStreak. A read that drops from CRITICAL back to WARN
        // resets critStreak while warnStreak keeps climbing, so boundary flapping
        // still holds WARN and a lone deflation spike can't fire CRITICAL.
        // A kPa reading in the opposite direction is a new alarm, not the latched one.
        boolean kPaOutOfBand = kPaValid
                && (kPa <= lowAlertKpa || kPa < lowWarnKpa || kPa > highWarnKpa);
        if (kPaOutOfBand && latchedLevel[i] != 0 && latchedOver[i] != over) unlatch(i);
        normalStreak[i] = 0;
        warnStreak[i]++;
        if (level >= 2) critStreak[i]++; else critStreak[i] = 0;

        // WARN may fire on the first read when the firmware enum confirms it
        // (already firmware-debounced); a kPa-only WARN waits for a confirming
        // read. CRITICAL is ALWAYS kPa-derived, so it ALWAYS waits for a
        // confirming read.
        int warnRequired = enumAlarm ? 1 : FIRE_STREAK;
        int critRequired = FIRE_STREAK;

        // The severity we're allowed to fire is the HIGHEST whose own streak has
        // met its required count. Check CRITICAL first, then WARN.
        int fireLevel = 0;
        if (level >= 2 && critStreak[i] >= critRequired) fireLevel = 2;
        else if (warnStreak[i] >= warnRequired) fireLevel = 1;

        // Notify only on strict escalation above the latched level. A
        // same-or-lower fireLevel while already latched is the persisting alarm.
        if (fireLevel > latchedLevel[i]) {
            latchedLevel[i] = fireLevel;
            latchedOver[i] = over;
            latchedAtMs[i] = nowMs;
            latchedLimitKpa[i] = over ? highWarnKpa : lowWarnKpa;
            delivered[i] = false;
            dirty = true;
            return new Result(fireLevel, over, false);
        }
        return null;
    }

    /** Undo a fire whose notification could not be published, so the next abnormal read retries. */
    void rollback(int i) {
        latchedLevel[i] = 0;
        delivered[i] = false;
        dirty = true;
    }

    /** The push for the wheel's current latch was accepted by a live bus, so it may be persisted. */
    void markDelivered(int i) {
        if (latchedLevel[i] == 0) return;
        delivered[i] = true;
        dirty = true;
    }

    /** Stop reading and writing the latch file (the process cannot use it). */
    void disablePersistence() {
        persistenceDisabled = true;
    }

    private void unlatch(int i) {
        latchedLevel[i] = 0;
        delivered[i] = false;
        warnStreak[i] = 0;
        critStreak[i] = 0;
        normalStreak[i] = 0;
        dirty = true;
    }

    int latchedLevel(int i) {
        return latchedLevel[i];
    }

    /** True when the latch changed since the last {@link #saveTo}. */
    boolean isDirty() {
        return dirty;
    }

    /** Best effort; a failed read leaves every wheel un-latched. Entries older than {@link #RESTORE_MAX_AGE_MS} are dropped. */
    void restoreFrom(File file, long nowMs) {
        if (persistenceDisabled || nowMs < CLOCK_FLOOR_MS) return;
        try {
            if (file == null || !file.isFile()) return;
            JSONArray wheels = new JSONObject(
                    new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).getJSONArray("wheels");
            for (int i = 0; i < 4 && i < wheels.length(); i++) {
                JSONObject w = wheels.getJSONObject(i);
                int level = w.optInt("level", 0);
                long atMs = w.optLong("atMs", 0L);
                long age = nowMs - atMs;
                if (level < 1 || level > 2 || atMs < CLOCK_FLOOR_MS
                        || age < 0L || age > RESTORE_MAX_AGE_MS) continue;
                latchedLevel[i] = level;
                latchedOver[i] = w.optBoolean("over", false);
                latchedAtMs[i] = atMs;
                latchedLimitKpa[i] = w.optInt("limit", 0);
                delivered[i] = true;
            }
        } catch (Throwable ignored) {
            // A corrupt file must never block the alarms.
        }
    }

    /**
     * Best effort atomic write. Returns false when the write failed; persistence is then
     * disabled for the rest of the process, so the caller logs once and nothing retries.
     */
    boolean saveTo(File file) {
        if (persistenceDisabled) {
            dirty = false;
            return true;
        }
        try {
            JSONArray wheels = new JSONArray();
            for (int i = 0; i < 4; i++) {
                // An undelivered fire or an untrusted (1970) stamp is stored as un-latched.
                boolean keep = delivered[i] && latchedAtMs[i] >= CLOCK_FLOOR_MS;
                wheels.put(new JSONObject().put("level", keep ? latchedLevel[i] : 0)
                        .put("over", latchedOver[i]).put("atMs", latchedAtMs[i])
                        .put("limit", latchedLimitKpa[i]));
            }
            String json = new JSONObject().put("wheels", wheels).toString();
            File tmp = new File(file.getPath() + ".tmp");
            try (OutputStreamWriter writer = new OutputStreamWriter(
                    new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                writer.write(json);
            }
            if (!tmp.renameTo(file)) {
                try (OutputStreamWriter writer = new OutputStreamWriter(
                        new FileOutputStream(file), StandardCharsets.UTF_8)) {
                    writer.write(json);
                }
                tmp.delete();
            }
            dirty = false;
            return true;
        } catch (Throwable t) {
            // Persistence only avoids duplicate pushes; it must never gate the alarms.
            persistenceDisabled = true;
            dirty = false;
            return false;
        }
    }
}
