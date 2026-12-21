package com.overdrive.app.power;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** Settings UI contract for the DiLink 5 safe-zone skip option (#1716). */
public class Di5ParkedKeepAliveSafeZoneUiContractTest {

    @Test
    public void safeZoneSkipUiReusesSavedSafeLocationsAndShowsStatus()
            throws IOException {
        String html = read("app/src/main/assets/web/local/surveillance.html");
        String script = read("app/src/main/assets/web/shared/surveillance.js");
        String english = read("app/src/main/assets/web/i18n/en.json");

        assertTrue(html.contains("id=\"survDi5ParkedKeepAliveSkipSafeZonesRow\""));
        assertTrue(html.contains(
                "id=\"survDi5ParkedKeepAliveSkipSafeZones\" disabled "
                        + "onchange=\"SurvSettings.toggleDi5KeepAliveSkipSafeZones()\""));
        assertTrue(html.contains("id=\"survDi5KeepAliveSafeZoneChoices\""));
        assertTrue(html.contains("id=\"survDi5KeepAliveSafeZoneStatus\""));
        assertTrue(script.contains("toggleDi5KeepAliveSkipSafeZones()"));
        assertTrue(script.contains("_nextImmediateWrite('di5ParkedKeepAliveSkipSafeZones')"));
        assertTrue(script.contains("{ di5ParkedKeepAliveSkipSafeZones: on }"));
        assertTrue(script.contains("_nextImmediateWrite('di5ParkedKeepAliveSafeZoneIds')"));
        assertTrue(script.contains("/api/surveillance/safe-locations"));
        assertTrue(script.contains("/api/vehicle/di5-keepalive"));
        assertTrue(script.contains("safeZoneSkip"));
        assertTrue(script.contains("renderDi5KeepAliveSafeZoneStatus()"));
        assertTrue(script.contains("DiLink 5 sentry also lets the head unit sleep"));
        assertFalse(script.contains("di5ParkedKeepAliveSupported"));
        // Only the English source catalog is edited here; other locales come
        // from the translation sheets.
        assertTrue(english.contains("\"di5_parked_keepalive_skip_safe_zones\""));
        assertTrue(english.contains("\"di5_parked_keepalive_skip_safe_zones_desc\""));
        assertTrue(english.contains("\"di5_parked_keepalive_safe_zones\""));
        assertTrue(english.contains("\"di5_parked_keepalive_safe_zones_skipped\""));
        assertTrue(english.contains("\"di5_parked_keepalive_safe_zones_skipped_detail\""));
        assertTrue(english.contains("\"di5_parked_keepalive_safe_zones_outside\""));
        assertTrue(english.contains("\"di5_parked_keepalive_safe_zones_unknown\""));
        assertTrue(english.contains("\"di5_parked_keepalive_safe_zones_choose\""));
        for (String page : new String[]{"surveillance.html", "byd-cloud.html",
                "live-view.html", "notifications.html"}) {
            String content = read("app/src/main/assets/web/local/" + page);
            assertTrue(page, content.contains("surveillance.js?v="));
            assertTrue(page, content.contains("-di5safezones1"));
        }
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path direct = current.resolve(relativePath);
            if (Files.isRegularFile(direct)) {
                return new String(Files.readAllBytes(direct), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
