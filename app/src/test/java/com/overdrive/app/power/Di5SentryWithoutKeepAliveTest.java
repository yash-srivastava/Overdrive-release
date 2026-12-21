package com.overdrive.app.power;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.config.UnifiedConfigManager;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * #1588: on DiLink 5 without parked keep-alive, sentry's parked holds wake the head unit out of
 * STR and the car hard-cuts its power. Sentry then lets the car sleep, as in Vehicle ON only.
 */
public class Di5SentryWithoutKeepAliveTest {

    private static JSONObject root(String cameraMode, Boolean keepAlive) throws Exception {
        JSONObject r = new JSONObject();
        if (cameraMode != null) r.put("camera", new JSONObject().put("cameraMode", cameraMode));
        JSONObject surv = new JSONObject().put("operatingMode", "onAndOff");
        if (keepAlive != null) surv.put("di5ParkedKeepAlive", keepAlive);
        return r.put("surveillance", surv);
    }

    @Test
    public void onlyDiLink5ModeWithKeepAliveOffSuppressesTheHolds() throws Exception {
        assertTrue(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(root("dilink5", false)));
        assertTrue(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(root(" DiLink5 ", null)));
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(root("dilink5", true)));
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(root("default", false)));
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(root("dilink4", false)));
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(root(null, false)));
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive((JSONObject) null));
    }

    @Test
    public void keepAliveOnWithSafeZoneSkipButNoConfirmedLocationKeepsSentryHolds()
            throws Exception {
        JSONObject r = root("dilink5", true);
        r.getJSONObject("surveillance")
                .put("di5ParkedKeepAliveSkipSafeZones", true)
                .put("di5ParkedKeepAliveSafeZoneIds",
                        new org.json.JSONArray().put("home"));
        // No latched skip decision for this park: unknown/stale keeps the hold.
        assertFalse(UnifiedConfigManager.isDi5KeepAliveSafeZoneSkipActive());
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(r));
        // Option off never evaluates or skips.
        r.getJSONObject("surveillance").put("di5ParkedKeepAliveSkipSafeZones", false);
        assertFalse(UnifiedConfigManager.isDi5KeepAliveSafeZoneSkipActive());
        assertFalse(UnifiedConfigManager.isDi5SentryWithoutKeepAlive(r));
    }

    @Test
    public void sentryHoldSitesUseTheParkedHoldGate() throws Exception {
        String acc = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(acc.contains("final boolean vehicleOnOnly =\n"
                + "                com.overdrive.app.config.UnifiedConfigManager.isParkedSentryHoldSuppressed();"));
        assertTrue(acc.contains("if (com.overdrive.app.config.UnifiedConfigManager.isParkedSentryHoldSuppressed()\n"
                + "                        && com.overdrive.app.monitor.AccMonitor.probeAccState(appContext)) {"));
        String revival = read("app/src/main/java/com/overdrive/app/receiver/ProcessRevivalReceiver.kt");
        assertFalse(revival.contains("UnifiedConfigManager.isVehicleOnOnlyMode()"));
        String keepalive = read("app/src/main/java/com/overdrive/app/services/DaemonKeepaliveService.kt");
        assertFalse(keepalive.contains("isVehicleOnOnlyModeSnapshot()"));
        assertTrue(keepalive.contains("isParkedSentryHoldSuppressedSnapshot()"));
        String sentry = read("app/src/main/java/com/overdrive/app/daemon/SentryDaemon.java");
        assertTrue(sentry.contains("UnifiedConfigManager.isParkedSentryHoldSuppressed()"));
        String camera = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        assertTrue(camera.contains("boolean onOnly = com.overdrive.app.config.UnifiedConfigManager\n"
                + "                        .isParkedSentryHoldSuppressed();"));
    }

    @Test
    public void proximityKeepsReadingTheUserOperatingMode() throws Exception {
        // Parked proximity is not part of sentry's hold; it keeps the user's own mode.
        String acc = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(acc.contains("&& inSentryMode\n"
                + "                        && !com.overdrive.app.config.UnifiedConfigManager\n"
                + "                                .isVehicleOnOnlyMode();"));
    }

    @Test
    public void deadMcuPowerHoldStopsAfterTheStatusGiveUp() throws Exception {
        String hold = read("app/src/main/java/com/overdrive/app/power/Di5ParkedPowerHold.java");
        assertTrue(hold.contains(
                "if (statusGivenUp && !mcuPowerHoldAsserted && mcuPowerHoldLastRc == Integer.MIN_VALUE) {"));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
