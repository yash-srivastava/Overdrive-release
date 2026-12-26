package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.Test;

/**
 * Deleting recordings, cleaning up or formatting the SD card, settings that delete more, making a
 * SafeKeep share link and turning Sentry off ask for Face ID or fingerprint while the step-up lock
 * is on, like the config routes. The car screen is exempt; with the lock off nothing changes.
 */
public class StorageStepUpTest {

    private static final String RECORDINGS = "app/src/main/java/com/overdrive/app/server/RecordingsApiHandler.java";
    private static final String EXTERNAL = "app/src/main/java/com/overdrive/app/server/ExternalStorageApiHandler.java";
    private static final String SAFEKEEP = "app/src/main/java/com/overdrive/app/safekeep/SafeKeepApi.java";
    private static final String SURVEILLANCE = "app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java";
    private static final String SAFE_LOCATIONS = "app/src/main/java/com/overdrive/app/server/SafeLocationApiHandler.java";
    private static final String QUALITY = "app/src/main/java/com/overdrive/app/server/QualitySettingsApiHandler.java";
    private static final String HTTP = "app/src/main/java/com/overdrive/app/server/HttpServer.java";

    @Test
    public void everyRecordingDeleteAsksFirst() throws Exception {
        String api = read(RECORDINGS);
        int handler = api.indexOf("public static boolean handleWithRange(");
        int gate = api.indexOf("StepUpGate.requireBundle(\"storage\", Messages.get(\"stepup.delete_recordings\")", handler);
        assertTrue("recording deletes are not gated", handler > 0 && gate > handler);
        String condition = api.substring(api.lastIndexOf("boolean delete =", gate), gate);
        assertTrue(condition.contains("method.equals(\"DELETE\")"));
        assertTrue(condition.contains("\"/api/recordings/batch-delete\""));
        assertTrue(condition.contains("\"/api/recordings/delete-events\""));
        for (String call : new String[] {"deleteRecordingById(out, recordingId);", "batchDeleteRecordings(out, body);",
                "deleteEvents(out, body);", "deleteRecording(out, filename, mediaRequestedPath(path));"}) {
            int at = api.indexOf(call, handler);
            assertTrue(call + " runs before the step-up check", at > gate);
        }
    }

    @Test
    public void sdCleanupAndFormatAskFirst() throws Exception {
        String api = read(EXTERNAL);
        assertGatedRoute(api, "path.equals(\"/api/storage/external/cleanup\") && method.equals(\"POST\")",
                "StepUpGate.requireBundle(\"storage\", Messages.get(\"stepup.delete_old_dashcam_files\")",
                "triggerCleanup(body, out);");
        assertGatedRoute(api, "path.equals(\"/api/storage/external/format\") && method.equals(\"POST\")",
                "StepUpGate.requireBundle(\"storage\", Messages.get(\"stepup.format_the_sd_card\")",
                "formatSdCard(body, out);");
    }

    @Test
    public void safeKeepUploadTargetChangesAskFirst() throws Exception {
        java.lang.reflect.Method rule = Class.forName("com.overdrive.app.safekeep.SafeKeepApi")
                .getDeclaredMethod("sendsUploadsElsewhere", String.class, String.class);
        rule.setAccessible(true);
        for (String op : new String[] {"dest/add", "dest/update", "dest/reconfigure", "link/start"}) {
            assertEquals(op, true, rule.invoke(null, op, "{}"));
        }
        assertEquals(true, rule.invoke(null, "enable", "{\"enabled\":true}"));
        assertEquals(false, rule.invoke(null, "enable", "{\"enabled\":false}"));
        assertEquals(true, rule.invoke(null, "config", "{\"routes\":[]}"));
        assertEquals(false, rule.invoke(null, "config", "{\"limits\":{}}"));
        for (String op : new String[] {"status", "dest/test", "dest/remove", "pause", "restore/list"}) {
            assertEquals(op, false, rule.invoke(null, op, "{}"));
        }
        String api = read(SAFEKEEP);
        String gate = "sendsUploadsElsewhere(op, body) && !com.overdrive.app.server.StepUpGate.requireBundle(";
        for (String action : new String[] {"return enable(body, out);", "return patchConfig(body, out);",
                "return updateDestination(body, out);", "addDestination(body, out);", "linkStart(e, body, out);"}) {
            assertGatedRoute(api, "boolean post = \"POST\".equals(method);", gate, action);
        }
        assertTrue(api.contains("\"storage\", Messages.get(\"stepup.change_safekeep_uploads\")"));
    }

    @Test
    public void safeKeepShareLinkAsksFirst() throws Exception {
        String api = read(SAFEKEEP);
        assertGatedRoute(api, "case \"share\":", "Messages.get(\"stepup.create_a_share_link\")", "share(e, body, out);");
        int route = api.indexOf("case \"share\":");
        String gate = api.substring(route, api.indexOf("share(e, body, out);", route));
        assertTrue(gate.contains("StepUpGate.requireBundle(") && gate.contains("\"storage\""));
    }

    @Test
    public void turningSentryOffAsksFirst() throws Exception {
        String sentryOff = "StepUpGate.requireBundle(\"config\", Messages.get(\"stepup.turn_off_sentry\")";
        String surveillance = read(SURVEILLANCE);
        assertGatedRoute(surveillance, "cleanPath.equals(\"/api/surveillance/disable\")", sentryOff,
                "handleDisable(out);");
        String http = read(HTTP);
        assertGatedRoute(http, "path.startsWith(\"/api/stop/\")", sentryOff,
                "CameraDaemon.stopAllCamerasForExplicitUserStop()");
        assertGatedRoute(http, "path.equals(\"/api/stopall\")", sentryOff,
                "CameraDaemon.stopAllCamerasForExplicitUserStop()");
        // The updater, the app and the Telegram bot prepare a restart over loopback; the network can't.
        assertGatedRoute(surveillance, "cleanPath.equals(\"/api/surveillance/prepare-restart\")",
                "StepUpGate.loopbackOnly(out)", "handlePrepareRestart(out, body);");
        int abort = surveillance.indexOf("cleanPath.equals(\"/api/surveillance/abort-restart\")");
        assertFalse(surveillance.substring(abort, surveillance.indexOf("CameraDaemon.abortCameraRestartPreparation();", abort))
                .contains("StepUpGate"));
        String gate = read("app/src/main/java/com/overdrive/app/server/StepUpGate.java");
        int helper = gate.indexOf("public static boolean loopbackOnly(");
        String body = gate.substring(helper, gate.indexOf("\n    }\n", helper));
        assertTrue(body.contains("f == null || (f.loopback && !f.tunnelRelayed)"));
        assertFalse(body.contains("Uid") || body.contains("isLocalSessionCaller"));
    }

    @Test
    public void aQuickControlThatTurnsSentryOffAsksOnceOnTheRunGate() throws Exception {
        java.lang.reflect.Method need = KeymapApiHandler.class.getDeclaredMethod("stepUpNeed", JSONObject.class, int.class);
        need.setAccessible(true);
        JSONObject action = new JSONObject().put("kind", "api").put("method", "POST").put("path", "/api/surveillance/disable");
        assertEquals("run", need.invoke(null, action, 8));
        assertNull(need.invoke(null, action.put("path", "/api/surveillance/enable"), 8));
    }

    @Test
    public void onlyPayloadsThatTurnSentryOffAsk() throws Exception {
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("surveillanceEnabled", false)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("surveillanceEnabled", 0)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("scheduleEnabled", true)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("scheduleRules", new org.json.JSONArray())));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("operatingMode", "onOnly")));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("surveillanceEnabled", true)));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("operatingMode", "onAndOff")));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("sensitivityLevel", 3)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("di5ParkedKeepAlive", false)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("byd100fParkedSentry", false)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject()
                .put("di5ParkedKeepAliveSkipSafeZones", true)));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject()
                .put("di5ParkedKeepAliveSafeZoneIds", new org.json.JSONArray().put("home"))));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("di5ParkedKeepAlive", true)));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("byd100fParkedSentry", true)));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject()
                .put("di5ParkedKeepAliveSkipSafeZones", false)));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("scheduleEnabled", false)));
        assertFalse(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("scheduleEnabled", false)
                .put("scheduleRules", new org.json.JSONArray())));
        assertTrue(SurveillanceApiHandler.mayTurnSentryOff(new JSONObject().put("scheduleEnabled", "false")));

        String sentryOff = "StepUpGate.requireBundle(\"config\", Messages.get(\"stepup.turn_off_sentry\")";
        // Same gate; the text says "turn off Sentry" or, for a higher cutoff, "stop Sentry sooner".
        assertGatedRoute(read(SURVEILLANCE), "cleanPath.equals(\"/api/surveillance/config\") && method.equals(\"POST\")",
                "StepUpGate.requireBundle(\"config\", Messages.get(ask), out)", "handleConfigPost(out, body);");
        assertGatedRoute(read(SAFE_LOCATIONS), "boolean write =", sentryOff, "mgr.setFeatureEnabled(enabled);");
        assertGatedRoute(read(SAFE_LOCATIONS), "boolean write =", sentryOff, "mgr.addZone(req);");
        assertGatedRoute(read(QUALITY), "\"surveillance\".equals(section) && SurveillanceApiHandler.mayTurnSentryOff(data)",
                sentryOff, "UnifiedConfigManager.updateSection(");
        // The low-battery cutoff lives in "power"; the generic writer asks for any change to it.
        java.lang.reflect.Field sections = QualitySettingsApiHandler.class.getDeclaredField("STEP_UP_SECTIONS");
        sections.setAccessible(true);
        assertTrue(((java.util.Set<?>) sections.get(null)).contains("power"));
    }

    @Test
    public void retentionChangesThatDeleteMoreAsk() throws Exception {
        JSONObject limits = new JSONObject().put("recordingsLimitMb", 500).put("surveillanceLimitMb", 0);
        assertTrue(QualitySettingsApiHandler.lowersLimit(limits, "recordingsLimitMb", 1000));
        assertTrue(QualitySettingsApiHandler.lowersLimit(limits, "recordingsLimitMb", 0));
        assertFalse(QualitySettingsApiHandler.lowersLimit(limits, "recordingsLimitMb", 500));
        assertFalse(QualitySettingsApiHandler.lowersLimit(limits, "surveillanceLimitMb", 1000));
        assertFalse(QualitySettingsApiHandler.lowersLimit(limits, "tripsLimitMb", 1000));

        String quality = read(QUALITY);
        assertGatedRoute(quality, "lowersLimit(settings, \"recordingsLimitMb\"",
                "StepUpGate.requireBundle(\"storage\", Messages.get(\"stepup.delete_recordings\")",
                "storage.setRecordingsStorageType(type)");
        assertGatedRoute(quality, "\"storage\".equals(section) ? \"stepup.delete_recordings\"",
                "StepUpGate.requireBundle(\"storage\", Messages.get(retention)", "UnifiedConfigManager.updateSection(");
        String external = read(EXTERNAL);
        assertGatedRoute(external, "if (cleansMore(config, cleaner)",
                "StepUpGate.requireBundle(\"storage\", Messages.get(\"stepup.delete_old_dashcam_files\")",
                "cleaner.setEnabledNoSave(enabledValue);");
        String rule = external.substring(external.indexOf("static boolean cleansMore("));
        rule = rule.substring(0, rule.indexOf("}"));
        assertTrue(rule.contains("\"enabled\"") && rule.contains("\"reservedSpaceMb\", Long.MIN_VALUE) >")
                && rule.contains("\"protectedHours\", Integer.MAX_VALUE) <")
                && rule.contains("\"minFilesKeep\", Integer.MAX_VALUE) <"));
    }

    @Test
    public void thePromptSaysWhatWillHappen() throws Exception {
        JSONObject stepup = new JSONObject(read("app/src/main/assets/server-i18n/en.json")).getJSONObject("stepup");
        for (String key : new String[] {"delete_recordings", "delete_old_dashcam_files", "format_the_sd_card",
                "create_a_share_link", "turn_off_sentry", "change_safekeep_uploads"}) {
            assertTrue("no stepup." + key, stepup.optString(key, "").length() > 0);
        }
        // The sheet shows the car's description under the generic title for the storage gate.
        String auth = read("app/src/main/assets/web/shared/auth.js");
        int described = auth.indexOf("const DESCRIBED_GATES = {");
        assertTrue(described > 0 && auth.indexOf("storage: true", described) > described
                && auth.indexOf("storage: true", described) < auth.indexOf("};", described));
    }

    private static void assertGatedRoute(String source, String route, String gate, String action) {
        int r = source.indexOf(route);
        int g = source.indexOf(gate, r);
        int a = source.indexOf(action, r);
        assertTrue(route + " is missing", r >= 0);
        assertTrue(route + " is not gated", g > r);
        assertTrue(route + " acts before the step-up check", a > g);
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
