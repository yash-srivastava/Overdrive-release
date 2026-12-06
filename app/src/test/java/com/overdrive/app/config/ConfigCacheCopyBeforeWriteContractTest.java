package com.overdrive.app.config;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Section getters return live references into the process-wide config cache. Callers that
 * change a section before saving it must change a copy, or a failed or aborted save leaves
 * the cache different from the file.
 */
public class ConfigCacheCopyBeforeWriteContractTest {

    private static final String BASE = "app/src/main/java/com/overdrive/app/";

    @Test
    public void navMapSaveWorksOnACopy() throws IOException {
        String src = read("navmap/NavMapConfig.java");
        String section = body(src, "private static JSONObject currentSection()");
        assertTrue(section.contains("new JSONObject(existing.toString())"));
        assertFalse(section.contains("return existing != null ? existing"));
    }

    @Test
    public void vehicleBackfillAndOverlayFieldsWorkOnACopy() throws IOException {
        String src = read("config/UnifiedConfigManager.kt");
        assertTrue(body(src, "fun getVehicle(): JSONObject")
                .contains("config.optJSONObject(\"vehicle\")?.let { JSONObject(it.toString()) }"));
        assertTrue(body(src, "fun setTelemetryOverlayFields(")
                .contains("tel.optJSONObject(\"fields\")?.let { JSONObject(it.toString()) }"));
    }

    @Test
    public void surveillanceAndRecordingWritersWorkOnACopy() throws IOException {
        String api = read("server/SurveillanceApiHandler.java");
        // ROI blocks, ROI disable, ROI grid version and schedule writers.
        assertTrue(count(api, "com.overdrive.app.config.UnifiedConfigManager.getSurveillance().toString());")
                >= 4);
        assertTrue(api.contains("JSONObject recording = new JSONObject(\n"
                + "                            com.overdrive.app.config.UnifiedConfigManager"
                + ".getRecording().toString());"));
        String rmm = read("recording/RecordingModeManager.java");
        assertTrue(body(rmm, "private void persistMode(Mode mode)")
                .contains("new JSONObject(UnifiedConfigManager.getRecording().toString())"));
    }

    private static int count(String src, String needle) {
        int n = 0;
        for (int i = src.indexOf(needle); i >= 0; i = src.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String body(String src, String signature) {
        int start = src.indexOf(signature);
        assertTrue("missing " + signature, start >= 0);
        return src.substring(start, Math.min(src.length(), start + 1200));
    }

    private static String read(String relative) throws IOException {
        String relativePath = BASE + relative;
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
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
