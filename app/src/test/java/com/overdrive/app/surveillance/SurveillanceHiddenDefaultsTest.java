package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.assist.DiLink5AssistOffProfile;
import com.overdrive.app.config.BluetoothKeepAlivePolicy;
import com.overdrive.app.config.UnifiedConfigManager;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.junit.Test;

/**
 * SurvSettings.HIDDEN_DEFAULTS (surveillance.js) drives the Simple-mode "Custom settings active"
 * note. Each default must equal what a fresh install's config endpoints return for that key.
 */
public class SurveillanceHiddenDefaultsTest {

    private static final String JS = "app/src/main/assets/web/shared/surveillance.js";
    private static final String HTML = "app/src/main/assets/web/local/surveillance.html";
    private static final String HANDLER =
            "app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java";
    private static final String UCM =
            "app/src/main/java/com/overdrive/app/config/UnifiedConfigManager.kt";

    /** Keys sendConfig reads from the saved "surveillance" section with an optX fallback. */
    private static final String[] SURVEILLANCE_SECTION_KEYS = {
            "accOffMode", "mobileDataKeepAlive", "di5CloudKeepAlive", "di5ParkedKeepAlive",
            "screenDeterrentDurationSeconds", "screenDeterrentMessage",
            "deterrentTrigger", "deterrentZone", "deterrentScheduleEnabled",
            "deterrentScheduleStartMin", "deterrentScheduleEndMin", "impactSensitivity",
    };

    @Test
    public void tableParsesWithUniqueKeys() throws Exception {
        JSONArray table = hiddenDefaults();
        assertTrue("HIDDEN_DEFAULTS is empty", table.length() > 0);
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < table.length(); i++) {
            JSONArray row = table.getJSONArray(i);
            assertEquals("row " + i + " must be [key, default, elementId, rule]", 4, row.length());
            assertTrue("duplicate key " + row.getString(0), keys.add(row.getString(0)));
        }
    }

    @Test
    public void everyElementIdExistsInThePage() throws Exception {
        String html = readRepositoryFile(HTML);
        JSONArray table = hiddenDefaults();
        for (int i = 0; i < table.length(); i++) {
            String id = table.getJSONArray(i).getString(2);
            assertTrue("surveillance.html has no id=\"" + id + "\"",
                    html.contains("id=\"" + id + "\""));
        }
    }

    @Test
    public void everyDefaultMatchesTheFreshInstallValue() throws Exception {
        Map<String, Object> fresh = freshInstallValues();
        JSONArray table = hiddenDefaults();
        for (int i = 0; i < table.length(); i++) {
            JSONArray row = table.getJSONArray(i);
            String key = row.getString(0);
            assertTrue("no Java-side default checked for " + key, fresh.containsKey(key));
            // The page compares String(saved) with String(default); do the same.
            assertEquals("HIDDEN_DEFAULTS[" + key + "] vs Java effective default",
                    String.valueOf(fresh.get(key)), String.valueOf(row.get(1)));
        }
    }

    /** What GET /api/surveillance/config (plus the unified and OEM reads the page merges) returns. */
    private static Map<String, Object> freshInstallValues() throws Exception {
        JSONObject root = new JSONObject();
        UnifiedConfigManager.ensureDefaults(root);
        JSONObject surv = root.getJSONObject("surveillance");
        JSONObject recording = root.getJSONObject("recording");
        JSONObject vehicle = root.getJSONObject("vehicle");
        JSONObject oem = root.getJSONObject("oemDashcam");
        String handler = stripSpaces(readRepositoryFile(HANDLER));
        Map<String, Object> v = new HashMap<>();

        // A seeded value wins; otherwise the handler's own optX fallback applies.
        // di5CloudKeepAlive is also ANDed with a build gate, which can only make it false.
        for (String key : SURVEILLANCE_SECTION_KEYS) {
            v.put(key, surv.has(key) ? surv.get(key) : handlerFallback(handler, key));
        }
        v.put("bluetoothKeepAlive", BluetoothKeepAlivePolicy.enabled(root));

        // assistOff.* comes from the vehicle section's assistOff* keys.
        JSONObject assistOff = DiLink5AssistOffProfile.fromVehicle(vehicle).toJson();
        assistOff.put(DiLink5AssistOffProfile.JSON_WHILE_DRIVING,
                DiLink5AssistOffProfile.whileDrivingFromVehicle(vehicle));
        for (String c : new String[] {"cpd", "lda", "elka", "dms", "slw", "whileDriving"}) {
            v.put("assistOff." + c, assistOff.get(c));
        }

        // Pipeline settings: the saved section parsed into SurveillanceConfig, emitted under
        // JSON names that differ from the stored ones (e.g. loiteringTimeSeconds -> loiteringTime).
        SurveillanceConfig c = parseSurveillanceSection(surv);
        boolean[] cams = c.getCameraEnabled();
        sentry(v, handler, "environmentPreset", "sentryConfig.getEnvironmentPreset()", c.getEnvironmentPreset());
        sentry(v, handler, "sensitivityLevel", "sentryConfig.getSensitivityLevel()", c.getSensitivityLevel());
        sentry(v, handler, "detectionZone", "sentryConfig.getDetectionZone()", c.getDetectionZone());
        sentry(v, handler, "loiteringTime", "sentryConfig.getLoiteringTimeSeconds()", c.getLoiteringTimeSeconds());
        sentry(v, handler, "approachTrigger", "sentryConfig.getApproachTriggerSeconds()", c.getApproachTriggerSeconds());
        sentry(v, handler, "shadowFilter", "sentryConfig.getShadowFilterMode()", c.getShadowFilterMode());
        sentry(v, handler, "motionSalienceEnabled", "sentryConfig.isMotionSalienceEnabled()", c.isMotionSalienceEnabled());
        sentry(v, handler, "discardEmptyBrightMotionEvents", "sentryConfig.isDiscardEmptyBrightMotionEvents()",
                c.isDiscardEmptyBrightMotionEvents());
        sentry(v, handler, "discardEmptyMotionAtNight", "sentryConfig.isDiscardEmptyMotionAtNight()",
                c.isDiscardEmptyMotionAtNight());
        sentry(v, handler, "cameraFront", "cameras[0]", cams[0]);
        sentry(v, handler, "cameraRight", "cameras[1]", cams[1]);
        sentry(v, handler, "cameraRear", "cameras[2]", cams[2]);
        sentry(v, handler, "cameraLeft", "cameras[3]", cams[3]);
        sentry(v, handler, "detectPerson", "sentryConfig.isDetectPerson()", c.isDetectPerson());
        sentry(v, handler, "detectCar", "sentryConfig.isDetectCar()", c.isDetectCar());
        sentry(v, handler, "detectBike", "sentryConfig.isDetectBike()", c.isDetectBike());
        sentry(v, handler, "detectAnimal", "sentryConfig.isDetectAnimal()", c.isDetectAnimal());
        sentry(v, handler, "motionHeatmap", "sentryConfig.isMotionHeatmapEnabled()", c.isMotionHeatmapEnabled());
        sentry(v, handler, "filterDebugLog", "sentryConfig.isFilterDebugLogEnabled()", c.isFilterDebugLogEnabled());
        sentry(v, handler, "preRecordSeconds", "sentryConfig.getPreRecordSeconds()", c.getPreRecordSeconds());
        sentry(v, handler, "postRecordSeconds", "sentryConfig.getPostRecordSeconds()", c.getPostRecordSeconds());

        assertTrue("recordingCodec must come from recording.codec",
                handler.contains("config.put(\"recordingCodec\",recording.optString(\"codec\","));
        v.put("recordingCodec", recording.get("codec"));
        // The page reads these from /api/settings/unified, i.e. the saved file.
        v.put("segmentDurationMinutes", recording.get("segmentDurationMinutes"));
        v.put("rectifyStrength", recording.get("rectifyStrength"));
        JSONObject camera = root.getJSONObject("camera");
        v.put("lowPowerWhileParked", camera.optBoolean("surveillanceIdleThrottle", false)
                || oem.optBoolean("idleThrottleWhenParked", false));

        // /api/oem-dashcam/config -> UnifiedConfigManager.getOemSurveillanceMode().
        String ucm = stripSpaces(readRepositoryFile(UCM));
        assertTrue(ucm.contains("if(oem.has(\"surveillanceMode\"))returnoem.optString(\"surveillanceMode\",\"off\")"));
        assertTrue(ucm.contains("returnif(legacy!=null&&legacy.optBoolean(\"enabled\",false))\"smart\"else\"off\""));
        JSONObject legacy = oem.optJSONObject("surveillance");
        v.put("oemSurveillanceMode", oem.has("surveillanceMode")
                ? oem.optString("surveillanceMode", "off")
                : (legacy != null && legacy.optBoolean("enabled", false)) ? "smart" : "off");
        return v;
    }

    /** The default of the handler's survConfig.optX("key", default) call. */
    private static Object handlerFallback(String handler, String key) throws Exception {
        Matcher m = Pattern.compile("survConfig\\.opt(?:String|Int|Boolean)\\(\"" + key + "\",([^)]+)\\)")
                .matcher(handler);
        assertTrue("sendConfig has no survConfig.optX(\"" + key + "\", ...)", m.find());
        return new JSONArray("[" + m.group(1) + "]").get(0);
    }

    private static void sentry(Map<String, Object> v, String handler, String key, String expr, Object value) {
        assertTrue("sendConfig no longer emits " + key + " from " + expr,
                handler.contains("config.put(\"" + key + "\"," + expr + ")"));
        v.put(key, value);
    }

    /** SurveillanceConfigManager.loadConfig() hands the saved section to this private parser. */
    private static SurveillanceConfig parseSurveillanceSection(JSONObject surv) throws Exception {
        Method parse = SurveillanceConfigManager.class.getDeclaredMethod("parseConfig", JSONObject.class);
        parse.setAccessible(true);
        return (SurveillanceConfig) parse.invoke(new SurveillanceConfigManager(new File("unused")), surv);
    }

    private static JSONArray hiddenDefaults() throws Exception {
        String js = readRepositoryFile(JS);
        int start = js.indexOf("HIDDEN_DEFAULTS: [");
        assertFalse("surveillance.js has no HIDDEN_DEFAULTS", start < 0);
        // The tokener stops at the bracket that closes the array.
        return new JSONArray(new JSONTokener(js.substring(js.indexOf('[', start))));
    }

    private static String stripSpaces(String s) {
        return s.replaceAll("\\s+", "");
    }

    private static String readRepositoryFile(String relativePath) throws Exception {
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
