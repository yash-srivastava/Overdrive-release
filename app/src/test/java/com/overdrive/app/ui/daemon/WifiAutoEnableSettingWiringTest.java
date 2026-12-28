package com.overdrive.app.ui.daemon;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Guards Wi-Fi auto-enable user intent and hotspot suppression ownership. */
public class WifiAutoEnableSettingWiringTest {

    @Test
    public void daemonsPagePersistsThePositiveSettingOffTheUiThread() throws Exception {
        String layout = readRepositoryFile("app/src/main/res/layout/fragment_daemons.xml");
        String fragment = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/ui/fragment/DaemonsFragment.kt");

        assertTrue(layout.contains("@+id/rowWifiAutoEnable"));
        assertTrue(layout.contains("@+id/swWifiAutoEnable"));
        assertTrue(fragment.contains("Executors.newSingleThreadExecutor"));
        assertTrue(fragment.contains("wifiSettingsWorker.execute"));
        assertTrue(fragment.contains("UnifiedConfigManager.isWifiAutoEnableEnabled()"));
        // The daemon's Wi-Fi route, as the web page uses: not the key-mapping route, which a
        // Service Mode pause of Key Mapping refuses.
        assertTrue(fragment.contains(
                "DaemonHttpClient.open(\"/api/network/wifi\", \"POST\""));
        assertTrue(fragment.contains("JSONObject().put(\"enabled\", enabled)"));
        assertFalse(fragment.contains("/api/keymap/fire"));
    }

    @Test
    public void hotspotMarkerAndUserIntentRemainIndependent() throws Exception {
        String config = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/config/UnifiedConfigManager.kt");
        String hotspot = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/network/HotspotManager.kt");
        String accSentry = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");

        assertTrue(config.contains("userOff || hotspotOwnsSuppression"));
        assertTrue(hotspot.contains(
                "updateHotspot(mapOf(\"suppressedByHotspot\" to true))"));
        assertFalse(hotspot.contains("setWifiKeepAliveSuppressed("));
        assertFalse(accSentry.contains("setWifiKeepAliveSuppressed(false)"));
        assertTrue(accSentry.contains(
                "return cleared && !com.overdrive.app.config.UnifiedConfigManager"));
    }

    @Test
    public void everyWifiEnablePathUsesEffectiveSuppression() throws Exception {
        for (String relativePath : new String[]{
                "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java",
                "app/src/main/java/com/overdrive/app/daemon/SentryDaemon.java",
                "app/src/main/java/com/overdrive/app/launcher/ServiceLauncher.kt"}) {
            assertTrue(readRepositoryFile(relativePath)
                    .contains("UnifiedConfigManager.isWifiKeepAliveSuppressed()"));
        }
    }

    @Test
    public void webDaemonsPageExposesTheSamePersistedWifiIntent() throws Exception {
        String handler = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/server/WifiClientApiHandler.java");
        String router = readRepositoryFile("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        String page = readRepositoryFile("app/src/main/assets/web/local/daemons.html");
        String script = readRepositoryFile("app/src/main/assets/web/shared/daemons.js");
        String english = readRepositoryFile("app/src/main/assets/web/i18n/en.json");

        assertTrue(handler.contains("/api/network/wifi/auto-enable"));
        assertFalse(handler.contains("UnifiedConfigManager.forceReload()"));
        assertTrue(handler.contains("UnifiedConfigManager.isWifiAutoEnableEnabled()"));
        assertTrue(handler.contains(".put(\"autoEnable\""));
        assertTrue(router.contains("path.equals(\"/api/network/wifi/auto-enable\")"));
        assertTrue(page.contains("id=\"wifiAutoEnable\""));
        assertTrue(page.contains("data-i18n=\"daemons.service_setup_note\""));
        assertTrue(page.contains("onchange=\"toggleWifiAutoEnable()\""));
        assertTrue(page.contains("daemons.js?v=4"));
        assertTrue(script.contains("function loadWifiAutoEnable()"));
        assertTrue(script.contains("function setWifiAutoEnable(enabled)"));
        assertTrue(english.contains("\"readonly_note\": \"This page only shows status."));
        assertTrue(english.contains("\"service_setup_note\""));
        assertTrue(english.contains("\"wifi_auto_enable_desc\""));
        assertTrue(english.contains("\"wifi_auto_enable_off_confirm\""));
    }

    @Test
    public void localizedStringsNeverEscapeACharacterReference() throws Exception {
        // "Wi&amp;#8209;Fi" shows the reference as text instead of a non-breaking hyphen.
        Path res = repositoryPath("app/src/main/res/values/strings.xml").getParent().getParent();
        List<String> escaped = new ArrayList<>();
        int scanned = 0;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(res, "values*")) {
            for (Path dir : dirs) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.xml")) {
                    for (Path file : files) {
                        scanned++;
                        if (new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains("&amp;#")) {
                            escaped.add(res.relativize(file).toString());
                        }
                    }
                }
            }
        }
        assertTrue(scanned > 20);
        assertTrue("\"&amp;#\" in " + escaped, escaped.isEmpty());
    }

    private static String readRepositoryFile(String relativePath) throws IOException {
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
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
