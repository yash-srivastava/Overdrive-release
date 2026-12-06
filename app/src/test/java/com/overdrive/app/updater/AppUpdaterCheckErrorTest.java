package com.overdrive.app.updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.Messages;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.Test;

/** English check failures are classified so each surface can show them in the app language. */
public class AppUpdaterCheckErrorTest {

    @Test
    public void readsTheGitHubStatusFromCheckAndAlphaFailures() {
        assertEquals(403, AppUpdater.githubHttpStatus("GitHub API error: HTTP 403"));
        assertEquals(502, AppUpdater.githubHttpStatus("GitHub API HTTP 502"));
        assertEquals(-1, AppUpdater.githubHttpStatus("Download failed: HTTP 404"));
        assertEquals(-1, AppUpdater.githubHttpStatus(null));
    }

    @Test
    public void recognisesMissingApkAndUnreachableGitHub() {
        assertTrue(AppUpdater.isNoApkError("No APK found in release"));
        assertTrue(AppUpdater.isNoApkError("No APK in release alpha-v26.1"));
        assertTrue(AppUpdater.isNetworkError(
                "Unable to resolve host \"api.github.com\": No address associated with hostname"));
        assertTrue(AppUpdater.isNetworkError("Failed to connect to api.github.com/140.82.121.6:443"));
        assertTrue(AppUpdater.isNetworkError("timeout"));
        assertFalse(AppUpdater.isNetworkError("Chain validation failed"));
    }

    @Test
    public void mapsKnownFailuresToCatalogTextAndKeepsOtherDetails() throws Exception {
        assertEquals(english("errors.update_github_http", "403"),
                Messages.withLocale("en", () -> AppUpdater.userFacingCheckError("GitHub API error: HTTP 403")));
        assertEquals(english("errors.update_no_apk"),
                Messages.withLocale("en", () -> AppUpdater.userFacingCheckError("No APK found in release")));
        assertEquals(english("errors.update_github_unreachable"),
                Messages.withLocale("en", () -> AppUpdater.userFacingCheckError("Failed to connect to api.github.com")));
        assertEquals("Chain validation failed",
                Messages.withLocale("en", () -> AppUpdater.userFacingCheckError("Chain validation failed")));

        JSONObject errors = new JSONObject(new String(Files.readAllBytes(catalog()), StandardCharsets.UTF_8))
                .getJSONObject("errors");
        for (String key : new String[] {"update_github_http", "update_no_apk", "update_github_unreachable"}) {
            assertTrue(key, errors.has(key));
        }
    }

    private static String english(String key, Object... args) {
        return Messages.withLocale("en", () -> Messages.get(key, args));
    }

    private static Path catalog() {
        Path module = Paths.get("src/main/assets/server-i18n/en.json");
        return Files.isRegularFile(module) ? module : Paths.get("app").resolve(module);
    }
}
