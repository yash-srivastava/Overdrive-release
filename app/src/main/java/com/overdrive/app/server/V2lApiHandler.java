package com.overdrive.app.server;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.V2lCommand;
import com.overdrive.app.byd.V2lControl;
import com.overdrive.app.byd.V2lControlPolicy;
import com.overdrive.app.byd.VehicleActuatorBridge;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;

/**
 * {@code GET /api/vehicle/v2l}: V2L state, adapter and time left.
 * {@code POST /api/vehicle/v2l} with {@code {"action":"start"}} or {@code {"action":"stop"}}:
 * parked only, a start needs the V2L adapter plugged in, step up gated; the reply carries the
 * state read back two seconds later.
 */
final class V2lApiHandler {

    static final String PATH = "/api/vehicle/v2l";
    private static final long READBACK_DELAY_MS = 2_000L;
    private static final DaemonLogger logger = DaemonLogger.getInstance("V2lApi");

    private V2lApiHandler() {}

    static void handleStatus(OutputStream out) throws Exception {
        HttpResponse.sendJson(out, read().put("success", true).toString());
    }

    static void handleAction(String body, OutputStream out) throws Exception {
        JSONObject json;
        try {
            json = new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body);
        } catch (JSONException malformed) {
            json = null;
        }
        Boolean start = V2lControlPolicy.parseStart(json);
        if (start == null) {
            HttpResponse.sendJson(out, 400, new JSONObject().put("success", false)
                    .put("error", "body must be {\"action\":\"start\"} or {\"action\":\"stop\"}")
                    .toString());
            return;
        }
        if (!StepUpGate.requireBundle("v2l", Messages.get("stepup.switch_v2l"), out)) return;

        JSONObject before = read();
        String blockReason = DrivingSafetyGuard.getActionBlockReason(V2lControlPolicy.GUARD_KEY);
        int gun = before.opt("gunState") instanceof Number
                ? before.optInt("gunState") : V2lControlPolicy.UNKNOWN;
        String refusal = V2lControlPolicy.refusal(start, blockReason, gun);
        if (refusal != null) {
            String message = Messages.get(!V2lControlPolicy.REFUSED_NOT_PARKED.equals(refusal)
                    ? "vehicle_control.v2l_no_adapter"
                    : DrivingSafetyGuard.isUnconfirmedReason(blockReason)
                            ? "vehicle_control.blocked_unconfirmed"
                            : "vehicle_control.blocked_driving");
            logger.warn("V2L " + (start ? "start" : "stop") + " refused: " + refusal
                    + " blockReason=" + blockReason + " gun=" + gun);
            HttpResponse.sendJson(out, 409, new JSONObject().put("success", false)
                    .put("outcome", refusal).put("error", message).put("message", message)
                    .put("v2l", before).toString());
            return;
        }

        CommandResult routed = VehicleCommandRouter.getInstance().execute(new V2lCommand(start));
        logger.info("V2L " + (start ? "start" : "stop") + ": " + routed.outcome
                + " path=" + routed.pathString());
        JSONObject response = VehicleControlApiHandler.routedResponse(
                routed, start ? "v2l-start" : "v2l-stop");
        Thread.sleep(READBACK_DELAY_MS);
        HttpResponse.sendJson(out, response.put("v2l", read()).toString());
    }

    /** On DiLink 5 the charging device only answers in the app process, so ask it there. */
    private static JSONObject read() throws JSONException {
        android.content.Context context = BydDataCollector.getInstance().getRuntimeContext();
        if (DiLink5Platform.isSelected()
                && !"com.overdrive.app".equals(android.app.Application.getProcessName())) {
            JSONObject bridged = VehicleActuatorBridge.readDiLink5V2l(context);
            return bridged.has("state") ? bridged
                    : new JSONObject().put("supported", false).put("state", "unknown");
        }
        return V2lControl.status(context);
    }
}
