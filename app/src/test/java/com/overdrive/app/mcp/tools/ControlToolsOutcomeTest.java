package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.mqtt.MqttCommandRouter;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

/** How router outcomes, route replies and readbacks become what the agent reads. */
public class ControlToolsOutcomeTest {

    private static final int UNKNOWN = ControlLogic.UNKNOWN;

    @Test
    public void routerOutcomesMapToTheContractCodes() throws Exception {
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.outcomeError(Outcome.BLOCKED_DRIVING, "none", true));
        assertCode(McpErrors.BUSY, ControlLogic.outcomeError(Outcome.RATE_LIMITED, "cloud", false));
        assertEquals(30, details(ControlLogic.outcomeError(Outcome.RATE_LIMITED, "cloud", false))
                .getInt("retryAfterSec"));
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.outcomeError(Outcome.AUTH_REQUIRED, "none", false));
        assertCode(McpErrors.NOT_SUPPORTED, ControlLogic.outcomeError(Outcome.AUTH_REQUIRED, "none", true));
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.outcomeError(Outcome.VEHICLE_UNREACHABLE, "cloud", false));
        assertCode(McpErrors.NOT_SUPPORTED, ControlLogic.outcomeError(Outcome.NOT_SUPPORTED, "none", true));
        assertCode(McpErrors.FAILED, ControlLogic.outcomeError(Outcome.FAILED, "local", true));
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.outcomeError(Outcome.FAILED, "local", false));
        assertCode(McpErrors.FAILED, ControlLogic.outcomeError(Outcome.FAILED, "local-then-cloud", false));
        assertCode(McpErrors.FAILED, ControlLogic.outcomeError(Outcome.REJECTED, "local", true));
        McpToolResult unknown = ControlLogic.outcomeError(Outcome.UNKNOWN, "local-then-cloud", false);
        assertCode(McpErrors.FAILED, unknown);
        assertTrue(details(unknown).getBoolean("mayHaveApplied"));
        assertCode(McpErrors.INTERNAL, ControlLogic.outcomeError(null, "none", true));
        for (Outcome o : Outcome.values()) {
            if (o == Outcome.SUCCESS) continue;
            String message = message(ControlLogic.outcomeError(o, "local", true));
            assertFalse(o + " must say something", message.isEmpty());
        }
    }

    @Test
    public void refusalsBeforeSendingMapToPlainErrors() throws Exception {
        assertCode(McpErrors.NOT_SUPPORTED, ControlLogic.refusedError(MqttCommandRouter.REFUSED_CHARGE_CAP_UNVERIFIED));
        assertCode(McpErrors.INVALID_ARGUMENT, ControlLogic.refusedError(MqttCommandRouter.REFUSED_INVALID));
        assertCode(McpErrors.INTERNAL, ControlLogic.refusedError(MqttCommandRouter.REFUSED_SENSITIVE));
        assertCode(McpErrors.INTERNAL, ControlLogic.refusedError(MqttCommandRouter.REFUSED_UNKNOWN));
    }

    @Test
    public void handlerRepliesParseIntoStatusAndJson() throws Exception {
        ControlLogic.RouteReply ok = ControlLogic.parseHttp(http(200, "{\"success\":true,\"outcome\":\"success\"}"));
        assertEquals(200, ok.status);
        assertTrue(ok.json.getBoolean("success"));
        ControlLogic.RouteReply ask = ControlLogic.parseHttp(http(428, "{\"error\":\"step_up_required\"}"));
        assertEquals(428, ask.status);
        ControlLogic.RouteReply text = ControlLogic.parseHttp(
                "HTTP/1.1 404 Not found\r\nContent-Type: text/plain\r\n\r\nNot found".getBytes(StandardCharsets.UTF_8));
        assertEquals(404, text.status);
        assertNull(text.json);
        assertNull(ControlLogic.parseHttp("garbage".getBytes(StandardCharsets.UTF_8)));
        assertNull(ControlLogic.parseHttp(null));
    }

    @Test
    public void routeRefusalsMapTheLockAndHttpErrors() throws Exception {
        McpToolResult ask = ControlLogic.routeRefusal(reply(428, new JSONObject().put("error", "step_up_required")),
                "turning Sentry off");
        assertCode(McpErrors.STEPUP_REQUIRED, ask);
        assertTrue(message(ask).contains("covers turning Sentry off"));
        assertCode(McpErrors.STEPUP_REQUIRED, ControlLogic.routeRefusal(
                reply(403, new JSONObject().put("error", "step_up_needs_secure_link")), "x"));
        assertCode(McpErrors.FAILED, ControlLogic.routeRefusal(
                reply(403, new JSONObject().put("error", "This route is not open to agents")), "x"));
        assertCode(McpErrors.NOT_FOUND, ControlLogic.routeRefusal(reply(404, null), "x"));
        McpToolResult visit = ControlLogic.routeRefusal(reply(423, new JSONObject()), "x");
        assertCode(McpErrors.CONTROL_DISABLED, visit);
        assertTrue(message(visit).contains("paused during a service visit"));
        assertCode(McpErrors.FAILED, ControlLogic.routeRefusal(reply(500, new JSONObject()), "x"));
        assertCode(McpErrors.FAILED, ControlLogic.routeRefusal(reply(200, null), "x"));
        assertNull(ControlLogic.routeRefusal(reply(200, new JSONObject().put("success", false)), "x"));
    }

    @Test
    public void lockReportsTheCarsOwnReadback() throws Exception {
        McpToolResult confirmed = ControlLogic.lockResult(lockReply("success", "local"), ControlLogic.DOOR_LOCKED);
        assertFalse(confirmed.isError());
        assertTrue(ok(confirmed).getBoolean("locked"));
        assertTrue(ok(confirmed).getBoolean("verified"));
        assertEquals("locked", confirmed.auditSummary());

        McpToolResult unconfirmedButLocked = ControlLogic.lockResult(lockReply("unconfirmed", "local"),
                ControlLogic.DOOR_LOCKED);
        assertTrue(ok(unconfirmedButLocked).getBoolean("verified"));

        McpToolResult unconfirmed = ControlLogic.lockResult(lockReply("unconfirmed", "local"),
                ControlLogic.DOOR_UNLOCKED);
        assertFalse("sent but not confirmed is not a failure", unconfirmed.isError());
        assertFalse(ok(unconfirmed).getBoolean("verified"));
        assertFalse(ok(unconfirmed).getBoolean("locked"));
        assertEquals("lock sent (not confirmed)", unconfirmed.auditSummary());

        McpToolResult cloud = ControlLogic.lockResult(lockReply("cloud_acknowledged", "local-then-cloud"), 0);
        assertFalse(cloud.isError());
        assertFalse(ok(cloud).getBoolean("verified"));
        assertFalse("an unknown reading isn't reported as unlocked", ok(cloud).has("locked"));

        assertFalse(ControlLogic.lockResult(lockReply("failed", "local"), ControlLogic.DOOR_LOCKED).isError());
        assertCode(McpErrors.FAILED, ControlLogic.lockResult(lockReply("failed", "local"), ControlLogic.DOOR_UNLOCKED));
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.lockResult(lockReply("blocked_driving", "none"), 0));
        McpToolResult busy = ControlLogic.lockResult(lockReply("rate_limited", "cloud"), 0);
        assertCode(McpErrors.BUSY, busy);
        assertTrue(details(busy).has("retryAfterSec"));
        assertCode(McpErrors.INTERNAL, ControlLogic.lockResult(null, 0));
        assertCode(McpErrors.FAILED, ControlLogic.lockResult(reply(500, new JSONObject()), 0));
    }

    @Test
    public void sentryReportsArmedOnlyWhenTheSentryStateSaysSo() throws Exception {
        ControlLogic.RouteReply saved = reply(200, new JSONObject().put("success", true).put("deferred", false));
        McpToolResult armed = ControlLogic.sentryResult(true, saved,
                new JSONObject().put("enabled", true).put("armed", true).put("state", "armed"));
        assertFalse(armed.isError());
        assertTrue(ok(armed).getBoolean("armedNow"));
        assertEquals("Sentry is on and armed.", message(armed));
        assertEquals("Sentry on", armed.auditSummary());

        McpToolResult safeZone = ControlLogic.sentryResult(true, saved, new JSONObject().put("enabled", true)
                .put("armed", false).put("state", "safe_zone")
                .put("notArmedReason", "The car is in a safe zone, where Sentry stays off."));
        assertFalse("not deferred is no proof of arming", ok(safeZone).getBoolean("armedNow"));
        assertTrue(ok(safeZone).getBoolean("sentryOn"));
        assertTrue(ok(safeZone).getBoolean("verified"));
        assertEquals("safe_zone", ok(safeZone).getString("state"));
        assertEquals("Sentry is on but not armed: The car is in a safe zone, where Sentry stays off.",
                message(safeZone));

        McpToolResult noReason = ControlLogic.sentryResult(true, saved,
                new JSONObject().put("enabled", true).put("armed", false).put("state", "arming"));
        assertEquals("Sentry is on but not armed.", message(noReason));

        McpToolResult off = ControlLogic.sentryResult(false, saved,
                new JSONObject().put("enabled", false).put("armed", false).put("state", "off"));
        assertFalse(off.isError());
        assertEquals("Sentry is off.", message(off));
        assertEquals("Sentry off", off.auditSummary());

        assertCode(McpErrors.FAILED, ControlLogic.sentryResult(false, saved,
                new JSONObject().put("enabled", true).put("armed", true).put("state", "armed")));
        McpToolResult unread = ControlLogic.sentryResult(true, saved, null);
        assertFalse(unread.isError());
        assertFalse(ok(unread).getBoolean("verified"));
        assertFalse(ok(unread).has("armedNow"));
        assertCode(McpErrors.FAILED, ControlLogic.sentryResult(true,
                reply(200, new JSONObject().put("success", false).put("error", "persist failed")), null));
        assertCode(McpErrors.STEPUP_REQUIRED, ControlLogic.sentryResult(false,
                reply(428, new JSONObject().put("error", "step_up_required")), null));
        assertCode(McpErrors.INTERNAL, ControlLogic.sentryResult(true, null, null));
    }

    @Test
    public void onlyTheStartingSentryStatesAreWaitedFor() throws Exception {
        assertTrue(ControlLogic.sentryStarting(new JSONObject().put("state", "arming")));
        assertTrue(ControlLogic.sentryStarting(new JSONObject().put("state", "camera_not_running")));
        for (String settled : new String[] {"armed", "waiting_for_lock", "car_on", "safe_zone", "low_battery",
                "outside_schedule", "off"}) {
            assertFalse(settled, ControlLogic.sentryStarting(new JSONObject().put("state", settled)));
        }
        assertFalse(ControlLogic.sentryStarting(null));
    }

    @Test
    public void remoteStartReportsThePathAndWhatWasNotApplied() throws Exception {
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(true, 21, 3, false, UNKNOWN, false);
        JSONObject viaCloud = new JSONObject().put("success", true).put("path", "cloud").put("outcome", "success")
                .put("optionalResults", new JSONArray()
                        .put(new JSONObject().put("setting", "automatic shutoff").put("success", true))
                        .put(new JSONObject().put("setting", "fan speed").put("success", false)));
        McpToolResult started = ControlLogic.remoteStartResult(plan, reply(200, viaCloud), UNKNOWN);
        assertFalse(started.isError());
        JSONObject out = ok(started);
        assertTrue(out.getBoolean("remote"));
        assertEquals(21, out.getInt("temperatureC"));
        assertEquals(20, out.getInt("runsMinutes"));
        assertFalse(out.getBoolean("verified"));
        assertEquals("fan speed", out.getJSONArray("notApplied").getString(0));
        assertTrue(message(started).contains("BYD's cloud"));
        assertEquals("remote climate start, 21 °C, fan 3, 20 min", started.auditSummary());

        JSONObject local = new JSONObject().put("success", true).put("path", "local");
        assertTrue(ok(ControlLogic.remoteStartResult(plan, reply(200, local), 1)).getBoolean("verified"));

        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.remoteStartResult(plan,
                reply(200, new JSONObject().put("success", false).put("outcome", "auth_required")), UNKNOWN));
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.remoteStartResult(plan,
                reply(200, new JSONObject().put("success", false).put("outcome", "not_supported")), UNKNOWN));
        assertCode(McpErrors.CAR_ASLEEP, ControlLogic.remoteStartResult(plan,
                reply(200, new JSONObject().put("success", false).put("outcome", "vehicle_unreachable")), UNKNOWN));
        assertCode(McpErrors.BUSY, ControlLogic.remoteStartResult(plan,
                reply(200, new JSONObject().put("success", false).put("outcome", "rate_limited")), UNKNOWN));
        McpToolResult maybe = ControlLogic.remoteStartResult(plan,
                reply(200, new JSONObject().put("success", false).put("outcome", "unknown")), UNKNOWN);
        assertCode(McpErrors.FAILED, maybe);
        assertTrue(details(maybe).getBoolean("mayHaveApplied"));
        assertCode(McpErrors.FAILED, ControlLogic.remoteStartResult(plan,
                reply(200, new JSONObject().put("success", false).put("error", "temp must be a whole number")),
                UNKNOWN));
        assertCode(McpErrors.STEPUP_REQUIRED, ControlLogic.remoteStartResult(plan,
                reply(403, new JSONObject().put("error", "step_up_needs_secure_link")), UNKNOWN));
        assertCode(McpErrors.INTERNAL, ControlLogic.remoteStartResult(plan, null, UNKNOWN));
    }

    @Test
    public void climateStepsReportReadbackOrWhatWasDoneBeforeAFailure() throws Exception {
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(true, 24, 3, true, 0, false);
        McpToolResult done = ControlLogic.climateStepsResult(plan, allOk(plan),
                new ControlLogic.ClimateReadback(1, 24, 24, 3), true);
        assertFalse(done.isError());
        assertTrue(ok(done).getBoolean("verified"));
        assertEquals(24, ok(done).getJSONObject("readback").getInt("driverC"));
        assertEquals("climate on, 24 °C, fan 3", done.auditSummary());

        McpToolResult unconfirmed = ControlLogic.climateStepsResult(plan, allOk(plan),
                ControlLogic.ClimateReadback.none(), true);
        assertFalse(unconfirmed.isError());
        assertFalse(ok(unconfirmed).getBoolean("verified"));

        ControlLogic.StepOutcome on = new ControlLogic.StepOutcome(plan.steps.get(0), null, Outcome.SUCCESS,
                "local", null);
        ControlLogic.StepOutcome temp = new ControlLogic.StepOutcome(plan.steps.get(1), null, Outcome.FAILED,
                "local", null);
        McpToolResult partial = ControlLogic.climateStepsResult(plan, Arrays.asList(on, temp),
                ControlLogic.ClimateReadback.none(), true);
        assertCode(McpErrors.FAILED, partial);
        assertTrue(message(partial), message(partial).startsWith("Done: climate on. Not done: temperature 24 °C."));
        assertEquals("climate on", details(partial).getJSONArray("applied").getString(0));

        ControlLogic.ClimatePlan off = ControlLogic.planClimate(false, null, null, true, 1, false);
        McpToolResult offDone = ControlLogic.climateStepsResult(off, allOk(off),
                new ControlLogic.ClimateReadback(0, UNKNOWN, UNKNOWN, UNKNOWN), true);
        assertTrue(ok(offDone).getBoolean("verified"));
        assertFalse(ok(offDone).getBoolean("on"));
        assertEquals("climate off", offDone.auditSummary());

        McpToolResult already = ControlLogic.climateAlready(
                ControlLogic.planClimate(false, null, null, true, 0, false));
        assertFalse(ok(already).getBoolean("changed"));
        assertTrue(ok(already).getBoolean("alreadyOff"));

        McpToolResult remoteFan = ControlLogic.climateAlready(
                ControlLogic.planClimate(true, null, 3, false, UNKNOWN, true));
        JSONObject running = ok(remoteFan);
        assertTrue(running.getBoolean("on"));
        assertEquals("remote_start", running.getString("mode"));
        assertTrue(running.getBoolean("alreadyOn"));
        assertTrue(running.getString("note").contains("fan level can't be changed during a remote start"));
        assertEquals("remote climate already running", remoteFan.auditSummary());
        assertFalse(ok(ControlLogic.climateAlready(
                ControlLogic.planClimate(true, null, null, false, UNKNOWN, true))).has("note"));
    }

    @Test
    public void chargeLimitReportsTheReadBackLimit() throws Exception {
        ControlLogic.Step set = new ControlLogic.Step(ControlLogic.KEY_CHARGE_LIMIT, null, "80", false);
        ControlLogic.StepOutcome okSet = new ControlLogic.StepOutcome(set, null, Outcome.SUCCESS, "local", "80");
        McpToolResult verified = ControlLogic.chargeLimitResult(80, okSet, null, 80, 1, true);
        assertTrue(ok(verified).getBoolean("verified"));
        assertTrue(ok(verified).getBoolean("limitOn"));
        assertEquals("charge limit 80 %", verified.auditSummary());

        McpToolResult mismatch = ControlLogic.chargeLimitResult(80, okSet, null, 85, 1, true);
        assertFalse(ok(mismatch).getBoolean("verified"));
        assertEquals(85, ok(mismatch).getInt("readPercent"));

        ControlLogic.StepOutcome onFailed = new ControlLogic.StepOutcome(
                new ControlLogic.Step(ControlLogic.KEY_CHARGE_LIMIT_ON, null, "on", false), null, Outcome.FAILED,
                "local", null);
        assertTrue(message(ControlLogic.chargeLimitResult(80, okSet, onFailed, 80, 0, true))
                .contains("didn't switch the limit on"));

        ControlLogic.StepOutcome refused = new ControlLogic.StepOutcome(set,
                MqttCommandRouter.REFUSED_CHARGE_CAP_UNVERIFIED, null, null, null);
        assertCode(McpErrors.NOT_SUPPORTED, ControlLogic.chargeLimitResult(80, refused, null, UNKNOWN, UNKNOWN, true));
    }

    @Test
    public void seatsAndWheelReportTheLevelSetAndTheReadback() throws Exception {
        ControlLogic.Step step = new ControlLogic.Step("seat_heat_driver", null, "high", false);
        ControlLogic.StepOutcome sent = new ControlLogic.StepOutcome(step, null, Outcome.SUCCESS, "local", "high");
        McpToolResult top = ControlLogic.seatResult(true, "driver", 3, sent, 2, true);
        JSONObject out = ok(top);
        assertEquals(2, out.getInt("level"));
        assertEquals(3, out.getInt("requestedLevel"));
        assertEquals("high", out.getString("setting"));
        assertTrue(out.getBoolean("verified"));
        assertTrue(message(top).contains("levels 2 and 3 both mean high"));
        assertFalse(message(top).contains("top setting"));
        assertEquals("driver seat heating high", top.auditSummary());

        McpToolResult unread = ControlLogic.seatResult(false, "passenger", 1, sent, UNKNOWN, true);
        assertFalse(ok(unread).getBoolean("verified"));
        assertFalse(ok(unread).has("requestedLevel"));
        assertEquals("passenger seat ventilation low", unread.auditSummary());

        ControlLogic.StepOutcome blocked = new ControlLogic.StepOutcome(step, null, Outcome.NOT_SUPPORTED,
                "none", null);
        assertCode(McpErrors.NOT_SUPPORTED, ControlLogic.seatResult(true, "driver", 2, blocked, UNKNOWN, true));

        ControlLogic.StepOutcome wheel = new ControlLogic.StepOutcome(
                new ControlLogic.Step(ControlLogic.KEY_STEERING_HEAT, null, "on", false), null, Outcome.SUCCESS,
                "local", "1");
        assertTrue(ok(ControlLogic.steeringResult(true, wheel, 2, true)).getBoolean("verified"));
        assertFalse(ok(ControlLogic.steeringResult(true, wheel, 1, true)).getBoolean("verified"));
        assertEquals("steering wheel heating on", ControlLogic.steeringResult(true, wheel, 2, true).auditSummary());
    }

    @Test
    public void pendingAndBusyTellTheAgentNotToResend() throws Exception {
        McpToolResult pending = ControlLogic.pending("Lock", "lock");
        assertFalse(pending.isError());
        assertTrue(ok(pending).getBoolean("pending"));
        assertFalse(ok(pending).getBoolean("verified"));
        assertTrue(message(pending).contains("don't send it again"));
        assertEquals("lock (still confirming)", pending.auditSummary());

        McpToolResult busy = ControlLogic.busy(12, "Another control command is still running on the car.");
        assertCode(McpErrors.BUSY, busy);
        assertEquals(12, details(busy).getInt("retryAfterSec"));
    }

    // ── helpers ──

    private static java.util.List<ControlLogic.StepOutcome> allOk(ControlLogic.ClimatePlan plan) {
        java.util.List<ControlLogic.StepOutcome> out = new java.util.ArrayList<>();
        for (ControlLogic.Step s : plan.steps) {
            out.add(new ControlLogic.StepOutcome(s, null, Outcome.SUCCESS, "local", null));
        }
        return out.isEmpty() ? Collections.<ControlLogic.StepOutcome>emptyList() : out;
    }

    private static ControlLogic.RouteReply lockReply(String outcome, String path) throws Exception {
        return reply(200, new JSONObject().put("success", "success".equals(outcome)).put("outcome", outcome)
                .put("path", path));
    }

    private static ControlLogic.RouteReply reply(int status, JSONObject json) {
        return new ControlLogic.RouteReply(status, json);
    }

    private static byte[] http(int status, String body) {
        return ("HTTP/1.1 " + status + " X\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
                + "\r\nConnection: close\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    private static void assertCode(String code, McpToolResult r) {
        assertNotNull(r);
        assertTrue("expected an error " + code, r.isError());
        assertEquals(code, r.errorCode());
    }

    private static JSONObject ok(McpToolResult r) throws Exception {
        assertFalse(r.isError() ? message(r) : "", r.isError());
        return r.structured();
    }

    private static String message(McpToolResult r) throws Exception {
        JSONObject s = r.structured();
        return s.has("error") ? s.getJSONObject("error").getString("message") : s.optString("message", "");
    }

    private static JSONObject details(McpToolResult r) throws Exception {
        return r.structured().getJSONObject("error").getJSONObject("details");
    }
}
