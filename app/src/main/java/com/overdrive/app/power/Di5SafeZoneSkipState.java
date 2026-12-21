package com.overdrive.app.power;

import android.os.SystemClock;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.monitor.GpsMonitor;
import com.overdrive.app.remoteaccess.ProximitySafeZonePolicy;
import com.overdrive.app.surveillance.SafeLocationManager;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Two-stage, cross-process state for "skip parked keep-alive in safe zones".
 *
 * <p>Only CameraDaemon has the live GPS fix and the saved zone geometry, so it
 * publishes a short-lived candidate for the current location while ACC is on.
 * {@code acc_sentry_daemon} latches that candidate once at ACC-off into a park
 * decision; every process then reads the same latched decision for the whole
 * park. The latch is cleared at ACC-on and on the next park decision. Both
 * files carry the kernel boot id so a record from before a reboot is never
 * trusted.
 */
public final class Di5SafeZoneSkipState {

    public static final String DEFAULT_CANDIDATE_PATH =
            ScratchRoot.path("overdrive_di5_keepalive.safe_zone.candidate");
    public static final String DEFAULT_LATCH_PATH =
            ScratchRoot.path("overdrive_di5_keepalive.safe_zone.latch");
    /** A candidate older than the GPS fix-age limit cannot start a park. */
    public static final long CANDIDATE_MAX_AGE_MS = 30_000L;
    static final long CANDIDATE_REFRESH_MS = 10_000L;
    private static final long MAX_FILE_BYTES = 4096L;

    private static String lastCandidateKey = "";
    private static long lastCandidateWriteElapsedMs = Long.MIN_VALUE;

    private Di5SafeZoneSkipState() {}

    static final class Decision {
        final boolean skip;
        final String zoneId, zoneName;
        final long atElapsedMs;
        final String bootId;

        Decision(boolean skip, String zoneId, String zoneName,
                 long atElapsedMs, String bootId) {
            this.skip = skip;
            this.zoneId = zoneId == null ? "" : zoneId;
            this.zoneName = zoneName == null ? "" : zoneName;
            this.atElapsedMs = atElapsedMs;
            this.bootId = bootId == null ? "" : bootId;
        }

        JSONObject toJson() throws Exception {
            return new JSONObject()
                    .put("skip", skip)
                    .put("zoneId", zoneId)
                    .put("zoneName", zoneName)
                    .put("at", atElapsedMs)
                    .put("bootId", bootId);
        }

        static Decision read(JSONObject o, long nowElapsedMs, long maxAgeMs,
                             String currentBootId) {
            if (o == null || !o.optBoolean("skip", false)) return null;
            String boot = o.optString("bootId", "");
            if (currentBootId == null || currentBootId.isEmpty()
                    || !currentBootId.equals(boot)) return null;
            long at = o.optLong("at", Long.MIN_VALUE);
            if (maxAgeMs >= 0L) {
                long age = nowElapsedMs - at;
                if (age < 0L || age > maxAgeMs) return null;
            }
            return new Decision(true, o.optString("zoneId", ""),
                    o.optString("zoneName", ""), at, boot);
        }
    }

    /**
     * CameraDaemon GPS hook: publish whether the current live fix is inside one
     * of the selected zones. Only a fresh live fix from this boot can produce a
     * candidate; unknown, stale or cached fixes remove it.
     */
    public static void observeCameraLocation() {
        try {
            Di5ParkedKeepAliveSettings settings =
                    Di5ParkedKeepAliveSettings.fromSurveillance(
                            UnifiedConfigManager.getSurveillance(), false);
            if (!settings.isSkipSafeZonesEffective()) {
                clearCandidateIfPresent();
                return;
            }
            List<ProximitySafeZonePolicy.Zone> zones = new ArrayList<>();
            for (SafeLocationManager.ZoneSnapshot zone
                    : SafeLocationManager.getInstance().getGeometrySnapshot()) {
                zones.add(new ProximitySafeZonePolicy.Zone(zone.id, zone.name,
                        zone.latitude, zone.longitude, zone.radiusMeters,
                        zone.geometryValid));
            }
            ProximitySafeZonePolicy.Fix fix = null;
            GpsMonitor.GpsFixSnapshot snapshot =
                    GpsMonitor.getInstance().getFixSnapshot();
            if (snapshot != null && snapshot.hasLocation()) {
                long ageMs = GpsMonitor.fixAgeMs(snapshot);
                if (ageMs >= 0L) {
                    fix = new ProximitySafeZonePolicy.Fix(snapshot.latitude,
                            snapshot.longitude, snapshot.accuracy, ageMs);
                }
            }
            Di5SafeZoneSkipPolicy.Result result =
                    Di5SafeZoneSkipPolicy.evaluate(settings.safeZoneIds, zones, fix);
            if (!result.isInside()) {
                clearCandidateIfPresent();
                return;
            }
            long nowElapsed = SystemClock.elapsedRealtime();
            String bootId = AdbRecoveryLease.currentBootId();
            String key = bootId + '|' + result.state + '|' + result.reason
                    + '|' + result.zoneId + '|' + result.zoneName;
            if (key.equals(lastCandidateKey)
                    && lastCandidateWriteElapsedMs != Long.MIN_VALUE
                    && nowElapsed >= lastCandidateWriteElapsedMs
                    && nowElapsed - lastCandidateWriteElapsedMs < CANDIDATE_REFRESH_MS) {
                return;
            }
            Decision decision = new Decision(true, result.zoneId, result.zoneName,
                    nowElapsed, bootId);
            if (writeDecision(defaultCandidateFile(), decision)) {
                lastCandidateKey = key;
                lastCandidateWriteElapsedMs = nowElapsed;
            }
        } catch (Throwable ignored) {
            clearCandidateIfPresent();
        }
    }

    /** Called once at ACC-off in acc_sentry_daemon: latch the camera decision for the park. */
    public static Di5SafeZoneSkipPolicy.Result latchForCurrentPark() {
        return latchForPark(defaultCandidateFile(), defaultLatchFile(),
                SystemClock.elapsedRealtime(), AdbRecoveryLease.currentBootId());
    }

    static Di5SafeZoneSkipPolicy.Result latchForPark(File candidateFile,
            File latchFile, long nowElapsedMs, String bootId) {
        try {
            Decision candidate = readDecision(candidateFile, nowElapsedMs,
                    CANDIDATE_MAX_AGE_MS, bootId);
            if (candidate != null) {
                Decision latched = new Decision(true, candidate.zoneId,
                        candidate.zoneName, nowElapsedMs, bootId);
                if (writeDecision(latchFile, latched)) {
                    return Di5SafeZoneSkipPolicy.Result.inside(
                            candidate.zoneId, candidate.zoneName);
                }
            }
            clearFile(latchFile);
            return Di5SafeZoneSkipPolicy.Result.disabled();
        } catch (Throwable ignored) {
            clearFile(latchFile);
            return Di5SafeZoneSkipPolicy.Result.disabled();
        }
    }

    /** The decision latched for the current park, or a disabled result. */
    public static Di5SafeZoneSkipPolicy.Result latchedDecision() {
        Decision d = readDecision(defaultLatchFile(), 0L, -1L,
                AdbRecoveryLease.currentBootId());
        return d == null ? Di5SafeZoneSkipPolicy.Result.disabled()
                : Di5SafeZoneSkipPolicy.Result.inside(d.zoneId, d.zoneName);
    }

    /** True while the current park's latch says the parked holds are skipped. */
    public static boolean isLatchActive() {
        return readDecision(defaultLatchFile(), 0L, -1L,
                AdbRecoveryLease.currentBootId()) != null;
    }

    /** Status reason for the latched skip decision, or empty when not skipped. */
    public static String latchedReason() {
        Decision d = readDecision(defaultLatchFile(), 0L, -1L,
                AdbRecoveryLease.currentBootId());
        if (d == null) return "";
        String name = d.zoneName.isEmpty() ? d.zoneId : d.zoneName;
        return "skipped: in safe zone " + name;
    }

    /** Clear the park latch (ACC-on edges and park selection changes). */
    public static void clearLatch() {
        clearFile(defaultLatchFile());
    }

    static boolean writeCandidate(File file, Di5SafeZoneSkipPolicy.Result result,
                                  long nowElapsedMs, String bootId) {
        if (result == null || !result.isInside()) {
            clearFile(file);
            return true;
        }
        return writeDecision(file, new Decision(true, result.zoneId,
                result.zoneName, nowElapsedMs, bootId));
    }

    static Decision readDecision(File file, long nowElapsedMs, long maxAgeMs,
                                 String currentBootId) {
        try {
            if (file == null || !file.isFile()
                    || file.length() <= 0L || file.length() > MAX_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file.toPath());
            JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            return Decision.read(json, nowElapsedMs, maxAgeMs, currentBootId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean writeDecision(File file, Decision decision) {
        if (file == null || decision == null) return false;
        File tmp = new File(file.getAbsolutePath() + ".tmp");
        try {
            File dir = file.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                return false;
            }
            byte[] bytes = decision.toJson().toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp, false)) {
                out.write(bytes);
            }
            try {
                Files.move(tmp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                Files.move(tmp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            try { file.setReadable(true, false); } catch (Throwable ignored) {}
            return true;
        } catch (Throwable ignored) {
            try { tmp.delete(); } catch (Throwable ignoredDelete) {}
            return false;
        }
    }

    static void clearFile(File file) {
        try {
            if (file != null && file.exists()) file.delete();
        } catch (Throwable ignored) {
        }
    }

    private static void clearCandidateIfPresent() {
        clearFile(defaultCandidateFile());
        lastCandidateKey = "";
        lastCandidateWriteElapsedMs = Long.MIN_VALUE;
    }

    private static File defaultCandidateFile() {
        return new File(DEFAULT_CANDIDATE_PATH);
    }

    private static File defaultLatchFile() {
        return new File(DEFAULT_LATCH_PATH);
    }
}
