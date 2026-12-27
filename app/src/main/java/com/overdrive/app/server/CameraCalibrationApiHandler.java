package com.overdrive.app.server;

import android.content.Context;
import android.content.pm.PackageManager;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.config.VehicleModelSelection;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.setup.BydCarTypeCodes;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * GET /api/cameras/calibration: the 360 camera calibration of this car's project, read from the
 * car's own 360 app; {@code ?project=<code>} picks another project the app carries. Only the
 * model's standard values are readable: each car's own calibration is private to that app.
 * {@code carType} is BYD's code for this car, so a caller can choose from {@code projects} when
 * the model alone doesn't.
 */
public final class CameraCalibrationApiHandler {
    public static final String PATH = "/api/cameras/calibration";

    static final String AVM_PACKAGE = "com.byd.avc";
    static final String AVM_APK = "/system/app/AutoVideo/AutoVideo.apk";
    static final String ROOT = "assets/resource_byd/";
    static final String CONFIG = "carmodel/calib_config/avm_config.yaml";
    static final String INIT = "calibration_param_init.yaml";
    static final int MAX_FILE_BYTES = 256 * 1024;

    /** Owner-selected model to the 360 app's project, only for cars that line up with it. */
    private static final String[][] MODEL_PROJECTS = {
        {"atto3-evo", "sc2e2"},
    };

    private CameraCalibrationApiHandler() {}

    public static boolean handle(String method, String path, OutputStream out) throws Exception {
        if (!PATH.equals(path) && !path.startsWith(PATH + "?")) return false;
        if (!"GET".equals(method)) {
            HttpResponse.sendError(out, 405, "Method Not Allowed");
            return true;
        }
        String requested = GenAiApiHandler.queryParam(path, "project");
        String project = requested.isEmpty() ? modelProject() : requested;

        Calibration calibration = null;
        File apk = avmApk();
        if (apk != null) {
            try {
                calibration = read(apk, project);
            } catch (IOException | RuntimeException e) {
                CameraDaemon.log("Camera calibration: cannot read " + apk + ": " + e);
            }
        }

        JSONObject json = new JSONObject().put("success", true);
        JSONArray projects = new JSONArray();
        JSONObject init = new JSONObject();
        String reason = null;
        if (calibration == null) {
            reason = "no-app";
        } else {
            for (String p : calibration.projects) projects.put(p);
            for (Map.Entry<String, String> e : calibration.init.entrySet()) {
                init.put(e.getKey(), e.getValue());
            }
            if (calibration.config == null) {
                reason = calibration.projects.isEmpty() ? "no-calibration" : "unknown-project";
            }
        }
        boolean found = reason == null;
        json.put("project", found ? project : JSONObject.NULL);
        json.put("source", found ? "model" : JSONObject.NULL);
        json.put("config", found ? calibration.config : JSONObject.NULL);
        json.put("init", init);
        json.put("projects", projects);
        int carType = BydCarTypeCodes.parseCode(
                NavMapApiHandler.systemProperty(BydCarTypeCodes.CAR_TYPE_PROPERTY));
        json.put("carType", carType > 0 ? carType : JSONObject.NULL);
        if (!found) json.put("reason", reason);
        HttpResponse.sendJson(out, json.toString());
        return true;
    }

    /** What one 360 app carries, plus the files of the project asked for. */
    static final class Calibration {
        final TreeSet<String> projects = new TreeSet<>();
        String config;
        final TreeMap<String, String> init = new TreeMap<>();
    }

    /** Lists the projects with an {@code avm_config.yaml} and reads {@code project}'s files. */
    static Calibration read(File apk, String project) throws IOException {
        Calibration result = new Calibration();
        try (ZipFile zip = new ZipFile(apk)) {
            Map<String, ZipEntry> configs = new HashMap<>();
            Map<String, ZipEntry> inits = new TreeMap<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.startsWith(ROOT)) continue;
                String rest = name.substring(ROOT.length());
                int slash = rest.indexOf('/');
                if (slash <= 0) continue;
                String p = rest.substring(0, slash);
                String tail = rest.substring(slash + 1);
                String lower = tail.toLowerCase(Locale.ROOT);
                if (lower.equals(CONFIG)) {
                    configs.put(p, entry);
                    result.projects.add(p);
                } else if (p.equals(project) && lower.endsWith("/" + INIT)
                        && tail.indexOf('/') == tail.length() - INIT.length() - 1) {
                    inits.put(tail.substring(0, tail.indexOf('/')), entry);
                }
            }
            ZipEntry config = project == null ? null : configs.get(project);
            if (config == null) return result;
            result.config = text(zip, config);
            if (result.config == null) return result;
            for (Map.Entry<String, ZipEntry> e : inits.entrySet()) {
                String text = text(zip, e.getValue());
                if (text != null) result.init.put(e.getKey(), text);
            }
        }
        return result;
    }

    /** The entry as UTF-8, or null past {@link #MAX_FILE_BYTES}. */
    private static String text(ZipFile zip, ZipEntry entry) throws IOException {
        if (entry.getSize() > MAX_FILE_BYTES) return null;
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (bytes.size() + n > MAX_FILE_BYTES) return null;
                bytes.write(buffer, 0, n);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static File avmApk() {
        try {
            Context context = CameraDaemon.getAppContext();
            if (context != null) {
                File apk = new File(context.getPackageManager().getApplicationInfo(
                        AVM_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES).sourceDir);
                if (apk.canRead()) return apk;
            }
        } catch (Exception ignored) {
            // Not resolvable here: try where the app ships.
        }
        File apk = new File(AVM_APK);
        return apk.canRead() ? apk : null;
    }

    private static String modelProject() {
        try {
            JSONObject vehicle = UnifiedConfigManager.getVehicle();
            String model = VehicleModelSelection.resolvedModelId(
                    vehicle.optString("modelId", ""), vehicle.optString("modelSource", ""));
            if (model == null) return null;
            for (String[] row : MODEL_PROJECTS) {
                if (row[0].equals(model.toLowerCase(Locale.ROOT))) return row[1];
            }
        } catch (RuntimeException ignored) {
            // No model, no project.
        }
        return null;
    }
}
