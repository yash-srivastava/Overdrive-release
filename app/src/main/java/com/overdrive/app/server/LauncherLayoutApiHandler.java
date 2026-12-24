package com.overdrive.app.server;

import org.json.JSONObject;
import java.io.OutputStream;

/** Remote launcher layout editor API (#2595). Authenticated by HttpServer before dispatch. */
public final class LauncherLayoutApiHandler {
    private LauncherLayoutApiHandler() {}

    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        String clean = path.split("\\?", 2)[0];
        try {
            if (clean.equals("/api/launcher/layout") && method.equals("GET")) {
                HttpResponse.sendJson(out, new JSONObject().put("success", true)
                        .put("layout", LauncherLayoutStore.current()).toString());
            } else if (clean.equals("/api/launcher/layout") && method.equals("PUT")) {
                if (body == null || body.length() > 65_536) throw new IllegalArgumentException("too_large");
                JSONObject req = new JSONObject(body);
                JSONObject layout = LauncherLayoutStore.apply(req.getJSONObject("layout"),
                        req.optLong("expectedRevision", -1));
                HttpResponse.sendJson(out, new JSONObject().put("success", true).put("layout", layout).toString());
            } else if (clean.equals("/api/launcher/layout/rollback") && method.equals("POST")) {
                HttpResponse.sendJson(out, new JSONObject().put("success", true)
                        .put("layout", LauncherLayoutStore.rollback()).toString());
            } else {
                return false;
            }
        } catch (IllegalStateException e) {
            HttpResponse.sendJson(out, new JSONObject().put("success", false)
                    .put("reason", e.getMessage()).toString());
        } catch (Exception e) {
            HttpResponse.sendJsonError(out, e.getMessage() == null ? "invalid_layout" : e.getMessage());
        }
        return true;
    }
}
