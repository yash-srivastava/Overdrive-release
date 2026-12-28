package com.overdrive.app.daemon;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** Guards the parked Wi-Fi rejoin: where it runs, when it stands down, and that it only reads and scans. */
public class ParkedWifiRejoinWiringTest {

    private static final String DAEMON = "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java";
    private static final String RULES = "app/src/main/java/com/overdrive/app/network/ParkedWifiRejoin.java";
    private static final String HANDLER = "app/src/main/java/com/overdrive/app/server/WifiClientApiHandler.java";
    private static final String ROUTER = "app/src/main/java/com/overdrive/app/server/HttpServer.java";

    @Test
    public void parkedKeepAliveNudgesARejoinRightAfterHoldingTheRadioOn() throws Exception {
        String daemon = read(DAEMON);

        int enable = daemon.indexOf("ensureWifiEnabled(transitionGeneration, tick);");
        int nudge = daemon.indexOf("nudgeParkedWifiRejoin(transitionGeneration, parkedSinceMs);");
        assertTrue(enable > 0);
        assertTrue(nudge > enable);
        assertTrue(daemon.indexOf("resetParkedWifiRejoin();") < nudge);
    }

    @Test
    public void nothingIsScannedUnlessTheOwnerTurnedItOn() throws Exception {
        String daemon = read(DAEMON);
        String config = read("app/src/main/java/com/overdrive/app/config/UnifiedConfigManager.kt");

        assertTrue(daemon.contains("UnifiedConfigManager.isParkedWifiRejoinEnabled();"));
        assertTrue(daemon.contains("if (wifiRejoinEnabled) nudgeParkedWifiRejoin(transitionGeneration, parkedSinceMs);"));
        assertTrue(config.contains("surveillance.put(\"parkedWifiRejoin\", false)"));
        assertTrue(config.contains("optBoolean(\"parkedWifiRejoin\", false)) ?: false }"));
    }

    @Test
    public void rejoinStandsDownWhileWifiIsHeldOffAndNeverChangesTheRadio() throws Exception {
        String daemon = read(DAEMON);
        String method = daemon.substring(
                daemon.indexOf("private static void nudgeParkedWifiRejoin("),
                daemon.indexOf("private static void recordParkedWifiRejoin("));
        String rules = read(RULES);

        // below Android 11 the shell is refused cmd wifi, so nothing runs before this check
        int sdkGuard = method.indexOf("if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {");
        assertTrue(sdkGuard > 0);
        assertTrue(sdkGuard < method.indexOf("UnifiedConfigManager.isWifiKeepAliveSuppressed()"));
        assertTrue(sdkGuard < method.indexOf("execShellResult("));
        assertTrue(method.contains("UnifiedConfigManager.isWifiKeepAliveSuppressed()"));
        assertTrue(method.contains("ParkedWifiRejoin.CMD_STATUS"));
        assertTrue(method.contains("ParkedWifiRejoin.CMD_SCAN"));
        // the saved list is read first, and a scan is only asked for when it holds a network
        int savedRead = method.indexOf("ParkedWifiRejoin.CMD_SAVED");
        int skip = method.indexOf("if (noSavedNetworks) {");
        assertTrue(savedRead > 0);
        assertTrue(skip > savedRead);
        assertTrue(method.indexOf("ParkedWifiRejoin.CMD_SCAN,") > skip);
        // misses back the checks off, and a connected read clears them
        assertTrue(method.replaceAll("\\s+", " ")
                .contains("checkDue( parkedForMs, sinceLastCheckMs, wifiRejoinMisses)"));
        assertTrue(method.contains("wifiRejoinMisses = 0;"));
        for (String forbidden : new String[]{"svc wifi disable", "set-wifi-enabled", "forget-network",
                "connect-network", "add-network"}) {
            assertFalse(forbidden, method.contains(forbidden));
            assertFalse(forbidden, rules.contains(forbidden));
        }
    }

    @Test
    public void diagnosticsRouteIsReadOnlyAndRouted() throws Exception {
        String handler = read(HANDLER);
        String router = read(ROUTER);

        assertTrue(handler.contains("\"/api/network/wifi/diagnostics\""));
        assertTrue(handler.contains(".put(\"readOnly\", true)"));
        assertFalse(handler.contains("ParkedWifiRejoin.CMD_SCAN)"));
        assertTrue(router.contains("path.equals(\"/api/network/wifi/diagnostics\")"));
        // main's saved network routes still reach the same handler
        assertTrue(router.contains("WifiClientApiHandler.isManualPath(path)"));
    }

    private static String read(String relativePath) throws IOException {
        return new String(Files.readAllBytes(repositoryPath(relativePath)), StandardCharsets.UTF_8);
    }

    private static Path repositoryPath(String relativePath) {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return fromModule;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Missing repository file: " + relativePath);
    }
}
