package com.overdrive.app.daemon;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.pm.PermissionInfo;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Parsing the already-granted permission set out of {@code dumpsys package}, which permissions are worth a
 * {@code pm grant} at all, and the one batch shell that issues those.
 *
 * <p>The fixture below is trimmed verbatim from a BYD Seal head unit
 * (firmware 13.1.33.2602030.1, Android 10) so the indentation, the
 * {@code flags=[...]} suffix on runtime entries, and the bare-name
 * {@code requested permissions:} block all match what the parser really sees.
 */
public class PermissionGranterTest {

    /**
     * Real {@code dumpsys package com.overdrive.app} excerpt. A
     * {@code granted=false} runtime entry is included — absent on the sampled
     * device, but a permission can be revoked and the parser must not claim it.
     */
    private static final String DUMPSYS = String.join("\n",
            "    requested permissions:",
            "      android.permission.DEVICE_POWER",
            "      com.byd.car.server.PROVIDER",
            "      android.permission.ACCESS_MEDIA_LOCATION",
            "    install permissions:",
            "      android.permission.SYSTEM_ALERT_WINDOW: granted=true",
            "      android.permission.FOREGROUND_SERVICE: granted=true",
            "      com.byd.car.server.PROVIDER: granted=true",
            "      android.permission.WRITE_SECURE_SETTINGS: granted=true",
            "    User 0: ceDataInode=123 installed=true hidden=false",
            "      gids=[3002, 3003, 3001, 1007]",
            "      runtime permissions:",
            "        android.permission.ACCESS_FINE_LOCATION: granted=true, "
                    + "flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]",
            "        android.permission.BYDAUTO_SAFETY_BELT_COMMON: granted=true",
            "        android.permission.RECORD_AUDIO: granted=false, flags=[ USER_SET]",
            "");

    @Test
    public void collectsInstallPermissions() {
        Set<String> granted = PermissionGranter.parseGrantedPermissions(DUMPSYS);
        assertTrue(granted.contains("android.permission.SYSTEM_ALERT_WINDOW"));
        assertTrue(granted.contains("android.permission.WRITE_SECURE_SETTINGS"));
    }

    @Test
    public void collectsRuntimePermissionsDespiteFlagsSuffix() {
        Set<String> granted = PermissionGranter.parseGrantedPermissions(DUMPSYS);
        assertTrue(granted.contains("android.permission.ACCESS_FINE_LOCATION"));
        assertTrue(granted.contains("android.permission.BYDAUTO_SAFETY_BELT_COMMON"));
    }

    @Test
    public void collectsNonAndroidPermissionNamespaces() {
        // BYD ships vendor permissions under their own package namespace.
        Set<String> granted = PermissionGranter.parseGrantedPermissions(DUMPSYS);
        assertTrue(granted.contains("com.byd.car.server.PROVIDER"));
    }

    @Test
    public void excludesRevokedPermissions() {
        Set<String> granted = PermissionGranter.parseGrantedPermissions(DUMPSYS);
        assertFalse("granted=false must not count as granted",
                granted.contains("android.permission.RECORD_AUDIO"));
    }

    @Test
    public void deniedAnywhereWinsOverGrantedElsewhere() {
        // dumpsys emits one runtime block per Android user; pm grant (no
        // --user) only fixes user 0. A permission revoked in one block but
        // granted in another must be re-granted, not skipped — regardless of
        // which line the parser encounters first.
        String multiUser = String.join("\n",
                "      runtime permissions:",
                "        android.permission.ACCESS_FINE_LOCATION: granted=false, flags=[ USER_SET]",
                "    User 10: ceDataInode=456 installed=true hidden=false",
                "      runtime permissions:",
                "        android.permission.ACCESS_FINE_LOCATION: granted=true",
                "");
        assertFalse(PermissionGranter.parseGrantedPermissions(multiUser)
                .contains("android.permission.ACCESS_FINE_LOCATION"));

        String reversedOrder = String.join("\n",
                "        android.permission.ACCESS_FINE_LOCATION: granted=true",
                "        android.permission.ACCESS_FINE_LOCATION: granted=false, flags=[ USER_SET]",
                "");
        assertFalse(PermissionGranter.parseGrantedPermissions(reversedOrder)
                .contains("android.permission.ACCESS_FINE_LOCATION"));
    }

    @Test
    public void excludesMerelyRequestedPermissions() {
        // The "requested permissions:" block lists bare names with no
        // granted= marker. Treating those as granted would skip the very
        // grants we need to issue.
        Set<String> granted = PermissionGranter.parseGrantedPermissions(DUMPSYS);
        assertFalse(granted.contains("android.permission.DEVICE_POWER"));
        assertFalse(granted.contains("android.permission.ACCESS_MEDIA_LOCATION"));
    }

    @Test
    public void countsOnlyGrantedEntries() {
        Set<String> granted = PermissionGranter.parseGrantedPermissions(DUMPSYS);
        assertEquals(6, granted.size());
    }

    @Test
    public void emptyOrUnparseableOutputYieldsNothingRatherThanThrowing() {
        // A dumpsys failure must degrade to "grant everything", never to
        // "skip everything" — losing permissions would break the daemon.
        assertTrue(PermissionGranter.parseGrantedPermissions("").isEmpty());
        assertTrue(PermissionGranter.parseGrantedPermissions(null).isEmpty());
        assertTrue(PermissionGranter.parseGrantedPermissions("garbage output").isEmpty());
    }

    // ── Which permissions reach the shell ───────────────────────────────────────────────────────────────────────

    private static final int SIGNATURE = PermissionInfo.PROTECTION_SIGNATURE;
    private static final int DANGEROUS = PermissionInfo.PROTECTION_DANGEROUS;

    /** Protection levels as a DiLink 3 reports them (BYD's HAL permissions are signature-level). */
    private static PermissionGranter.Lookup levels(Map<String, Integer> levels) {
        return permission -> {
            Integer level = levels.get(permission);
            return level == null ? PermissionGranter.NOT_DEFINED : level;
        };
    }

    private static Map<String, Integer> deviceLevels() {
        Map<String, Integer> m = new HashMap<>();
        m.put("android.permission.CAMERA", DANGEROUS);
        m.put("android.permission.BYDAUTO_SAFETY_BELT_COMMON", DANGEROUS);
        // signature|privileged|development
        m.put("android.permission.WRITE_SECURE_SETTINGS",
                SIGNATURE | PermissionInfo.PROTECTION_FLAG_PRIVILEGED | PermissionInfo.PROTECTION_FLAG_DEVELOPMENT);
        // signature|preinstalled|appop|pre23
        m.put("android.permission.WRITE_SETTINGS", SIGNATURE | PermissionInfo.PROTECTION_FLAG_APPOP | 0x80 | 0x400);
        m.put("android.permission.BYDAUTO_AC_SET", SIGNATURE);
        m.put("android.permission.BYDAUTO_BODYWORK_GET", SIGNATURE | PermissionInfo.PROTECTION_FLAG_PRIVILEGED);
        m.put("android.permission.DEVICE_POWER", PermissionInfo.PROTECTION_SIGNATURE_OR_SYSTEM);
        m.put("android.permission.VIBRATE", PermissionInfo.PROTECTION_NORMAL);
        m.put("android.permission.BYDAUTO_RSE_SET", SIGNATURE);
        return m;
    }

    private static Set<String> requested() {
        Set<String> r = new HashSet<>(deviceLevels().keySet());
        r.add("android.permission.BYDAUTO_MQTT_GET");
        r.remove("android.permission.BYDAUTO_RSE_SET");
        return r;
    }

    private static int decide(String permission) {
        return PermissionGranter.decide(permission, Collections.singleton("android.permission.RECORD_AUDIO"),
                requested(), levels(deviceLevels()));
    }

    @Test
    public void heldPermissionsNeverReachTheShell() {
        assertEquals(PermissionGranter.HELD, decide("android.permission.RECORD_AUDIO"));
    }

    @Test
    public void runtimeAndDevelopmentPermissionsAreGranted() {
        assertEquals(PermissionGranter.GRANT, decide("android.permission.CAMERA"));
        assertEquals(PermissionGranter.GRANT, decide("android.permission.BYDAUTO_SAFETY_BELT_COMMON"));
        assertEquals(PermissionGranter.GRANT, decide("android.permission.WRITE_SECURE_SETTINGS"));
        // App-op ones are still tried, as before.
        assertEquals(PermissionGranter.GRANT, decide("android.permission.WRITE_SETTINGS"));
    }

    @Test
    public void signatureAndNormalPermissionsAreSkippedWithoutAShell() {
        assertEquals(PermissionGranter.SKIP_NOT_CHANGEABLE, decide("android.permission.BYDAUTO_AC_SET"));
        assertEquals(PermissionGranter.SKIP_NOT_CHANGEABLE, decide("android.permission.BYDAUTO_BODYWORK_GET"));
        assertEquals(PermissionGranter.SKIP_NOT_CHANGEABLE, decide("android.permission.DEVICE_POWER"));
        assertEquals(PermissionGranter.SKIP_NOT_CHANGEABLE, decide("android.permission.VIBRATE"));
    }

    @Test
    public void unknownAndUnrequestedPermissionsAreSkippedWithoutAShell() {
        assertEquals(PermissionGranter.SKIP_UNKNOWN, decide("android.permission.BYDAUTO_MQTT_GET"));
        assertEquals(PermissionGranter.SKIP_NOT_REQUESTED, decide("android.permission.BYDAUTO_RSE_SET"));
    }

    @Test
    public void anUnreadableLevelOrRequestListIsTriedAsBefore() {
        Set<String> none = Collections.emptySet();
        // No package manager: every permission not held goes to the shell.
        assertEquals(PermissionGranter.GRANT,
                PermissionGranter.decide("android.permission.BYDAUTO_AC_SET", none, null, null));
        // The package manager failed for this one.
        PermissionGranter.Lookup failing = permission -> {
            throw new IllegalStateException("binder died");
        };
        assertEquals(PermissionGranter.GRANT,
                PermissionGranter.decide("android.permission.BYDAUTO_AC_SET", none, requested(), failing));
        // The request list is unknown: nothing is skipped as unrequested.
        assertEquals(PermissionGranter.GRANT,
                PermissionGranter.decide("android.permission.WRITE_SETTINGS", none, null, levels(deviceLevels())));
        assertEquals(PermissionGranter.SKIP_NOT_CHANGEABLE,
                PermissionGranter.decide("android.permission.BYDAUTO_RSE_SET", none, null, levels(deviceLevels())));
    }

    @Test
    public void changeableMatchesWhatPmGrantAccepts() {
        assertTrue(PermissionGranter.changeable(DANGEROUS));
        assertTrue(PermissionGranter.changeable(SIGNATURE | PermissionInfo.PROTECTION_FLAG_DEVELOPMENT));
        assertTrue(PermissionGranter.changeable(SIGNATURE | PermissionInfo.PROTECTION_FLAG_APPOP));
        assertFalse(PermissionGranter.changeable(SIGNATURE));
        assertFalse(PermissionGranter.changeable(SIGNATURE | PermissionInfo.PROTECTION_FLAG_PRIVILEGED));
        assertFalse(PermissionGranter.changeable(PermissionInfo.PROTECTION_SIGNATURE_OR_SYSTEM));
        assertFalse(PermissionGranter.changeable(PermissionInfo.PROTECTION_NORMAL));
    }

    // ── The one shell for the grants left ───────────────────────────────────────────────────────────────────────

    @Test
    public void oneScriptGrantsEachInOrderAndMarksItsExitCode() {
        List<String> perms = Arrays.asList("android.permission.CAMERA", "android.permission.WRITE_SECURE_SETTINGS");
        String script = PermissionGranter.grantScript("com.overdrive.app", "--user 10", perms);
        assertEquals("pm grant --user 10 com.overdrive.app android.permission.CAMERA 2>&1; r=$?; "
                + "echo; echo \"@@od-grant 0 $r\"; "
                + "pm grant --user 10 com.overdrive.app android.permission.WRITE_SECURE_SETTINGS 2>&1; r=$?; "
                + "echo; echo \"@@od-grant 1 $r\"; ", script);
        // No user flag: pm's own default, as before.
        assertTrue(PermissionGranter.grantScript("com.overdrive.app", "", perms)
                .startsWith("pm grant com.overdrive.app android.permission.CAMERA 2>&1;"));
    }

    @Test
    public void aNameThatIsNotAPlainPermissionNeverReachesTheShell() {
        String script = PermissionGranter.grantScript("com.overdrive.app", "",
                Arrays.asList("android.permission.CAMERA; reboot", "android.permission.CAMERA"));
        assertFalse(script.contains("reboot"));
        assertTrue(script.startsWith("r=1; echo; echo \"@@od-grant 0 $r\"; pm grant "));
    }

    @Test
    public void batchOutputReadsLikeTheOldPerGrantResults() {
        String out = String.join("\n",
                "",
                "@@od-grant 0 0",
                "Exception occurred while executing:",
                "java.lang.SecurityException: Permission android.permission.WRITE_SETTINGS requested by "
                        + "com.overdrive.app is not a changeable permission type",
                "\tat com.android.server.pm.permission.BasePermission.enforceDeclaredUsedAndRuntimeOrDevelopment",
                "",
                "@@od-grant 1 255",
                "Error: no such user",
                "",
                "@@od-grant 2 255",
                "Exception occurred while executing:",
                "java.lang.IllegalArgumentException: Unknown permission: android.permission.BYD",
                "@@od-grant 3 255",
                "");
        assertArrayEquals(new int[]{0, -2, -1, -2}, PermissionGranter.parseGrantResults(out, 4));
    }

    @Test
    public void aMarkAfterOutputWithoutANewlineStillCounts() {
        // pm's last line without a newline: the script's bare echo puts the mark on its own line anyway, but a mark
        // glued to the output still reads.
        String out = "Unknown permission: android.permission.X@@od-grant 0 255\n";
        assertArrayEquals(new int[]{-2}, PermissionGranter.parseGrantResults(out, 1));
    }

    @Test
    public void grantsTheShellNeverReachedCountAsFailed() {
        assertArrayEquals(new int[]{0, -1, -1}, PermissionGranter.parseGrantResults("\n@@od-grant 0 0\n", 3));
        assertArrayEquals(new int[]{-1, -1}, PermissionGranter.parseGrantResults(null, 2));
        assertArrayEquals(new int[]{-1}, PermissionGranter.parseGrantResults("@@od-grant x 0\n", 1));
    }

    @Test
    public void resultOfKeepsTheOldRefusalReading() {
        assertEquals(0, PermissionGranter.resultOf(0, ""));
        assertEquals(-2, PermissionGranter.resultOf(255, "has not requested permission android.permission.X"));
        assertEquals(-2, PermissionGranter.resultOf(255, "Unknown permission: android.permission.X"));
        assertEquals(-1, PermissionGranter.resultOf(255, "Failure calling service package"));
    }
}
