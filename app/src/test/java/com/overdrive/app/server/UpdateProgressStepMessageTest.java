package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.Test;

/** The install progress line comes from the catalog; AppUpdater's English text only picks the phase. */
public class UpdateProgressStepMessageTest {

    @Test
    public void everyInstallStepWritesACatalogLine() throws Exception {
        String[][] steps = {
                {"downloading", "Downloading update...", "update_downloading_indeterminate"},
                {"verifying", "Verifying download...", "update_verifying"},
                {"stopping_daemons", "Stopping daemons & installing...", "update_stopping_daemons"},
                {"installing", "Installing update despite unconfirmed daemon stop...", "update_installing"},
                {"installing", "Installing...", "update_installing"},
                {"installing", "✅ Update installed! Restarting...", "update_installing_finishing"},
        };
        JSONObject messages = new JSONObject(new String(Files.readAllBytes(catalog()), StandardCharsets.UTF_8))
                .getJSONObject("messages");
        for (String[] step : steps) {
            assertTrue(step[2], messages.has(step[2]));
            assertEquals(step[1],
                    Messages.withLocale("en", () -> Messages.get("messages." + step[2])),
                    Messages.withLocale("en", () -> UpdateProgress.stepMessage(step[0], step[1])));
        }
    }

    private static Path catalog() {
        Path module = Paths.get("src/main/assets/server-i18n/en.json");
        return Files.isRegularFile(module) ? module : Paths.get("app").resolve(module);
    }
}
