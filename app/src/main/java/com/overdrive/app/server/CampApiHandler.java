package com.overdrive.app.server;

import com.overdrive.app.byd.CampMode;
import com.overdrive.app.byd.CampModePolicy;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;

/**
 * Camp mode endpoints, beside {@code /api/vehicle/v2l}.
 *
 * <pre>
 *   GET  /api/vehicle/camp   V2L status (state, adapter, time left, battery), the Park state for
 *                            the car on sources, and camp mode
 *   POST /api/vehicle/camp   any subset of enabled, lightsOff, interiorOff, welcomeOff, screenOff,
 *                            keepV2lOn, climateOff (booleans), source (v2l, socket or both) and
 *                            minSocPercent (10 to 90); saves, runs one camp pass, answers like the
 *                            GET. Never starts or stops V2L itself: the card, switching camp mode
 *                            on with the V2L source and the adapter in, starts V2L with its own
 *                            POST /api/vehicle/v2l, and its text says so.
 * </pre>
 *
 * The POST asks for the step up lock like the other settings saves. Switching camp mode off
 * counts as the owner stopping V2L, so camp mode never starts it again on its own afterwards. A
 * car on source switched on while the car is off switches itself straight back off, and the
 * answer says so in {@code camp.note}.
 */
final class CampApiHandler {

    private static final DaemonLogger logger = DaemonLogger.getInstance("CampApi");

    static final String PATH = "/api/vehicle/camp";

    private CampApiHandler() {}

    /** GET /api/vehicle/camp: reads only. */
    static void handleGet(OutputStream out) throws Exception {
        HttpResponse.sendJson(out, CampMode.statusJson().toString());
    }

    /** POST /api/vehicle/camp: validate, save, run one pass, answer with the new status. */
    static void handlePost(String body, OutputStream out) throws Exception {
        JSONObject json;
        try {
            json = new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body);
        } catch (JSONException malformed) {
            sendBadRequest(out, "body must be a JSON object");
            return;
        }
        CampModePolicy.Patch patch = CampModePolicy.Settings.patchFrom(json);
        if (patch.error != null) {
            logger.warn("camp settings refused: " + patch.error);
            sendBadRequest(out, patch.error);
            return;
        }
        if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_settings"), out)) {
            return;
        }
        CampModePolicy.Settings before = CampMode.settings();
        if (patch.vehicle.length() > 0
                && !com.overdrive.app.config.UnifiedConfigManager.updateSection(
                        "vehicle", patch.vehicle)) {
            JSONObject failed = new JSONObject()
                    .put("success", false)
                    .put("error", "Could not save camp mode settings");
            HttpResponse.sendJson(out, 500, failed.toString());
            return;
        }
        CampModePolicy.Settings after = CampMode.settings();
        logger.info("camp settings saved: " + patch.vehicle);
        if (before.enabled && !after.enabled) CampMode.noteUserStop();
        boolean bothSwitchedOn = after.enabled
                && after.source == CampModePolicy.Source.BOTH
                && (!before.enabled || before.source != CampModePolicy.Source.BOTH);
        if (bothSwitchedOn) CampMode.clearUserStop();
        CampMode.runPassNow();
        HttpResponse.sendJson(out, CampMode.statusJson().toString());
    }

    /** A 400 with a plain message. */
    private static void sendBadRequest(OutputStream out, String error) throws Exception {
        JSONObject response = new JSONObject()
                .put("success", false)
                .put("error", error);
        HttpResponse.sendJson(out, 400, response.toString());
    }
}
