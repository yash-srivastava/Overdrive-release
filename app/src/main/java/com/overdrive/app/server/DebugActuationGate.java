package com.overdrive.app.server;

import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.OutputStream;
import java.util.function.Supplier;

/** Debug routes that write to the car: the step-up lock's car-only rule, then confirmed parked. */
final class DebugActuationGate {

    private static final DaemonLogger logger = DaemonLogger.getInstance("DebugActuationGate");

    /** Test seam: the live movement block reason, null when confirmed parked. */
    static volatile Supplier<String> movementBlockReason = DrivingSafetyGuard::getMovementBlockReason;

    /**
     * Debug routes take their parameters in the query. Writes need POST or a bearer token
     * (HttpServer.isNavigableWrite), so both methods are served; nothing else is.
     */
    static boolean allowsMethod(String method) {
        return "GET".equals(method) || "POST".equals(method);
    }
    private DebugActuationGate() {}

    /** true = proceed. false = a 403 (car only) or 409 (not confirmed parked) reply was written. */
    static boolean allow(OutputStream out) throws Exception {
        if (!StepUpGate.carOnly(out)) return false;
        String reason = movementBlockReason.get();
        if (reason == null) return true;
        HttpServer.CallerFacts caller = HttpServer.callerFacts();
        logger.warn("Debug write refused: " + reason + " path=" + (caller != null ? caller.path : null));
        String message = Messages.get(DrivingSafetyGuard.isUnconfirmedReason(reason)
                ? "vehicle_control.blocked_unconfirmed" : "vehicle_control.blocked_driving");
        HttpResponse.sendJson(out, 409, new JSONObject().put("success", false)
                .put("outcome", "blocked_driving").put("error", message).put("message", message)
                .toString());
        return false;
    }
}
