package com.overdrive.app.server;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1483: every way a climate preset is turned away before it runs leaves a log line. */
public class ClimatePresetRejectionLogTest {
    @Test
    public void rejectionsAreLogged() throws Exception {
        Path p = Paths.get("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        if (!Files.exists(p)) p = Paths.get("..").resolve(p);
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        String helper = src.substring(src.indexOf("private static void sendClimateInputError("));
        assertTrue(helper.substring(0, 400).contains("logger.info(\"Climate request rejected: \" + error);"));
        String preset = src.substring(src.indexOf("private static void handleClimatePreset("));
        preset = preset.substring(0, preset.indexOf("VehicleCommandRouter router = VehicleCommandRouter.getInstance();"));
        assertTrue(preset.contains("Climate preset rejected: the request body is not valid JSON"));
        assertTrue(preset.contains("Climate preset rejected: the Face ID / fingerprint lock for power-on is on"));
    }
}
