package com.overdrive.app.server;

import com.overdrive.app.launcher.AppLauncher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.util.Iterator;
import java.util.function.Supplier;

/**
 * JWT-only HTTP API for the Android Settings and WebUI Service Mode page. Changes come only from this site's own
 * pages (HttpServer's origin check).
 *
 * <ul>
 *   <li>{@code GET status}: the visit; during a hidden one also {@code home}, the package that has HOME now.</li>
 *   <li>{@code GET apps}: the apps a visit may hide.</li>
 *   <li>{@code POST start {endDate, hiddenPackages, disabledFeatures, hidden, keep}}: {@code hidden} (Hide
 *       OverDrive) and {@code keep}'s options are booleans only; any other key is refused.</li>
 *   <li>{@code GET|POST preset}: what Telegram's /service on starts from, saved as a start checks it.</li>
 *   <li>{@code POST end {reason}}: {@code phone} (the default) or {@code combo} (the on-car key combo).</li>
 * </ul>
 */
public final class ServiceModeApiHandler {
    private ServiceModeApiHandler() {}

    private static final String[] START_KEYS = {"endDate", "hiddenPackages", "disabledFeatures", "hidden", "keep"};
    private static volatile Supplier<String> home = ServiceModeApiHandler::currentHome;

    public static boolean handle(
            String method, String path, String body, OutputStream out) throws Exception {
        String cleanPath = path.contains("?")
                ? path.substring(0, path.indexOf("?")) : path;

        if (cleanPath.equals("/api/service-mode/status") && "GET".equals(method)) {
            JSONObject status = ServiceModeManager.getStatus();
            // A hidden visit hands HOME to the head unit's own home: show who has it.
            if (status.optBoolean("hidden", false)) status.put("home", homeNow());
            HttpResponse.sendJsonNoCors(out, status.toString());
            return true;
        }

        if (cleanPath.equals("/api/service-mode/apps") && "GET".equals(method)) {
            JSONObject response = new JSONObject();
            response.put("success", true);
            response.put("apps", AppLauncher.listUserLaunchableApps());
            HttpResponse.sendJsonNoCors(out, response.toString());
            return true;
        }

        if (cleanPath.equals("/api/service-mode/start") && "POST".equals(method)) {
            try {
                JSONObject request = requestObject(body);
                for (Iterator<String> keys = request.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    if (!isStartKey(key)) {
                        throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", key));
                    }
                }
                String endDate = request.optString("endDate", "");
                JSONArray packages = optionalArray(request, "hiddenPackages");
                JSONArray features = optionalArray(request, "disabledFeatures");
                JSONObject response = ServiceModeManager.startServiceMode(
                        endDate, packages, features, startOptions(request));
                HttpResponse.sendJsonNoCors(
                        out, response.optBoolean("success", false) ? 200 : 400,
                        response.toString());
            } catch (IllegalArgumentException invalid) {
                sendFailure(out, 400, errorText(invalid, "service_mode.invalid_request"));
            } catch (Throwable error) {
                sendFailure(out, 503, errorText(error, "service_mode.start_failed"));
            }
            return true;
        }

        if (cleanPath.equals("/api/service-mode/preset") && "GET".equals(method)) {
            HttpResponse.sendJsonNoCors(out, new JSONObject()
                    .put("success", true)
                    .put("preset", ServiceModeManager.getPreset())
                    .toString());
            return true;
        }

        if (cleanPath.equals("/api/service-mode/preset") && "POST".equals(method)) {
            try {
                JSONObject preset = ServiceModeManager.savePreset(requestObject(body));
                HttpResponse.sendJsonNoCors(out, new JSONObject()
                        .put("success", true)
                        .put("preset", preset)
                        .toString());
            } catch (IllegalArgumentException invalid) {
                sendFailure(out, 400, errorText(invalid, "service_mode.invalid_request"));
            } catch (Throwable error) {
                sendFailure(out, 503, errorText(error, "service_mode.persist_failed"));
            }
            return true;
        }

        if (cleanPath.equals("/api/service-mode/end") && "POST".equals(method)) {
            String reason;
            try {
                reason = endReason(body);
            } catch (IllegalArgumentException invalid) {
                sendFailure(out, 400, errorText(invalid, "service_mode.invalid_request"));
                return true;
            }
            try {
                JSONObject response = ServiceModeManager.endServiceMode(reason);
                HttpResponse.sendJsonNoCors(
                        out, response.optBoolean("success", false) ? 200 : 503,
                        response.toString());
            } catch (Throwable error) {
                sendFailure(out, 503, errorText(error, "service_mode.end_failed"));
            }
            return true;
        }

        if (cleanPath.startsWith("/api/service-mode/")) {
            HttpResponse.sendJsonNoCors(out, 404, new JSONObject()
                    .put("success", false)
                    .put("error", Messages.get("service_mode.unknown_route"))
                    .toString());
            return true;
        }
        return false;
    }

    /** The JSON object a request carries; an empty body is {}. Anything else is an invalid request. */
    private static JSONObject requestObject(String body) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) return new JSONObject();
        try {
            Object parsed = new org.json.JSONTokener(text).nextValue();
            if (parsed instanceof JSONObject) return (JSONObject) parsed;
        } catch (Exception malformed) {
            // Refused below.
        }
        throw new IllegalArgumentException(Messages.get("service_mode.invalid_request"));
    }

    private static boolean isStartKey(String key) {
        for (String known : START_KEYS) {
            if (known.equals(key)) return true;
        }
        return false;
    }

    /** [key]'s list, or null when it is absent; any other value is an invalid request. */
    private static JSONArray optionalArray(JSONObject request, String key) {
        if (!request.has(key)) return null;
        Object value = request.opt(key);
        if (value instanceof JSONArray) return (JSONArray) value;
        throw new IllegalArgumentException(Messages.get("service_mode.invalid_request"));
    }

    /**
     * {hidden, keep} as the request gives them, or null when it gives neither (a visit without Hide OverDrive, as
     * before). Each is checked here, before anything starts: booleans only, and keep's options only.
     */
    private static JSONObject startOptions(JSONObject request) throws JSONException {
        if (!request.has("hidden") && !request.has("keep")) return null;
        JSONObject options = new JSONObject();
        if (request.has("hidden")) {
            Object hidden = request.opt("hidden");
            if (!(hidden instanceof Boolean)) {
                throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", "hidden"));
            }
            options.put("hidden", hidden);
        }
        if (request.has("keep")) {
            Object keep = request.opt("keep");
            if (!(keep instanceof JSONObject)) {
                throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", "keep"));
            }
            JSONObject given = (JSONObject) keep;
            for (Iterator<String> keys = given.keys(); keys.hasNext(); ) {
                String key = keys.next();
                boolean known = com.overdrive.app.config.ServiceVisit.KEEP_DASHCAM.equals(key)
                        || com.overdrive.app.config.ServiceVisit.KEEP_CABIN_AUDIO.equals(key)
                        || com.overdrive.app.config.ServiceVisit.KEEP_ALERTS.equals(key);
                if (!known || !(given.opt(key) instanceof Boolean)) {
                    throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", "keep." + key));
                }
            }
            options.put("keep", given);
        }
        return options;
    }

    /** How the phone ended the visit: {reason: phone|combo}, phone when it says nothing. */
    private static String endReason(String body) {
        JSONObject request = requestObject(body);
        for (Iterator<String> keys = request.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!"reason".equals(key)) {
                throw new IllegalArgumentException(Messages.get("service_mode.invalid_option", key));
            }
        }
        if (!request.has("reason")) return ServiceModeManager.END_PHONE;
        Object reason = request.opt("reason");
        if (ServiceModeManager.END_PHONE.equals(reason) || ServiceModeManager.END_COMBO.equals(reason)) {
            return (String) reason;
        }
        throw new IllegalArgumentException(
                Messages.get("service_mode.invalid_end_reason", String.valueOf(reason)));
    }

    /** Who has HOME now: a package, or JSON null when nobody or it can't be read. */
    private static Object homeNow() {
        try {
            String pkg = home.get();
            return pkg == null || pkg.isEmpty() ? JSONObject.NULL : pkg;
        } catch (Throwable unknown) {
            return JSONObject.NULL;
        }
    }

    /** The default HOME activity's package for the user Service Mode works on, or null (Android would ask). */
    private static String currentHome() {
        android.content.Context context = com.overdrive.app.util.ShellUser.context(
                com.overdrive.app.daemon.CameraDaemon.getAppContext(),
                com.overdrive.app.util.ShellUser.targetUserId());
        if (context == null) return null;
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME);
        android.content.pm.ResolveInfo resolved = context.getPackageManager()
                .resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
        if (resolved == null || resolved.activityInfo == null) return null;
        // The chooser ("android") means there is no default home.
        String pkg = resolved.activityInfo.packageName;
        return "android".equals(pkg) ? null : pkg;
    }

    private static void sendFailure(OutputStream out, int status, String error) throws Exception {
        HttpResponse.sendJsonNoCors(out, status, new JSONObject()
                .put("success", false)
                .put("error", error)
                .toString());
    }

    /** Tests: who has HOME; null asks the head unit again. */
    static void homeForTest(Supplier<String> test) {
        home = test == null ? ServiceModeApiHandler::currentHome : test;
    }

    /** The user-facing text for a failed request, in the app language when it is ours. */
    private static String errorText(Throwable error, String fallbackKey) {
        if (error instanceof ServiceModeManager.LocalizedFailure) {
            return ((ServiceModeManager.LocalizedFailure) error).localized;
        }
        return error.getMessage() == null ? Messages.get(fallbackKey) : error.getMessage();
    }
}
