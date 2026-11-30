package com.overdrive.app.server;

import com.overdrive.app.launcher.AppLauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;

/** JWT-only HTTP API for the Android Settings and WebUI Service Mode page. */
public final class ServiceModeApiHandler {
    private ServiceModeApiHandler() {}

    public static boolean handle(
            String method, String path, String body, OutputStream out) throws Exception {
        String cleanPath = path.contains("?")
                ? path.substring(0, path.indexOf("?")) : path;

        if (cleanPath.equals("/api/service-mode/status") && "GET".equals(method)) {
            HttpResponse.sendJsonNoCors(out, ServiceModeManager.getStatus().toString());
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
                JSONObject request = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
                String endDate = request.optString("endDate", "");
                JSONArray packages = request.optJSONArray("hiddenPackages");
                JSONArray features = request.optJSONArray("disabledFeatures");
                JSONObject response = ServiceModeManager.startServiceMode(
                        endDate, packages, features);
                HttpResponse.sendJsonNoCors(
                        out, response.optBoolean("success", false) ? 200 : 400,
                        response.toString());
            } catch (IllegalArgumentException invalid) {
                HttpResponse.sendJsonNoCors(out, 400, new JSONObject()
                        .put("success", false)
                        .put("error", errorText(invalid, "service_mode.invalid_request"))
                        .toString());
            } catch (Throwable error) {
                HttpResponse.sendJsonNoCors(out, 503, new JSONObject()
                        .put("success", false)
                        .put("error", errorText(error, "service_mode.start_failed"))
                        .toString());
            }
            return true;
        }

        if (cleanPath.equals("/api/service-mode/end") && "POST".equals(method)) {
            try {
                JSONObject response = ServiceModeManager.endServiceMode();
                HttpResponse.sendJsonNoCors(
                        out, response.optBoolean("success", false) ? 200 : 503,
                        response.toString());
            } catch (Throwable error) {
                HttpResponse.sendJsonNoCors(out, 503, new JSONObject()
                        .put("success", false)
                        .put("error", errorText(error, "service_mode.end_failed"))
                        .toString());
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

    /** The user-facing text for a failed request, in the app language when it is ours. */
    private static String errorText(Throwable error, String fallbackKey) {
        if (error instanceof ServiceModeManager.LocalizedFailure) {
            return ((ServiceModeManager.LocalizedFailure) error).localized;
        }
        return error.getMessage() == null ? Messages.get(fallbackKey) : error.getMessage();
    }
}
