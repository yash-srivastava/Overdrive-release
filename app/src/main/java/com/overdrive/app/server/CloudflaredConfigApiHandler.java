package com.overdrive.app.server;

import com.overdrive.app.config.CloudflaredPaidConfig;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.OutputStream;

/**
 * Cloudflared tunnel settings from the web UI (#1670), so a long connector token can be pasted
 * from a phone or computer instead of typed on the car's keyboard.
 *
 * <ul>
 *   <li>{@code GET  /api/daemons/cloudflared/config} → {@code {success, isPaid, hasToken}}.
 *       The token itself is never returned.</li>
 *   <li>{@code POST /api/daemons/cloudflared/config} with {@code {isPaid, token?, clearToken?}}.
 *       A missing {@code token} keeps the stored one (the form is write-only). It goes through
 *       {@link CloudflaredPaidConfig#save}, the same validation and encryption as the in-car
 *       dialog, and applies the next time Cloudflared starts.</li>
 * </ul>
 *
 * <p>Behind {@link AuthMiddleware} like every {@code /api/} route (session JWT). Changing where
 * the dashboard is exposed is a sensitive setting, so a save also asks for the Face ID /
 * fingerprint step-up whenever that lock is on. Neither the token nor the request body is logged.
 */
final class CloudflaredConfigApiHandler {

    static final String PATH = "/api/daemons/cloudflared/config";

    private static final DaemonLogger logger = DaemonLogger.getInstance("CloudflaredConfigApi");

    private CloudflaredConfigApiHandler() {}

    static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        String clean = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        if (!PATH.equals(clean)) return false;
        if ("GET".equals(method)) {
            HttpResponse.sendJson(out, state(true).toString());
            return true;
        }
        if (!"POST".equals(method)) {
            HttpResponse.sendJsonNoCors(out, 405, "{\"success\":false,\"error\":\"method not allowed\"}");
            return true;
        }
        JSONObject req;
        try {
            req = new JSONObject(body == null ? "" : body);
        } catch (Exception e) {
            HttpResponse.sendJsonError(out, Messages.get("errors.cloudflared_invalid_request"));
            return true;
        }
        if (!(req.opt("isPaid") instanceof Boolean)) {
            HttpResponse.sendJsonError(out, Messages.get("errors.cloudflared_is_paid_required"));
            return true;
        }
        boolean paid = req.getBoolean("isPaid");
        String token;
        if (req.optBoolean("clearToken", false)) {
            token = "";
        } else if (req.has("token") && !req.isNull("token")) {
            Object t = req.opt("token");
            if (!(t instanceof String)) {
                HttpResponse.sendJsonError(out, Messages.get("errors.cloudflared_token_invalid"));
                return true;
            }
            token = (String) t;
        } else {
            token = null; // keep the stored token
        }

        if (!StepUpGate.requireWhenEnabled("tunnel", "Change the Cloudflared tunnel", out)) return true;

        CloudflaredPaidConfig.SaveResult result = CloudflaredPaidConfig.save(paid, token);
        logger.info("Cloudflared settings from the web: paid=" + paid + " token="
                + (token == null ? "kept" : token.isEmpty() ? "cleared" : "replaced") + " -> " + result);
        switch (result) {
            case SAVED:
                JSONObject ok = state(true);
                ok.put("appliesOnRestart", true);
                ok.put("message", Messages.get("messages.cloudflared_saved_web"));
                HttpResponse.sendJson(out, ok.toString());
                break;
            case TOKEN_REQUIRED:
                HttpResponse.sendJsonError(out, Messages.get("errors.cloudflared_token_required"));
                break;
            case TOKEN_INVALID:
                HttpResponse.sendJsonError(out, Messages.get("errors.cloudflared_token_invalid"));
                break;
            default:
                HttpResponse.sendJsonError(out, Messages.get("errors.cloudflared_save_failed"));
                break;
        }
        return true;
    }

    /** {@code {success, isPaid, hasToken}}: whether a token is stored, never the token. */
    static JSONObject state(boolean success) throws Exception {
        JSONObject o = new JSONObject();
        o.put("success", success);
        o.put("isPaid", CloudflaredPaidConfig.isPaidVersion());
        o.put("hasToken", !CloudflaredPaidConfig.getToken().isEmpty());
        return o;
    }
}
