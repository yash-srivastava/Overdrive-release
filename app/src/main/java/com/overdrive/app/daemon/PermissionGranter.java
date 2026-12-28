package com.overdrive.app.daemon;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Shell-based permission granter for daemon processes.
 * 
 * Grants all manifest-declared permissions via `pm grant` shell commands.
 * Belt-and-suspenders approach alongside PermissionBypassContext:
 * - PermissionBypassContext fakes PERMISSION_GRANTED for our own process
 * - PermissionGranter actually grants permissions at the OS level via shell
 * 
 * This handles cases where BYD HAL native code checks permissions outside
 * our context wrapper (e.g., deep in the system_server or HAL layer).
 * 
 * pm grant works from UID 2000 (shell) which is what our daemons run as.
 * Only runtime (dangerous) and development permissions are changeable that way; which ones those are is read in
 * process from each permission's protection level, so the signature-level majority costs no process at all, and the
 * few real grants left go to one shell together.
 */
public final class PermissionGranter {

    private static final String TAG = "PermissionGranter";
    private static boolean hasRun = false;
    private static Thread grantThread;
    /** The shell issuing this start's real grants, while it runs (cancel() ends it). */
    private static volatile Process grantShell;

    /** One permission's fate this start ({@link #decide}). */
    static final int HELD = 0;
    static final int GRANT = 1;
    /** The system defines no such permission ("Unknown permission"). */
    static final int SKIP_UNKNOWN = 2;
    /** Our package doesn't request it ("has not requested permission"). */
    static final int SKIP_NOT_REQUESTED = 3;
    /** Install-time only: normal, signature, privileged ("not a changeable permission type"). */
    static final int SKIP_NOT_CHANGEABLE = 4;

    /** {@link Lookup#protectionLevel} for a permission the system doesn't define. */
    static final int NOT_DEFINED = Integer.MIN_VALUE;

    /** Marks each grant's exit code in the batch shell's output. */
    static final String RESULT_MARK = "@@od-grant ";

    /** A permission's protection level as the package manager reports it. */
    interface Lookup {
        /** The permission's {@link PermissionInfo#protectionLevel}, or {@link #NOT_DEFINED}; throws when unreadable. */
        int protectionLevel(String permission) throws Exception;
    }

    /**
     * All permissions declared in our AndroidManifest that we attempt to grant.
     * BYD HAL permissions are custom permissions defined by the BYD system image.
     * pm grant works for normal/dangerous permissions; install-time ones are skipped.
     */
    private static final String[] ALL_PERMISSIONS = {
        // --- Android standard ---
        "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO",
        "android.permission.WRITE_SECURE_SETTINGS",
        "android.permission.READ_LOGS",
        "android.permission.WRITE_SETTINGS",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.DEVICE_ACC",
        "android.permission.DEVICE_POWER",
        "android.permission.VIBRATE",
        // Standard Bluetooth read access for the automation Bluetooth trigger. On
        // targetSdk 25 these are normal (install-time) perms auto-granted at install,
        // so pm grant typically reports "not a changeable permission" (→ skipped,
        // harmless); listed here so the grant is attempted anyway and intent is clear.
        "android.permission.BLUETOOTH",
        "android.permission.BLUETOOTH_ADMIN",
        "android.permission.BLUETOOTH_CONNECT",
        "android.permission.BLUETOOTH_SCAN",

        // --- BYD HAL: core vehicle subsystems ---
        "android.permission.BYDAUTO_AC_COMMON",
        "android.permission.BYDAUTO_AC_GET",
        "android.permission.BYDAUTO_AC_SET",
        "android.permission.BYDAUTO_BODYWORK_COMMON",
        "android.permission.BYDAUTO_BODYWORK_GET",
        "android.permission.BYDAUTO_BODYWORK_SET",
        "android.permission.BYDAUTO_INSTRUMENT_COMMON",
        "android.permission.BYDAUTO_INSTRUMENT_GET",
        "android.permission.BYDAUTO_INSTRUMENT_SET",
        "android.permission.BYDAUTO_ENGINE_COMMON",
        "android.permission.BYDAUTO_ENGINE_GET",
        "android.permission.BYDAUTO_ENGINE_SET",
        "android.permission.BYDAUTO_CHARGING_COMMON",
        "android.permission.BYDAUTO_CHARGING_GET",
        "android.permission.BYDAUTO_CHARGING_SET",
        "android.permission.BYDAUTO_BMS_COMMON",
        "android.permission.BYDAUTO_BMS_GET",
        "android.permission.BYDAUTO_STATISTIC_COMMON",
        "android.permission.BYDAUTO_STATISTIC_GET",
        "android.permission.BYDAUTO_STATISTIC_SET",
        "android.permission.BYDAUTO_SPEED_COMMON",
        "android.permission.BYDAUTO_SPEED_GET",
        "android.permission.BYDAUTO_SPEED_SET",
        "android.permission.BYDAUTO_GEARBOX_COMMON",
        "android.permission.BYDAUTO_GEARBOX_GET",
        "android.permission.BYDAUTO_LIGHT_COMMON",
        "android.permission.BYDAUTO_LIGHT_GET",
        "android.permission.BYDAUTO_LIGHT_SET",
        "android.permission.BYDAUTO_ENERGY_COMMON",
        "android.permission.BYDAUTO_ENERGY_GET",
        "android.permission.BYDAUTO_ENERGY_SET",
        "android.permission.BYDAUTO_TYRE_COMMON",
        "android.permission.BYDAUTO_TYRE_GET",
        "android.permission.BYDAUTO_TYRE_SET",
        "android.permission.BYDAUTO_RADAR_COMMON",
        "android.permission.BYDAUTO_RADAR_GET",
        "android.permission.BYDAUTO_RADAR_SET",
        "android.permission.BYDAUTO_SETTING_COMMON",
        "android.permission.BYDAUTO_SETTING_GET",
        "android.permission.BYDAUTO_SETTING_SET",
        "android.permission.BYDAUTO_DOOR_LOCK_COMMON",
        "android.permission.BYDAUTO_DOOR_LOCK_GET",
        "android.permission.BYDAUTO_DOOR_LOCK_SET",
        "android.permission.BYDAUTO_SAFETY_BELT_COMMON",
        "android.permission.BYDAUTO_SAFETY_BELT_GET",
        "android.permission.BYDAUTO_SAFETY_BELT_SET",
        "android.permission.BYDAUTO_SEAT_COMMON",
        "android.permission.BYDAUTO_SEAT_GET",
        "android.permission.BYDAUTO_SEAT_SET",
        "android.permission.BYDAUTO_SENSOR_GET",
        "android.permission.BYDAUTO_SENSOR_SET",
        "android.permission.BYDAUTO_PM2P5_COMMON",
        "android.permission.BYDAUTO_PM2P5_GET",
        "android.permission.BYDAUTO_PM2P5_SET",
        "android.permission.BYDAUTO_MULTIMEDIA_COMMON",
        "android.permission.BYDAUTO_MULTIMEDIA_GET",
        "android.permission.BYDAUTO_MULTIMEDIA_SET",
        "android.permission.BYDAUTO_AUDIO_COMMON",
        "android.permission.BYDAUTO_AUDIO_GET",
        "android.permission.BYDAUTO_AUDIO_SET",
        "android.permission.BYDAUTO_PANORAMA_COMMON",
        "android.permission.BYDAUTO_PANORAMA_GET",
        "android.permission.BYDAUTO_PANORAMA_SET",
        "android.permission.BYDAUTO_TIME_COMMON",
        "android.permission.BYDAUTO_TIME_GET",
        "android.permission.BYDAUTO_TIME_SET",
        "android.permission.BYDAUTO_OTA_GET",
        "android.permission.BYDAUTO_OTA_SET",
        "android.permission.BYDAUTO_POWER_GET",
        "android.permission.BYDAUTO_POWER_SET",
        "android.permission.BYDAUTO_ADAS_GET",
        "android.permission.BYDAUTO_ADAS_SET",
        "android.permission.BYDAUTO_WIPER_GET",
        "android.permission.BYDAUTO_WIPER_SET",
        "android.permission.BYDAUTO_REAR_VIEW_MIRROR_GET",
        "android.permission.BYDAUTO_REAR_VIEW_MIRROR_SET",
        "android.permission.BYDAUTO_VEHICLE_DATA_GET",
        "android.permission.BYDAUTO_VEHICLE_DATA_SET",
        "android.permission.BYDAUTO_SRS_COMMON",
        "android.permission.BYDAUTO_SRS_GET",
        "android.permission.BYDAUTO_SRS_SET",

        // --- BYD HAL: extended ---
        "android.permission.BYDAUTO_SECURITY_GET",
        "android.permission.BYDAUTO_COLLISION_GET",
        "android.permission.BYDAUTO_COLLISION_SET",
        "android.permission.BYDAUTO_LOCATION_GET",
        "android.permission.BYDAUTO_LOCATION_SET",
        "android.permission.BYDAUTO_VIDEO_GET",
        "android.permission.BYDAUTO_VIDEO_SET",
        "android.permission.BYDAUTO_AUX_GET",
        "android.permission.BYDAUTO_AUX_SET",
        "android.permission.BYDAUTO_BLUETOOTH_GET",
        "android.permission.BYDAUTO_BLUETOOTH_SET",
        "android.permission.BYDAUTO_RADIO_GET",
        "android.permission.BYDAUTO_RADIO_SET",
        "android.permission.BYDAUTO_SPECIAL_GET",
        "android.permission.BYDAUTO_SPECIAL_SET",
        "android.permission.BYDAUTO_REMINDER_GET",
        "android.permission.BYDAUTO_REMINDER_SET",
        "android.permission.BYDAUTO_VERSION_GET",
        "android.permission.BYDAUTO_VERSION_SET",
        "android.permission.BYDAUTO_FUNCNOTICE_GET",
        "android.permission.BYDAUTO_FUNCNOTICE_SET",
        "android.permission.BYDAUTO_PHONE_GET",
        "android.permission.BYDAUTO_PHONE_SET",
        "android.permission.BYDAUTO_MOTOR_GET",
        "android.permission.BYDAUTO_MOTOR_SET",
        "android.permission.BYDAUTO_CPUTEMPRATURE_SET",
        "android.permission.BYDAUTO_QCFS_GET",
        "android.permission.BYDAUTO_QCFS_SET",
        "android.permission.BYDAUTO_SIGNAL_SET",
        "android.permission.BYDAUTO_RESCUE_GET",
        "android.permission.BYDAUTO_RESCUE_SET",
        "android.permission.BYDAUTO_TEST_GET",
        "android.permission.BYDAUTO_TEST_SET",
        "android.permission.BYDAUTO_DTC_GET",
        "android.permission.BYDAUTO_DTC_SET",
        "android.permission.BYDAUTO_BIGDATA_GET",
        "android.permission.BYDAUTO_YUN_GET",
        "android.permission.BYDAUTO_GB_GET",
        "android.permission.BYDAUTO_RSE_GET",
        "android.permission.BYDAUTO_RSE_SET",
        "android.permission.BYDAUTO_MQTT_GET",
        "android.permission.BYDAUTO_MQTT_SET",

        // --- BYD non-HAL ---
        "android.permission.BYD_CAMERA",
        "android.permission.BYDACQUISITION_SEND_BUFFER",
        "android.permission.BYDACQUISITION_SEND_FILE",
        "android.permission.BYDDIAGNOSTIC_SEND_BUFFER",
    };

    private static final String[] DILINK5_PERMISSIONS = {
        "android.permission.BYDAUTO_SENSOR_COMMON",
        "android.permission.BYDAUTO_OTA_COMMON",
        "android.permission.BYDAUTO_POWER_COMMON",
        "android.permission.BYDAUTO_REAR_VIEW_MIRROR_COMMON",
        "android.permission.BYDAUTO_MOTOR_COMMON",
        "android.permission.BYDAUTO_VEHICLEHEALTH_COMMON",
        "android.permission.BYDAUTO_VEHICLEHEALTH_GET",
        "android.permission.BYD",
    };

    private PermissionGranter() {}

    /** {@link #grantAllPermissions(String, PackageManager)} without a package manager: all not held go to the shell. */
    public static void grantAllPermissions(String packageName) {
        grantAllPermissions(packageName, null);
    }

    /**
     * Grant all manifest permissions via shell.
     * Runs on a background thread to avoid blocking daemon startup.
     * Safe to call multiple times — only runs once.
     *
     * <p>Each start reads the live state (one {@code dumpsys package}, no "done" marker: see issue #178), skips what
     * is already held, and reads the rest's protection levels from the package manager in this process: only a
     * dangerous, development or app-op permission can be changed by {@code pm grant}, so the signature-level majority
     * (114 of 147 on a DiLink 3, each a {@code sh} fork, a {@code cmd} fork, a PMS binder call and a 50 ms sleep, 35 s
     * on top of the camera HAL's start in the car log of 2026-12-16) is skipped in process, counted as before. What is
     * left goes to ONE shell, one {@code pm grant} after another, with the same reading of each result as before.
     * Without a package manager (or when it can't say) a permission is tried, as before.
     *
     * <p>pm grant requires UID 0 (root) or UID 2000 (shell). Our daemons run as UID 2000 so this works.
     *
     * @param packageName the app package name
     * @param pm the daemon's package manager, for the protection levels; null tries every permission not held
     */
    public static void grantAllPermissions(String packageName, @Nullable PackageManager pm) {
        if (hasRun) return;
        hasRun = true;
        final String[] permissions = permissionsForCurrentMode();

        grantThread = new Thread(() -> grantNow(packageName, permissions, pm), "PermissionGranter");
        grantThread.setDaemon(true);
        grantThread.start();
    }

    private static void grantNow(String packageName, String[] permissions, @Nullable PackageManager pm) {
        log("Granting permissions for " + packageName
            + " (UID " + android.os.Process.myUid() + ", " + permissions.length + " total)");
        long start = System.currentTimeMillis();

        // One dumpsys read instead of speculative grants for permissions the app already holds. Reading live
        // state (rather than persisting a "done" marker) keeps this self-correcting if a permission is ever
        // revoked (issue #178).
        Set<String> alreadyGranted = readGrantedPermissions(packageName);
        // Intersect with our grant list before logging so the count here matches the "already held" counter in
        // the Done line — dumpsys also reports grants we never attempt (auto-granted install-time and vendor
        // permissions outside ALL_PERMISSIONS).
        alreadyGranted.retainAll(Arrays.asList(permissions));
        if (!alreadyGranted.isEmpty()) {
            log("dumpsys: " + alreadyGranted.size() + " of " + permissions.length
                + " grant-list permissions already held — skipping those");
        }

        Lookup lookup = pm == null ? null : devicePermissions(pm);
        Set<String> requested = pm == null ? null : requestedPermissions(pm, packageName);
        int[] counts = new int[SKIP_NOT_CHANGEABLE + 1];
        List<String> toGrant = new ArrayList<>();
        for (String permission : permissions) {
            // Check if daemon is shutting down — spawn nothing more
            if (Thread.currentThread().isInterrupted()) {
                log("Interrupted — aborting remaining grants");
                toGrant.clear();
                break;
            }
            int fate = decide(permission, alreadyGranted, requested, lookup);
            counts[fate]++;
            if (fate == GRANT) toGrant.add(permission);
        }

        int granted = 0;
        int failed = 0;
        int skipped = counts[SKIP_UNKNOWN] + counts[SKIP_NOT_REQUESTED] + counts[SKIP_NOT_CHANGEABLE];
        List<String> failures = new ArrayList<>();
        if (!toGrant.isEmpty()) {
            int[] results = execGrants(packageName, toGrant);
            for (int i = 0; i < results.length; i++) {
                if (results[i] == 0) {
                    granted++;
                } else if (results[i] == -2) {
                    skipped++;
                } else {
                    failed++;
                    failures.add(shortName(toGrant.get(i)));
                }
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        log("Done in " + elapsed + "ms: " + counts[HELD] + " already held, "
            + granted + " granted, " + skipped + " skipped, " + failed + " failed ("
            + (pm == null ? "no package manager: " : "")
            + toGrant.size() + " tried in one shell; without a shell " + counts[SKIP_NOT_CHANGEABLE]
            + " not changeable, " + counts[SKIP_UNKNOWN] + " unknown, " + counts[SKIP_NOT_REQUESTED]
            + " not requested)");
        if (!failures.isEmpty() && failures.size() <= 15) {
            log("Failed: " + String.join(", ", failures));
        } else if (!failures.isEmpty()) {
            log("Failed: " + failures.size() + " permissions");
        }
    }

    /**
     * What this start does with {@code permission}: held already (dumpsys), skipped where {@code pm grant} could only
     * refuse it (the same three refusals {@link #resultOf} reads from its output), else granted. A permission whose
     * level or request can't be read is tried, as before: {@code lookup} or {@code requested} null means unknown.
     */
    static int decide(String permission, Set<String> held, @Nullable Set<String> requested,
                      @Nullable Lookup lookup) {
        if (held.contains(permission)) return HELD;
        int level;
        try {
            if (lookup == null) return GRANT;
            level = lookup.protectionLevel(permission);
        } catch (Exception unreadable) {
            return GRANT;
        }
        if (level == NOT_DEFINED) return SKIP_UNKNOWN;
        if (requested != null && !requested.contains(permission)) return SKIP_NOT_REQUESTED;
        return changeable(level) ? GRANT : SKIP_NOT_CHANGEABLE;
    }

    /**
     * Whether {@code pm grant} can change a permission of this protection level: a runtime (dangerous) one, or one
     * with the development flag (WRITE_SECURE_SETTINGS, READ_LOGS). App-op ones are tried too, as before (a refusal
     * costs one line of the shared shell, a missed grant would cost the feature).
     */
    static boolean changeable(int protectionLevel) {
        int base = protectionLevel & PermissionInfo.PROTECTION_MASK_BASE;
        int flags = protectionLevel & PermissionInfo.PROTECTION_MASK_FLAGS;
        return base == PermissionInfo.PROTECTION_DANGEROUS
            || (flags & (PermissionInfo.PROTECTION_FLAG_DEVELOPMENT | PermissionInfo.PROTECTION_FLAG_APPOP)) != 0;
    }

    /** The package manager's protection levels (binder calls in this process, no fork). */
    private static Lookup devicePermissions(PackageManager pm) {
        return permission -> {
            try {
                PermissionInfo info = pm.getPermissionInfo(permission, 0);
                if (info == null) throw new IllegalStateException("no info");
                return info.protectionLevel;
            } catch (PackageManager.NameNotFoundException unknown) {
                return NOT_DEFINED;
            }
        };
    }

    /** The permissions our manifest requests, or null when the package manager can't say (then none is skipped). */
    @Nullable
    private static Set<String> requestedPermissions(PackageManager pm, String packageName) {
        try {
            PackageInfo info = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS);
            String[] names = info != null ? info.requestedPermissions : null;
            if (names == null || names.length == 0) return null;
            Set<String> out = new HashSet<>();
            Collections.addAll(out, names);
            return out;
        } catch (Throwable unreadable) {
            return null;
        }
    }

    private static String[] permissionsForCurrentMode() {
        if (!com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
            return ALL_PERMISSIONS;
        }
        String[] permissions = java.util.Arrays.copyOf(
                ALL_PERMISSIONS, ALL_PERMISSIONS.length + DILINK5_PERMISSIONS.length);
        System.arraycopy(
                DILINK5_PERMISSIONS,
                0,
                permissions,
                ALL_PERMISSIONS.length,
                DILINK5_PERMISSIONS.length);
        return permissions;
    }
    
    /**
     * Stop the permission granter thread if it's still running.
     * Called from the shutdown hook to prevent orphaned pm grant processes
     * from continuing to hammer PMS after the daemon exits.
     */
    public static void cancel() {
        if (grantThread != null && grantThread.isAlive()) {
            grantThread.interrupt();
            Process shell = grantShell;
            if (shell != null) shell.destroy();
            log("Cancelled — no more pm grant processes will be spawned");
        }
    }

    /**
     * Grants {@code permissions} from ONE shell, in order (each {@code pm grant} waits for the last, so PMS sees one
     * call at a time, as with the old per-grant throttle). Returns each one's result as {@link #resultOf} reads it;
     * a permission the shell never reached (it died, or was cancelled) counts as failed.
     */
    private static int[] execGrants(String packageName, List<String> permissions) {
        int[] results = new int[permissions.size()];
        Arrays.fill(results, -1);
        if (Thread.currentThread().isInterrupted()) return results;
        Process process = null;
        try {
            String script = grantScript(packageName, com.overdrive.app.util.ShellUser.flag(), permissions);
            process = Runtime.getRuntime().exec(
                new String[]{"sh", "-c", com.overdrive.app.util.ScratchRoot.remap(script)});
            grantShell = process;
            StringBuilder output = new StringBuilder(256 * permissions.size());
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }
            process.waitFor();
            return parseGrantResults(output.toString(), permissions.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return results;
        } catch (Exception e) {
            log("Grant shell failed (" + e.getMessage() + ")");
            return results;
        } finally {
            grantShell = null;
            if (process != null) process.destroy();
        }
    }

    /**
     * The batch shell's script: for each permission {@code pm grant [--user N] <pkg> <perm>}, then its exit code on
     * a line of its own after {@link #RESULT_MARK}. A name that isn't a plain permission name is left out, so it can
     * never reach the shell as anything else; its result then reads as failed.
     */
    static String grantScript(String packageName, String userFlag, List<String> permissions) {
        StringBuilder sb = new StringBuilder(96 * permissions.size());
        String user = userFlag == null || userFlag.isEmpty() ? "" : userFlag + " ";
        for (int i = 0; i < permissions.size(); i++) {
            String permission = permissions.get(i);
            if (plainName(packageName) && plainName(permission)) {
                sb.append("pm grant ").append(user).append(packageName).append(' ').append(permission)
                    .append(" 2>&1; r=$?; ");
            } else {
                sb.append("r=1; ");
            }
            sb.append("echo; echo \"").append(RESULT_MARK).append(i).append(" $r\"; ");
        }
        return sb.toString();
    }

    /**
     * Each grant's result from the batch shell's output ({@link #grantScript}): 0 granted, -2 not grantable (the
     * same refusals the per-grant path read), -1 failed or never reached.
     */
    static int[] parseGrantResults(@Nullable String output, int count) {
        int[] results = new int[count];
        Arrays.fill(results, -1);
        if (output == null) return results;
        StringBuilder text = new StringBuilder();
        for (String line : output.split("\n", -1)) {
            int mark = line.indexOf(RESULT_MARK);
            if (mark < 0) {
                text.append(line).append('\n');
                continue;
            }
            text.append(line, 0, mark);
            String[] parts = line.substring(mark + RESULT_MARK.length()).trim().split(" ");
            try {
                int index = Integer.parseInt(parts[0]);
                int exitCode = parts.length > 1 ? Integer.parseInt(parts[1]) : 1;
                if (index >= 0 && index < count) results[index] = resultOf(exitCode, text.toString().trim());
            } catch (NumberFormatException garbled) {
                // That grant reads as failed.
            }
            text.setLength(0);
        }
        return results;
    }

    /**
     * One {@code pm grant}'s result from its exit code and output.
     * @return 0 = success, -1 = failed, -2 = not grantable (skip)
     */
    static int resultOf(int exitCode, String out) {
        if (exitCode == 0) {
            return 0;
        }

        // These are expected — permission is install-time only, doesn't exist, etc.
        if (out.contains("not a changeable permission")
            || out.contains("Unknown permission")
            || out.contains("has not requested permission")
            || out.contains("is not a")) {
            return -2;
        }

        return -1;
    }

    private static boolean plainName(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '.' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    /**
     * Permissions {@code dumpsys package <pkg>} reports as already granted.
     *
     * <p>Parses both blocks the platform emits — {@code install permissions:}
     * (bare {@code name: granted=true}) and the per-user
     * {@code runtime permissions:} (which appends {@code , flags=[...]}). The
     * {@code requested permissions:} block is deliberately NOT counted: it lists
     * bare names with no grant marker, and treating those as granted would skip
     * exactly the grants we still need to issue.
     *
     * <p>A permission reported {@code granted=false} ANYWHERE in the dump is
     * excluded even if another line reports it {@code granted=true}. DiLink
     * head units are single-user, but dumpsys emits one runtime block per
     * Android user and {@code pm grant} (no {@code --user}) only fixes user 0 —
     * so if a multi-user image ever appears, a permission revoked for user 0
     * but held by another user must be re-granted, not skipped. Denied-wins is
     * the safe direction: under-collecting merely re-issues a no-op grant.
     *
     * <p>Returns an empty set for null / empty / unrecognised output. That is
     * the safe direction: an unreadable dumpsys degrades to "grant everything"
     * (the old behaviour), never to "skip everything".
     */
    static Set<String> parseGrantedPermissions(String dumpsysOutput) {
        Set<String> granted = new HashSet<>();
        if (dumpsysOutput == null || dumpsysOutput.isEmpty()) return granted;

        Set<String> denied = new HashSet<>();
        for (String rawLine : dumpsysOutput.split("\n")) {
            String line = rawLine.trim();
            int marker = line.indexOf(": granted=");
            if (marker <= 0) continue;

            String name = line.substring(0, marker).trim();
            if (name.isEmpty()) continue;

            // Value runs to the next comma (runtime entries append flags=[...]).
            String value = line.substring(marker + ": granted=".length());
            int comma = value.indexOf(',');
            if (comma >= 0) value = value.substring(0, comma);

            if ("true".equals(value.trim())) {
                granted.add(name);
            } else {
                denied.add(name);
            }
        }
        granted.removeAll(denied);
        return granted;
    }

    /**
     * Run {@code dumpsys package <pkg>} and return the permissions it reports as
     * granted. Returns an empty set on any failure so the caller falls back to
     * attempting every grant — the pre-existing behaviour.
     */
    private static Set<String> readGrantedPermissions(String packageName) {
        // The old code's first observable action was its interrupt check; keep
        // that ordering — don't spawn a probe the shutdown path can't unblock
        // (a parked pipe read does not respond to Thread.interrupt()).
        if (Thread.currentThread().isInterrupted()) {
            return new HashSet<>();
        }
        try {
            // -t 5: bound the dump at 5s (supported since Android 8.1; on an
            // exotic build that rejects the flag, dumpsys errors out, we parse
            // nothing, and the loop safely falls back to attempting every
            // grant). Android's dumpsys also self-bounds per service (~10s),
            // so this is belt and suspenders, not the only limit.
            Process process = Runtime.getRuntime().exec(
                new String[]{"sh", "-c", com.overdrive.app.util.ScratchRoot.remap("dumpsys -t 5 package " + packageName + " 2>/dev/null")});

            StringBuilder output = new StringBuilder(16384);
            try (BufferedReader reader =
                         new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }
            int exitCode = process.waitFor();
            Set<String> parsed = parseGrantedPermissions(output.toString());
            // A silent zero-result probe would be indistinguishable from a
            // fresh install in the Done line; name the cause for field logs.
            if (exitCode != 0 || parsed.isEmpty()) {
                log("dumpsys probe yielded nothing (exit=" + exitCode
                    + ", bytes=" + output.length() + ") — will attempt every grant");
            }
            return parsed;
        } catch (InterruptedException e) {
            // Preserve the interrupt so the grant loop's own check still fires.
            Thread.currentThread().interrupt();
            return new HashSet<>();
        } catch (Exception e) {
            log("dumpsys probe failed (" + e.getMessage() + ") — will attempt every grant");
            return new HashSet<>();
        }
    }

    /** Strip the android.permission. prefix for shorter log output */
    private static String shortName(String permission) {
        if (permission.startsWith("android.permission.")) {
            return permission.substring(19);
        }
        return permission;
    }

    /**
     * Generate ADB commands for manually granting all permissions.
     * Useful for debugging when shell granting fails.
     */
    public static String getAdbCommands(String packageName) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Grant all permissions for ").append(packageName).append(":\n");
        for (String perm : ALL_PERMISSIONS) {
            sb.append("adb shell pm grant ").append(packageName).append(" ").append(perm).append("\n");
        }
        sb.append("\n# Verify:\n");
        sb.append("adb shell dumpsys package ").append(packageName).append(" | grep granted=true\n");
        return sb.toString();
    }

    private static void log(String msg) {
        System.out.println(TAG + ": " + msg);
    }
}
