package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.assist.DiLink5AssistOffProfile;
import com.overdrive.app.config.BluetoothKeepAlivePolicy;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.overlay.StatusOverlayIconAppearance;
import com.overdrive.app.parking.ParkingConfig;
import com.overdrive.app.server.QualitySettingsApiHandler;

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
 * SurvSettings.HIDDEN_DEFAULTS and HIDDEN_STORE_DEFAULTS (surveillance.js) drive the Simple-mode
 * "Custom settings active" note. Each default must equal what a fresh install's endpoints return.
 */
public class SurveillanceHiddenDefaultsTest {

    private static final String JS = "app/src/main/assets/web/shared/surveillance.js";
    private static final String HTML = "app/src/main/assets/web/local/surveillance.html";
    private static final String HANDLER =
            "app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java";
    private static final String UCM =
            "app/src/main/java/com/overdrive/app/config/UnifiedConfigManager.kt";
    private static final String QSH =
            "app/src/main/java/com/overdrive/app/server/QualitySettingsApiHandler.java";

    /** HIDDEN_STORE_DEFAULTS entries that are false by construction, with why. */
    private static final Map<String, String> RELATIONAL = new HashMap<>();
    static {
        RELATIONAL.put("sideCamBoost", "on when Q1/Q3 carry a quadrant override; a fresh install has none");
        RELATIONAL.put("roiZones", "on when a camera's detection zone is enabled; none is on a fresh install");
        RELATIONAL.put("screenDeterrentImage", "on when an uploaded asset exists; a fresh install has none");
        RELATIONAL.put("surveillanceQualityCustom", "on when the parked tier differs from the driving tier it follows");
        RELATIONAL.put("surveillanceCameraFpsCustom", "on when the parked fps differs from the driving fps it follows");
        RELATIONAL.put("surveillanceLayoutCustom", "on when the sentry layout differs from the dashcam layout it follows");
        RELATIONAL.put("surveillanceUseWindshieldCustom", "on when sentry's windshield choice differs from the dashcam one");
        RELATIONAL.put("telemetryFieldsCustom", "on when the sentry fields differ from the legacy default an absent list means");
    }

    /** Keys sendConfig reads from the saved "surveillance" section with an optX fallback. */
    private static final String[] SURVEILLANCE_SECTION_KEYS = {
            "accOffMode", "mobileDataKeepAlive", "parkedWifiRejoin", "di5CloudKeepAlive", "di5ParkedKeepAlive",
            "screenDeterrentDurationSeconds", "screenDeterrentMessage",
            "screenDeterrentTrigger", "screenDeterrentZone",
            "screenDeterrentMaxSessionSeconds", "screenDeterrentCooldownSeconds",
            "deterrentTrigger", "deterrentZone", "deterrentScheduleEnabled",
            "deterrentScheduleStartMin", "deterrentScheduleEndMin", "impactSensitivity",
            "keepUsbPowerOnAccOff", "screenDeterrentEnabled", "impactDetection", "impactDeterrentAction",
    };

    @Test
    public void tablesParseWithKeysUniqueAcrossBoth() throws Exception {
        Set<String> keys = new HashSet<>();
        for (String name : new String[] {"HIDDEN_DEFAULTS", "HIDDEN_STORE_DEFAULTS"}) {
            JSONArray table = table(name);
            assertTrue(name + " is empty", table.length() > 0);
            for (int i = 0; i < table.length(); i++) {
                JSONArray row = table.getJSONArray(i);
                assertEquals(name + " row " + i + " must be [key, default, elementId, rule]", 4, row.length());
                assertTrue("duplicate key " + row.getString(0), keys.add(row.getString(0)));
            }
        }
        assertTrue("RELATIONAL lists a key the store table no longer has",
                keys.containsAll(RELATIONAL.keySet()));
    }

    @Test
    public void everyElementIdExistsInThePage() throws Exception {
        String html = readRepositoryFile(HTML);
        for (String name : new String[] {"HIDDEN_DEFAULTS", "HIDDEN_STORE_DEFAULTS"}) {
            JSONArray table = table(name);
            for (int i = 0; i < table.length(); i++) {
                String id = table.getJSONArray(i).getString(2);
                assertTrue("surveillance.html has no id=\"" + id + "\"",
                        html.contains("id=\"" + id + "\""));
            }
        }
    }

    @Test
    public void everyDefaultMatchesTheFreshInstallValue() throws Exception {
        Map<String, Object> fresh = freshInstallValues();
        JSONArray table = table("HIDDEN_DEFAULTS");
        for (int i = 0; i < table.length(); i++) {
            JSONArray row = table.getJSONArray(i);
            String key = row.getString(0);
            assertTrue("no Java-side default checked for " + key, fresh.containsKey(key));
            // The page compares String(saved) with String(default); do the same.
            assertEquals("HIDDEN_DEFAULTS[" + key + "] vs Java effective default",
                    String.valueOf(fresh.get(key)), String.valueOf(row.get(1)));
        }
    }

    @Test
    public void everyStoreDefaultMatchesTheJavaSide() throws Exception {
        Map<String, Object> fresh = freshStoreValues();
        JSONArray table = table("HIDDEN_STORE_DEFAULTS");
        for (int i = 0; i < table.length(); i++) {
            JSONArray row = table.getJSONArray(i);
            String key = row.getString(0);
            if (RELATIONAL.containsKey(key)) {
                assertEquals(key + " is a comparison, so its default is false", Boolean.FALSE, row.get(1));
                continue;
            }
            assertTrue("no Java-side default checked for " + key, fresh.containsKey(key));
            assertEquals("HIDDEN_STORE_DEFAULTS[" + key + "] vs Java effective default",
                    String.valueOf(fresh.get(key)), String.valueOf(row.get(1)));
        }
    }

    /** The relational entries are false on a fresh install, through the fallbacks storeValues() mirrors. */
    @Test
    public void relationalEntriesFollowTheJavaFallbacks() throws Exception {
        JSONObject root = freshRoot();
        JSONObject surv = root.getJSONObject("surveillance");
        String qsh = stripSpaces(readRepositoryFile(QSH));
        String js = readRepositoryFile(JS);

        SurveillanceConfig c = parseSurveillanceSection(surv);
        for (int q = 0; q < 4; q++) assertFalse("ROI enabled for Q" + q, c.isRoiEnabled(q));
        for (int q : new int[] {1, 3}) {
            assertNull(c.getQuadrantSensitivityOverride(q));
            assertNull(c.getQuadrantDetectionZoneOverride(q));
        }
        assertEquals("", surv.getString("screenDeterrentImagePath"));

        // Parked tier: recording.surveillanceQuality, else the driving tier, parsed like tier() in storeValues().
        assertFalse(root.getJSONObject("recording").has("surveillanceQuality"));
        assertTrue(qsh.contains("recCfg.optString(\"surveillanceQuality\",recCfg.optString(\"recordingQuality\",null))"));
        StringBuilder tiers = new StringBuilder();
        for (GpuPipelineConfig.RecordingQuality t : GpuPipelineConfig.RecordingQuality.values()) {
            tiers.append(tiers.length() == 0 ? "['" : "', '").append(t.name());
        }
        assertTrue("storeValues() tier list differs from RecordingQuality", js.contains(tiers + "']"));
        assertEquals(GpuPipelineConfig.RecordingQuality.STANDARD, GpuPipelineConfig.RecordingQuality.fromString(null));

        // Parked fps: explicit Sentry target, else driving target, with a 10 fps floor.
        assertFalse(root.getJSONObject("camera").has("surveillanceTargetFps"));
        assertTrue(qsh.contains("currentFps=cameraConfig.optInt(\"targetFps\",15);"));
        assertTrue(qsh.contains("currentSurveillanceFps=com.overdrive.app.config.UnifiedConfigManager.resolveSurveillanceTargetFps(cameraConfig);"));
        assertTrue(js.contains("const sentryFps = typeof cam.surveillanceTargetFps === 'number'"));
        assertTrue(js.contains("!== Math.max(10, Math.min(60, sentryFps));"));

        // Sentry layout and windshield: unset keys inherit the dashcam ones.
        assertFalse(surv.has("recordingLayout"));
        assertFalse(surv.has("useWindshield"));
        assertTrue(qsh.contains("Stringlayout=recording.optString(\"recordingLayout\",\"standard\");"));
        assertTrue(qsh.contains("booleanuseWindshield=recording.optBoolean(\"dashcamUseWindshield\",false);"));
        assertTrue(qsh.contains("layout=surveillance.optString(\"recordingLayout\",layout);"));
        assertTrue(qsh.contains("if(surveillance.has(\"useWindshield\"))"));

        // Telemetry fields: an absent list resolves to the catalog's legacyDefault keys.
        assertFalse(root.getJSONObject("telemetryOverlay").has("fields"));
        assertTrue(qsh.contains("o.put(\"legacyDefault\",f.isLegacyDefault());"));
        assertTrue(qsh.contains(".fromJsonArray(arr).toJsonArray()"));
    }

    @Test
    public void clipLocationMetadataDefaultsOffAndMigratesExistingPlaceTagging() throws Exception {
        String configSource = readRepositoryFile(UCM);
        String apiSource = readRepositoryFile(QSH);
        assertTrue(configSource.contains("!recordingGeo.has(\"embedLocation\")"));
        assertTrue(configSource.contains("!surveillanceGeo.has(\"embedLocation\")"));
        assertTrue(apiSource.contains("outRec.put(\"embedLocation\""));
        assertTrue(apiSource.contains("outSur.put(\"embedLocation\""));

        JSONObject fresh = freshRoot();
        JSONObject freshGeo = fresh.getJSONObject("geocoding");
        assertFalse(freshGeo.getJSONObject("recording").getBoolean("embedLocation"));
        assertFalse(freshGeo.getJSONObject("surveillance").getBoolean("embedLocation"));

        JSONObject existing = new JSONObject().put("geocoding", new JSONObject()
                .put("recording", new JSONObject().put("enabled", true).put("allowOnline", false))
                .put("surveillance", new JSONObject().put("enabled", false).put("allowOnline", false)));
        UnifiedConfigManager.ensureDefaults(existing);
        JSONObject migratedGeo = existing.getJSONObject("geocoding");
        assertTrue("preserve the old recording metadata behaviour",
                migratedGeo.getJSONObject("recording").getBoolean("embedLocation"));
        assertFalse("keep the disabled surveillance preference off",
                migratedGeo.getJSONObject("surveillance").getBoolean("embedLocation"));

        migratedGeo.getJSONObject("recording").put("embedLocation", false);
        UnifiedConfigManager.ensureDefaults(existing);
        assertFalse("do not overwrite an explicit metadata preference",
                migratedGeo.getJSONObject("recording").getBoolean("embedLocation"));
    }

    /** What the stores behind HIDDEN_STORE_DEFAULTS return on a fresh install. */
    private static Map<String, Object> freshStoreValues() throws Exception {
        JSONObject root = freshRoot();
        Map<String, Object> v = new HashMap<>();

        // GET /api/parking/status: ParkingConfig.fromSection(saved parking section).
        ParkingConfig park = ParkingConfig.fromSection(root.optJSONObject(ParkingConfig.SECTION));
        v.put("parkingEnabled", park.enabled);
        v.put("parkingSnapshots", park.snapshots);
        v.put("parkingNeighbours", park.neighbours);
        v.put("parkingSignage", park.signage);
        v.put("parkingRetentionDays", park.retentionDays);
        v.put("parkingStorageCapMb", park.storageCapMb);
        // The parking place-name rows count only once the card has its own choice (not inherited).
        Method view = QualitySettingsApiHandler.class.getDeclaredMethod("parkingGeocodingView", JSONObject.class);
        view.setAccessible(true);
        JSONObject own = (JSONObject) view.invoke(null, new JSONObject().put("parking", new JSONObject()));
        assertFalse(own.getBoolean("inherited"));
        v.put("parkingGeocodingEnabled", own.get("enabled"));
        v.put("parkingGeocodingOnline", own.get("allowOnline"));

        // GET /api/settings/geocoding echoes the seeded surveillance and advanced sections.
        JSONObject geo = root.getJSONObject("geocoding");
        v.put("survGeocodingEnabled", geo.getJSONObject("surveillance").get("enabled"));
        v.put("survGeocodingEmbedLocation", geo.getJSONObject("surveillance").get("embedLocation"));
        v.put("survGeocodingOnline", geo.getJSONObject("surveillance").get("allowOnline"));
        v.put("geocodingCustomUrl", geo.getJSONObject("advanced").get("customNominatimBase"));

        // GET /api/settings/status-overlay: the seeded value, else the handler's fallback, clamped.
        String qsh = stripSpaces(readRepositoryFile(QSH));
        int getStart = qsh.indexOf("voidsendStatusOverlaySettings(");
        assertFalse("no sendStatusOverlaySettings", getStart < 0);
        String get = qsh.substring(getStart, qsh.indexOf("HttpResponse.sendJson", getStart));
        JSONObject so = root.getJSONObject("statusOverlay");
        for (String k : new String[] {"cameraVisible", "replayVisible", "tripVisible"}) {
            v.put("statusOverlay." + k, so.has(k) ? so.get(k) : optFallback(get, "saved", k));
        }
        assertTrue(get.contains("clampStoredOpacity(saved.optInt(\"chipOpacity\","));
        assertTrue(get.contains("clampStoredOpacity(saved.optInt(\"iconOpacity\","));
        assertTrue(get.contains("clampStoredSizeDp(saved.optInt(\"iconSizeDp\","));
        v.put("statusOverlay.chipOpacity", StatusOverlayIconAppearance.clampStoredOpacity(
                so.optInt("chipOpacity", ((Number) optFallback(get, "saved", "chipOpacity")).intValue())));
        v.put("statusOverlay.iconOpacity", StatusOverlayIconAppearance.clampStoredOpacity(
                so.optInt("iconOpacity", ((Number) optFallback(get, "saved", "iconOpacity")).intValue())));
        v.put("statusOverlay.iconSizeDp", StatusOverlayIconAppearance.clampStoredSizeDp(
                so.optInt("iconSizeDp", ((Number) optFallback(get, "saved", "iconSizeDp")).intValue())));

        // GET /api/settings/telemetry-overlay -> UnifiedConfigManager.isTelemetryOverlayEnabledFor("surveillance").
        JSONObject tel = root.getJSONObject("telemetryOverlay");
        Matcher m = Pattern.compile("\"surveillance\"->tel\\.optBoolean\\(\"surveillanceEnabled\",([^)]+)\\)")
                .matcher(stripSpaces(readRepositoryFile(UCM)));
        assertTrue("isTelemetryOverlayEnabledFor no longer reads surveillanceEnabled", m.find());
        v.put("survTelemetryOverlay", tel.has("surveillanceEnabled")
                ? tel.get("surveillanceEnabled") : new JSONArray("[" + m.group(1) + "]").get(0));

        // The car's own DVR app stays on until it is switched off here (oemDashcam.disableNativeDvr).
        v.put("nativeDvrDisabled", root.getJSONObject("oemDashcam").get("disableNativeDvr"));
        return v;
    }

    private static JSONObject freshRoot() throws Exception {
        JSONObject root = new JSONObject();
        UnifiedConfigManager.ensureDefaults(root);
        return root;
    }

    /** What GET /api/surveillance/config (plus the unified and OEM reads the page merges) returns. */
    private static Map<String, Object> freshInstallValues() throws Exception {
        JSONObject root = freshRoot();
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
        // The schedule switch is read from the saved section through a separate local (survCfg).
        v.put("scheduleEnabled", surv.has("scheduleEnabled") ? surv.get("scheduleEnabled")
                : optFallback(handler, "survCfg", "scheduleEnabled"));
        v.put("bluetoothKeepAlive", BluetoothKeepAlivePolicy.enabled(root));
        JSONObject power = root.optJSONObject("power");
        v.put("lowSocCutoffPercent", power != null && power.has("lowSocCutoffPercent")
                ? power.get("lowSocCutoffPercent") : optFallback(handler, "powerConfig", "lowSocCutoffPercent"));

        // assistOff.* comes from the vehicle section's assistOff* keys.
        JSONObject assistOff = DiLink5AssistOffProfile.fromVehicle(vehicle).toJson();
        assistOff.put(DiLink5AssistOffProfile.JSON_WHILE_DRIVING,
                DiLink5AssistOffProfile.whileDrivingFromVehicle(vehicle));
        for (String c : new String[] {"cpd", "lda", "elka", "dms", "slw", "chime", "whileDriving"}) {
            v.put("assistOff." + c, assistOff.get(c));
        }
        v.put("assistOff.dmsMode", DiLink5AssistOffProfile.dmsModeFromVehicle(vehicle));

        // Pipeline settings: the saved section parsed into SurveillanceConfig, emitted under
        // JSON names that differ from the stored ones (e.g. loiteringTimeSeconds -> loiteringTime).
        SurveillanceConfig c = parseSurveillanceSection(surv);
        boolean[] cams = c.getCameraEnabled();
        sentry(v, handler, "environmentPreset", "sentryConfig.getEnvironmentPreset()", c.getEnvironmentPreset());
        sentry(v, handler, "sensitivityLevel", "sentryConfig.getSensitivityLevel()", c.getSensitivityLevel());
        sentry(v, handler, "detectionZone", "sentryConfig.getDetectionZone()", c.getDetectionZone());
        sentry(v, handler, "loiteringTime", "sentryConfig.getLoiteringTimeSeconds()", c.getLoiteringTimeSeconds());
        sentry(v, handler, "approachTrigger", "sentryConfig.getApproachTriggerSeconds()", c.getApproachTriggerSeconds());
        sentry(v, handler, "criticalDwell", "sentryConfig.getCriticalDwellSeconds()", c.getCriticalDwellSeconds());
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
        return optFallback(handler, "survConfig", key);
    }

    /** The default of a receiver.optX("key", default) call in space-stripped source. */
    private static Object optFallback(String source, String receiver, String key) throws Exception {
        Matcher m = Pattern.compile(receiver + "\\.opt(?:String|Int|Boolean)\\(\"" + key + "\",([^)]+)\\)")
                .matcher(source);
        assertTrue("no " + receiver + ".optX(\"" + key + "\", ...)", m.find());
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

    private static JSONArray table(String name) throws Exception {
        String js = readRepositoryFile(JS);
        int start = js.indexOf(name + ": [");
        assertFalse("surveillance.js has no " + name, start < 0);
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
