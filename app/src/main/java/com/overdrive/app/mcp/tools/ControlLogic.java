package com.overdrive.app.mcp.tools;

import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.mqtt.MqttCommandRouter;
import com.overdrive.app.server.AutomationApiHandler;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The control tools' decisions with no car or Android in them: argument rules, plans, the mapping
 * from catalog payloads and router outcomes, and the results the agent reads. JVM-testable.
 */
final class ControlLogic {

    private ControlLogic() {}

    /** A reading the car didn't give (same value as {@code BydVehicleData.UNAVAILABLE}). */
    static final int UNKNOWN = Integer.MIN_VALUE;

    static final String SEAT_DRIVER = "driver";
    static final String SEAT_PASSENGER = "passenger";
    static final Set<String> SEATS = set(SEAT_DRIVER, SEAT_PASSENGER);

    static final String KEY_CLIMATE = "climate";
    static final String KEY_CHARGE_LIMIT = "charge_cap_percent";
    static final String KEY_CHARGE_LIMIT_ON = "charge_cap_enabled";
    static final String KEY_STEERING_HEAT = "steering_heat";

    /** Every Home Assistant catalog entity the control tools may run. Nothing else is reachable. */
    static final Set<String> CATALOG_KEYS = set(KEY_CLIMATE, "seat_heat_driver", "seat_heat_passenger",
            "seat_vent_driver", "seat_vent_passenger", KEY_STEERING_HEAT, KEY_CHARGE_LIMIT,
            KEY_CHARGE_LIMIT_ON);

    /** The catalog's climate start always sets this; the remote start uses it when none is given. */
    static final int CLIMATE_DEFAULT_C = 22;
    static final int CLIMATE_MIN_C = 17;
    static final int CLIMATE_MAX_C = 32;
    /** The remote start (the iPhone Shortcut's climate-preset route) takes whole 17..31 °C. */
    static final int REMOTE_MIN_C = 17;
    static final int REMOTE_MAX_C = 31;
    static final int REMOTE_MINUTES = 20;
    static final int FAN_MIN = 1;
    static final int FAN_MAX = 7;
    static final int SEAT_LEVEL_MAX = 3;
    static final int CHARGE_MIN = 50;
    static final int CHARGE_MAX = 100;
    /** The catalog's charge-limit number advertises (and enforces) 5 % steps. */
    static final int CHARGE_STEP = 5;

    static final String PATH_LOCK = "/api/vehicle/lock";
    static final String PATH_REMOTE_CLIMATE = "/api/vehicle/climate-preset";
    static final String PATH_SENTRY_ON = "/api/surveillance/enable";
    static final String PATH_SENTRY_OFF = "/api/surveillance/disable";

    /** What the lock refusal names (McpCallContext's wording: "...covers {what}, and an agent..."). */
    static final String WHAT_REMOTE_START = "starting the climate remotely";
    static final String WHAT_CLIMATE_START =
            "starting the climate or changing its temperature (either can switch the car on)";
    static final String WHAT_SENTRY_OFF = "turning Sentry off";
    static final String WHAT_AUTOMATION = "running an automation";

    /** Router-free door states, as {@code BydDataCollector.DOOR_STATE_*}. */
    static final int DOOR_UNLOCKED = 1;
    static final int DOOR_LOCKED = 2;

    // ── Catalog steps ────────────────────────────────────────────────────

    /** One Home Assistant catalog command: entity key, sub-topic and payload. */
    static final class Step {
        final String key;
        final String sub;
        final String payload;
        /** The router may switch an off car on for it (a climate start or a setpoint), so POWER_ON gates it. */
        final boolean canPowerOn;

        Step(String key, String sub, String payload, boolean canPowerOn) {
            this.key = key;
            this.sub = sub;
            this.payload = payload;
            this.canPowerOn = canPowerOn;
        }

        @Override
        public String toString() {
            return key + (sub == null ? "" : "/" + sub) + "=" + payload;
        }
    }

    /** What one step did: a refusal before it was sent, or the router's outcome. */
    static final class StepOutcome {
        final Step step;
        /** {@link MqttCommandRouter}'s {@code REFUSED_*} when nothing was sent, else null. */
        final String refused;
        final VehicleCommandRouter.Outcome outcome;
        /** {@code local}, {@code cloud}, {@code local-then-cloud}, … or {@code none}. */
        final String path;
        /** The value Home Assistant would show after a success (a charge limit's verified readback). */
        final String echo;

        StepOutcome(Step step, String refused, VehicleCommandRouter.Outcome outcome, String path, String echo) {
            this.step = step;
            this.refused = refused;
            this.outcome = outcome;
            this.path = path == null ? "none" : path;
            this.echo = echo;
        }

        boolean ok() {
            return refused == null && outcome == VehicleCommandRouter.Outcome.SUCCESS;
        }
    }

    // ── set_climate ──────────────────────────────────────────────────────

    static final class ClimatePlan {
        static final int ALREADY = 0;
        static final int STEPS = 1;
        static final int REMOTE_START = 2;
        /** OverDrive's remote climate start is running and nothing asked would change it. */
        static final int REMOTE_RUNNING = 3;

        final int kind;
        final boolean on;
        final List<Step> steps;
        /** The temperature the result reports: the one asked for, 22 when a start sets it, else null. */
        final Integer tempC;
        final Integer fan;
        /** The lock gate's wording when POWER_ON covers this plan; null when no gate applies. */
        final String powerOnGate;
        /** A plan the car can't do with these arguments: an invalid_argument message. */
        final String invalid;

        ClimatePlan(int kind, boolean on, List<Step> steps, Integer tempC, Integer fan,
                    String powerOnGate, String invalid) {
            this.kind = kind;
            this.on = on;
            this.steps = steps;
            this.tempC = tempC;
            this.fan = fan;
            this.powerOnGate = powerOnGate;
            this.invalid = invalid;
        }

        static ClimatePlan invalid(String message) {
            return new ClimatePlan(ALREADY, false, Collections.<Step>emptyList(), null, null, null, message);
        }
    }

    /**
     * What set_climate does. Car on (or occupied): Home Assistant's climate entity, mode first (its start
     * sets 22 °C), then the setpoint, then the fan. Car off: the remote climate start. Switching off is
     * the catalog's mode=off in both states (the router keeps an occupied car off the cloud's CLOSEAIR).
     *
     * @param acPower 1 on, 0 off, {@link #UNKNOWN}
     */
    static ClimatePlan planClimate(boolean on, Integer tempC, Integer fan, boolean awake, int acPower,
                                   boolean remoteClimateActive) {
        if (!on) {
            if (tempC != null || fan != null) {
                return ClimatePlan.invalid("Leave out temperature_c and fan_level when switching the climate off.");
            }
            if (acPower == 0 && !remoteClimateActive) {
                return new ClimatePlan(ClimatePlan.ALREADY, false, Collections.<Step>emptyList(), null, null,
                        null, null);
            }
            return new ClimatePlan(ClimatePlan.STEPS, false,
                    Collections.singletonList(new Step(KEY_CLIMATE, "mode", "off", false)), null, null, null, null);
        }
        if (awake) {
            List<Step> steps = new ArrayList<>();
            boolean starts = acPower != 1;
            if (starts) steps.add(new Step(KEY_CLIMATE, "mode", "auto", true));
            if (tempC != null) steps.add(new Step(KEY_CLIMATE, "temperature", String.valueOf(tempC), true));
            if (fan != null) steps.add(new Step(KEY_CLIMATE, "fan_mode", String.valueOf(fan), false));
            Integer reported = tempC != null ? tempC : (starts ? Integer.valueOf(CLIMATE_DEFAULT_C) : null);
            if (steps.isEmpty()) {
                return new ClimatePlan(ClimatePlan.ALREADY, true, steps, null, null, null, null);
            }
            boolean gated = false;
            for (Step s : steps) gated |= s.canPowerOn;
            return new ClimatePlan(ClimatePlan.STEPS, true, steps, reported, fan,
                    gated ? WHAT_CLIMATE_START : null, null);
        }
        // A fan level alone would restart the session at 22 °C; the fan can't change during a remote start.
        if (remoteClimateActive && tempC == null) {
            return new ClimatePlan(ClimatePlan.REMOTE_RUNNING, true, Collections.<Step>emptyList(), null, fan,
                    null, null);
        }
        int temp = tempC != null ? tempC : CLIMATE_DEFAULT_C;
        if (temp < REMOTE_MIN_C || temp > REMOTE_MAX_C) {
            return ClimatePlan.invalid("With the car off, a remote climate start takes "
                    + REMOTE_MIN_C + "–" + REMOTE_MAX_C + " °C.");
        }
        return new ClimatePlan(ClimatePlan.REMOTE_START, true, Collections.<Step>emptyList(), temp, fan,
                WHAT_REMOTE_START, null);
    }

    /** The climate-preset body: what the iPhone Shortcut sends, plus the fan level when asked. */
    static JSONObject remoteStartBody(ClimatePlan plan) {
        JSONObject body = new JSONObject();
        put(body, "temp", plan.tempC);
        put(body, "durationMinutes", REMOTE_MINUTES);
        if (plan.fan != null) put(body, "fanLevel", plan.fan);
        return body;
    }

    /** Live climate readings after a change; {@link #UNKNOWN} where the car didn't answer. */
    static final class ClimateReadback {
        final int acPower;
        final int driverC;
        final int passengerC;
        final int fan;

        ClimateReadback(int acPower, int driverC, int passengerC, int fan) {
            this.acPower = acPower;
            this.driverC = driverC;
            this.passengerC = passengerC;
            this.fan = fan;
        }

        static ClimateReadback none() {
            return new ClimateReadback(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN);
        }
    }

    /** Whether the readback shows the plan landed (the catalog's setpoint step writes the driver dial). */
    static boolean climateLanded(ClimatePlan plan, ClimateReadback rb) {
        if (rb == null) return false;
        if (!plan.on) return rb.acPower == 0;
        if (rb.acPower != 1) return false;
        for (Step s : plan.steps) {
            if ("temperature".equals(s.sub) && rb.driverC != parseInt(s.payload)) return false;
            if ("fan_mode".equals(s.sub) && rb.fan != parseInt(s.payload)) return false;
        }
        return true;
    }

    /** A dial setpoint in the head unit's display unit as whole °C; {@link #UNKNOWN} when it isn't one. */
    static int setpointCelsius(int raw) {
        if (raw >= 17 && raw <= 33) return raw;
        if (raw >= 64 && raw <= 91) return (int) Math.round((raw - 32) * 5.0 / 9.0);
        return UNKNOWN;
    }

    /** Nothing to send: the climate already is as asked, or OverDrive's remote start is running. */
    static McpToolResult climateAlready(ClimatePlan plan) {
        JSONObject out = new JSONObject();
        put(out, "on", plan.on);
        put(out, "changed", false);
        if (plan.kind == ClimatePlan.REMOTE_RUNNING) {
            put(out, "mode", "remote_start");
            put(out, "alreadyOn", true);
            put(out, "verified", false);
            put(out, "message", "The car's remote climate start is already running.");
            if (plan.fan != null) {
                put(out, "note", "The fan level can't be changed during a remote start; set it once the car is"
                        + " switched on.");
            }
            return McpToolResult.ok(out).audit("remote climate already running");
        }
        put(out, plan.on ? "alreadyOn" : "alreadyOff", true);
        put(out, "verified", true);
        put(out, "message", plan.on ? "The climate is already on." : "The climate is already off.");
        return McpToolResult.ok(out).audit(plan.on ? "climate already on" : "climate already off");
    }

    /** The result of the catalog steps (car on, or switching off). */
    static McpToolResult climateStepsResult(ClimatePlan plan, List<StepOutcome> done, ClimateReadback rb,
                                            boolean awake) {
        StepOutcome failed = null;
        List<String> applied = new ArrayList<>();
        String path = "none";
        for (StepOutcome o : done) {
            if (!o.ok()) {
                failed = o;
                break;
            }
            applied.add(climateStepWords(o.step));
            path = o.path;
        }
        if (failed == null && done.size() < plan.steps.size()) {
            return McpToolResult.error(McpErrors.INTERNAL, "The climate change stopped part way.")
                    .audit(climateAudit(plan));
        }
        if (failed != null) {
            McpToolResult error = stepError(failed, awake);
            JSONObject details = new JSONObject();
            put(details, "applied", new JSONArray(applied));
            put(details, "notApplied", climateStepWords(failed.step));
            String message = error.structured().optJSONObject("error").optString("message");
            if (!applied.isEmpty()) {
                message = "Done: " + String.join(", ", applied) + ". Not done: "
                        + climateStepWords(failed.step) + ". " + message;
            }
            return McpToolResult.error(error.errorCode(), message, details).audit(climateAudit(plan));
        }
        boolean verified = climateLanded(plan, rb);
        JSONObject out = new JSONObject();
        put(out, "on", plan.on);
        if (plan.on) {
            put(out, "temperatureC", plan.tempC);
            put(out, "fanLevel", plan.fan);
        }
        put(out, "path", path);
        put(out, "verified", verified);
        put(out, "readback", climateReadbackJson(rb));
        String what = plan.on ? climateOnWords(plan) : "Climate off";
        put(out, "message", what + (verified ? "; the car reads it back."
                : "; sent, but the car hasn't confirmed it yet."));
        if (hasTemperatureStep(plan)) {
            put(out, "note", "The setpoint is the driver-side dial; the passenger side follows it when the car's"
                    + " temperature sync is on.");
        }
        return McpToolResult.ok(out).audit(climateAudit(plan));
    }

    private static boolean hasTemperatureStep(ClimatePlan plan) {
        for (Step s : plan.steps) {
            if ("temperature".equals(s.sub)) return true;
        }
        return false;
    }

    /** The result of the remote climate start route. */
    static McpToolResult remoteStartResult(ClimatePlan plan, RouteReply reply, int acPowerAfter) {
        if (reply == null) {
            return McpToolResult.error(McpErrors.INTERNAL, "The remote climate start isn't reachable right now.")
                    .audit(climateAudit(plan));
        }
        McpToolResult refused = routeRefusal(reply, WHAT_REMOTE_START);
        if (refused != null) return refused.audit(climateAudit(plan));
        JSONObject json = reply.json;
        if (!json.optBoolean("success", false)) {
            return remoteStartError(json.optString("outcome", "")).audit(climateAudit(plan));
        }
        List<String> notApplied = new ArrayList<>();
        JSONArray optional = json.optJSONArray("optionalResults");
        if (optional != null) {
            for (int i = 0; i < optional.length(); i++) {
                JSONObject step = optional.optJSONObject(i);
                if (step != null && !step.optBoolean("success", false)) {
                    notApplied.add(step.optString("setting", "a setting"));
                }
            }
        }
        String path = json.optString("path", "none");
        boolean verified = acPowerAfter == 1;
        JSONObject out = new JSONObject();
        put(out, "on", true);
        put(out, "remote", true);
        put(out, "temperatureC", plan.tempC);
        put(out, "runsMinutes", REMOTE_MINUTES);
        put(out, "fanLevel", plan.fan);
        put(out, "path", path);
        put(out, "verified", verified);
        if (!notApplied.isEmpty()) put(out, "notApplied", new JSONArray(notApplied));
        StringBuilder message = new StringBuilder("Remote climate started at ").append(plan.tempC)
                .append(" °C for ").append(REMOTE_MINUTES).append(" minutes");
        message.append(verified ? "; the car reads the climate on."
                : path.contains("cloud") ? " through BYD's cloud; the car can't report its climate while it's off."
                : "; the car hasn't reported its climate yet.");
        if (!notApplied.isEmpty()) {
            message.append(" Not applied: ").append(String.join(", ", notApplied)).append('.');
        }
        put(out, "message", message.toString());
        return McpToolResult.ok(out).audit(climateAudit(plan));
    }

    private static McpToolResult remoteStartError(String outcome) {
        switch (outcome) {
            case "auth_required":
            case "not_supported":
                return McpToolResult.error(McpErrors.CAR_ASLEEP, "The car is off and can't start its climate"
                        + " remotely: that needs BYD cloud set up in OverDrive, or a car that answers OverDrive's"
                        + " own power-on. Start it from the car.");
            case "vehicle_unreachable":
                return McpToolResult.error(McpErrors.CAR_ASLEEP,
                        "The car is off and BYD's cloud couldn't reach it (no signal, or deep sleep).");
            case "rate_limited":
                return busy(30, "BYD's cloud is still busy with a previous command.");
            case "unknown":
                return mayHaveApplied("The remote climate start wasn't confirmed; it may still have started."
                        + " Check get_vehicle_status before trying again.");
            default:
                return McpToolResult.error(McpErrors.FAILED, "The car didn't start its climate.");
        }
    }

    private static String climateOnWords(ClimatePlan plan) {
        StringBuilder sb = new StringBuilder("Climate on");
        if (plan.tempC != null) sb.append(" at ").append(plan.tempC).append(" °C");
        if (plan.fan != null) sb.append(", fan ").append(plan.fan);
        return sb.toString();
    }

    private static String climateStepWords(Step s) {
        if ("mode".equals(s.sub)) return "off".equals(s.payload) ? "climate off" : "climate on";
        if ("temperature".equals(s.sub)) return "temperature " + s.payload + " °C";
        if ("fan_mode".equals(s.sub)) return "fan " + s.payload;
        return s.toString();
    }

    static String climateAudit(ClimatePlan plan) {
        if (!plan.on) return "climate off";
        StringBuilder sb = new StringBuilder(
                plan.kind == ClimatePlan.REMOTE_START ? "remote climate start" : "climate on");
        if (plan.tempC != null) sb.append(", ").append(plan.tempC).append(" °C");
        if (plan.fan != null) sb.append(", fan ").append(plan.fan);
        if (plan.kind == ClimatePlan.REMOTE_START) sb.append(", ").append(REMOTE_MINUTES).append(" min");
        return sb.toString();
    }

    private static JSONObject climateReadbackJson(ClimateReadback rb) {
        JSONObject out = new JSONObject();
        if (rb == null) return out;
        if (rb.acPower == 0 || rb.acPower == 1) put(out, "climateOn", rb.acPower == 1);
        if (rb.driverC != UNKNOWN) put(out, "driverC", rb.driverC);
        if (rb.passengerC != UNKNOWN) put(out, "passengerC", rb.passengerC);
        if (rb.fan != UNKNOWN) put(out, "fanLevel", rb.fan);
        return out;
    }

    // ── set_charge_limit ─────────────────────────────────────────────────

    /** Null when the car takes {@code percent}; else why not. carMin/carMax are verified SDK limits or UNKNOWN. */
    static String chargeLimitProblem(int percent, int carMin, int carMax) {
        if (percent % CHARGE_STEP != 0) {
            return "'percent' must be a multiple of " + CHARGE_STEP + " (50, 55 … 100), like the car's own setting.";
        }
        if (carMin >= CHARGE_MIN && carMax >= carMin && carMax <= CHARGE_MAX
                && (percent < carMin || percent > carMax)) {
            return "This car takes a charge limit of " + carMin + "–" + carMax + " %.";
        }
        return null;
    }

    static McpToolResult chargeLimitResult(int percent, StepOutcome set, StepOutcome switchOn, int readPercent,
                                           int readEnabled, boolean awake) {
        String audit = "charge limit " + percent + " %";
        if (!set.ok()) return stepError(set, awake).audit(audit);
        boolean percentVerified = readPercent == percent;
        JSONObject out = new JSONObject();
        put(out, "percent", percent);
        if (readPercent >= CHARGE_MIN && readPercent <= CHARGE_MAX) put(out, "readPercent", readPercent);
        if (readEnabled == 0 || readEnabled == 1) put(out, "limitOn", readEnabled == 1);
        put(out, "verified", percentVerified);
        StringBuilder message = new StringBuilder();
        if (percentVerified) {
            message.append("Charge limit set to ").append(percent).append(" %; the car reads it back.");
        } else {
            message.append("Charge limit ").append(percent).append(" % sent, but ")
                    .append(readPercent >= CHARGE_MIN && readPercent <= CHARGE_MAX
                            ? "the car reads back " + readPercent + " %." : "the car doesn't report its limit.");
        }
        if (switchOn != null && !switchOn.ok()) {
            message.append(" The car didn't switch the limit on.");
        } else if (readEnabled == 0) {
            message.append(" The limit is switched off on the car.");
        }
        put(out, "message", message.toString());
        return McpToolResult.ok(out).audit(audit);
    }

    // ── Seats and steering wheel ─────────────────────────────────────────

    static String seatKey(boolean heat, String seat) {
        return (heat ? "seat_heat_" : "seat_vent_") + (SEAT_PASSENGER.equals(seat) ? SEAT_PASSENGER : SEAT_DRIVER);
    }

    /** The SDK seat position: 1 driver, 2 passenger. */
    static int seatPosition(String seat) {
        return SEAT_PASSENGER.equals(seat) ? 2 : 1;
    }

    /** BYD seats have off/low/high: 0 off, 1 low, 2 and 3 high (the catalog's options). */
    static String seatOption(int level) {
        if (level <= 0) return "off";
        if (level == 1) return "low";
        return "high";
    }

    /** The car's level for {@link #seatOption}: 0, 1 or 2. */
    static int seatCarLevel(int level) {
        return level <= 0 ? 0 : level == 1 ? 1 : 2;
    }

    static McpToolResult seatResult(boolean heat, String seat, int level, StepOutcome o, int readLevel,
                                    boolean awake) {
        String option = seatOption(level);
        String what = (SEAT_PASSENGER.equals(seat) ? "passenger" : "driver") + " seat "
                + (heat ? "heating" : "ventilation");
        String audit = what + " " + option;
        if (!o.ok()) return stepError(o, awake).audit(audit);
        int carLevel = seatCarLevel(level);
        boolean verified = readLevel == carLevel;
        JSONObject out = new JSONObject();
        put(out, "seat", seat);
        put(out, "level", carLevel);
        put(out, "setting", option);
        if (level != carLevel) put(out, "requestedLevel", level);
        put(out, "path", o.path);
        put(out, "verified", verified);
        if (readLevel != UNKNOWN) put(out, "readLevel", readLevel);
        String message = capitalise(what) + " set to " + option
                + (level != carLevel ? " (OverDrive sets off, low or high; levels 2 and 3 both mean high)" : "")
                + (verified ? "; the car reads it back." : "; sent, but the car hasn't confirmed it.");
        put(out, "message", message);
        return McpToolResult.ok(out).audit(audit);
    }

    /** {@code getSteeringWheelHeatingState}: 2 on, 1 off. */
    static McpToolResult steeringResult(boolean on, StepOutcome o, int readState, boolean awake) {
        String audit = "steering wheel heating " + (on ? "on" : "off");
        if (!o.ok()) return stepError(o, awake).audit(audit);
        boolean verified = readState == (on ? 2 : 1);
        JSONObject out = new JSONObject();
        put(out, "on", on);
        put(out, "path", o.path);
        put(out, "verified", verified);
        put(out, "message", "Steering wheel heating " + (on ? "on" : "off")
                + (verified ? "; the car reads it back." : "; sent, but the car hasn't confirmed it."));
        return McpToolResult.ok(out).audit(audit);
    }

    // ── Router outcomes ──────────────────────────────────────────────────

    /** The tool error for a step that wasn't a success. */
    static McpToolResult stepError(StepOutcome o, boolean awake) {
        if (o.refused != null) return refusedError(o.refused);
        return outcomeError(o.outcome, o.path, awake);
    }

    /** Why a catalog command wasn't sent ({@code MqttCommandRouter.REFUSED_*}). */
    static McpToolResult refusedError(String refused) {
        switch (refused) {
            case MqttCommandRouter.REFUSED_CHARGE_CAP_UNVERIFIED:
                return McpToolResult.error(McpErrors.NOT_SUPPORTED, "OverDrive hasn't verified a working charge"
                        + " limit on this car, so it doesn't set one. The BYD app or the car's screen can.");
            case MqttCommandRouter.REFUSED_INVALID:
                return McpToolResult.error(McpErrors.INVALID_ARGUMENT, "The car's control didn't take that value.");
            default:
                return McpToolResult.error(McpErrors.INTERNAL, "That control isn't available to agents.");
        }
    }

    /** The tool error for a router outcome other than SUCCESS; {@code awake} = the car was on or occupied. */
    static McpToolResult outcomeError(VehicleCommandRouter.Outcome outcome, String path, boolean awake) {
        if (outcome == null) return McpToolResult.error(McpErrors.INTERNAL, "The command didn't run.");
        switch (outcome) {
            case BLOCKED_DRIVING:
                return McpToolResult.error(McpErrors.CAR_ASLEEP,
                        "Not while the car is moving; it works once the car is parked.");
            case RATE_LIMITED:
                return busy(30, "BYD's cloud is still busy with a previous command.");
            case AUTH_REQUIRED:
                return awake
                        ? McpToolResult.error(McpErrors.NOT_SUPPORTED, "This needs BYD cloud set up in OverDrive.")
                        : McpToolResult.error(McpErrors.CAR_ASLEEP, "The car is off, and reaching it while it's off"
                                + " needs BYD cloud set up in OverDrive.");
            case VEHICLE_UNREACHABLE:
                return McpToolResult.error(McpErrors.CAR_ASLEEP,
                        "BYD's cloud couldn't reach the car (no signal, or deep sleep).");
            case NOT_SUPPORTED:
                return McpToolResult.error(McpErrors.NOT_SUPPORTED,
                        "This car can't do that, or doesn't have it.");
            case UNKNOWN:
            case ACCEPTED_UNVERIFIED:
                return mayHaveApplied("The car didn't confirm it; it may still have happened."
                        + " Check get_vehicle_status before trying again.");
            case FAILED:
                if (!awake && "local".equals(path)) {
                    return McpToolResult.error(McpErrors.CAR_ASLEEP,
                            "The car is off and didn't take the command. Try again once it's on.");
                }
                return McpToolResult.error(McpErrors.FAILED, "The car didn't take the command.");
            case REJECTED:
            default:
                return McpToolResult.error(McpErrors.FAILED, "The car refused the command.");
        }
    }

    private static McpToolResult mayHaveApplied(String message) {
        JSONObject details = new JSONObject();
        put(details, "mayHaveApplied", true);
        return McpToolResult.error(McpErrors.FAILED, message, details);
    }

    static McpToolResult busy(long retryAfterSec, String message) {
        JSONObject details = new JSONObject();
        put(details, "retryAfterSec", retryAfterSec);
        return McpToolResult.error(McpErrors.BUSY, message, details);
    }

    /** The answer when the car is still working at the tool's deadline: sent, not confirmed, don't resend. */
    static McpToolResult pending(String whatSent, String audit) {
        JSONObject out = new JSONObject();
        put(out, "pending", true);
        put(out, "verified", false);
        put(out, "message", whatSent + " sent; the car is still working on it (through BYD's cloud this can"
                + " take up to 30 s). Check get_vehicle_status in a minute; don't send it again.");
        return McpToolResult.ok(out).audit(audit + " (still confirming)");
    }

    static McpToolResult notOnRequest() {
        return McpToolResult.error(McpErrors.INTERNAL, "Control tools only run for an agent's request.");
    }

    static McpToolResult dataNotReady() {
        return McpToolResult.error(McpErrors.CAR_UNAVAILABLE,
                "The car's data isn't ready yet (OverDrive is starting). Try again in a minute.");
    }

    static McpToolResult workerError() {
        return McpToolResult.error(McpErrors.INTERNAL, "Something went wrong sending that to the car.");
    }

    /** McpCallContext's refusal wording, for a route that refused with its own lock check. */
    static McpToolResult stepUpRefusal(String what) {
        return McpToolResult.error(McpErrors.STEPUP_REQUIRED,
                "The car's Face ID / fingerprint lock covers " + what
                        + ", and an agent can't answer it. Do it from the OverDrive app or the car.");
    }

    // ── Routes ───────────────────────────────────────────────────────────

    /** An in-process route's answer. {@code json} is null when the body isn't a JSON object. */
    static final class RouteReply {
        final int status;
        final JSONObject json;

        RouteReply(int status, JSONObject json) {
            this.status = status;
            this.json = json;
        }
    }

    /** A raw {@code HttpResponse} (status line, headers, blank line, body) as status + JSON. */
    static RouteReply parseHttp(byte[] raw) {
        if (raw == null) return null;
        String text = new String(raw, StandardCharsets.UTF_8);
        int lineEnd = text.indexOf("\r\n");
        String statusLine = lineEnd < 0 ? text : text.substring(0, lineEnd);
        String[] parts = statusLine.split(" ", 3);
        int status;
        try {
            status = parts.length >= 2 && parts[0].startsWith("HTTP/") ? Integer.parseInt(parts[1]) : -1;
        } catch (NumberFormatException e) {
            status = -1;
        }
        if (status < 0) return null;
        int bodyAt = text.indexOf("\r\n\r\n");
        JSONObject json = null;
        if (bodyAt >= 0) {
            String body = text.substring(bodyAt + 4).trim();
            if (body.startsWith("{")) {
                try {
                    json = new JSONObject(body);
                } catch (Exception ignored) {
                    json = null;
                }
            }
        }
        return new RouteReply(status, json);
    }

    /** The tool error for a route that refused, or null when it answered 2xx with a JSON body. */
    static McpToolResult routeRefusal(RouteReply r, String what) {
        String error = r.json == null ? "" : r.json.optString("error", "");
        if (r.status == 428 || (r.status == 403 && error.startsWith("step_up"))) return stepUpRefusal(what);
        if (r.status == 404) return McpToolResult.error(McpErrors.NOT_FOUND, "The car doesn't have that any more.");
        if (r.status == 423) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED, "Vehicle control is paused during a service visit.");
        }
        if (r.status < 200 || r.status > 299) {
            return McpToolResult.error(McpErrors.FAILED, "The car turned the request down.");
        }
        if (r.json == null) return McpToolResult.error(McpErrors.FAILED, "The car's answer couldn't be read.");
        return null;
    }

    // ── lock_car ─────────────────────────────────────────────────────────

    /**
     * The lock route's answer ({@code outcome}: success | unconfirmed | cloud_acknowledged | failed, or a
     * passed-through router outcome) plus the car's own lock reading after it.
     */
    static McpToolResult lockResult(RouteReply reply, int lockState) {
        if (reply == null) {
            return McpToolResult.error(McpErrors.INTERNAL, "Locking isn't reachable right now.").audit("lock");
        }
        McpToolResult refused = routeRefusal(reply, "locking");
        if (refused != null) return lockState == DOOR_LOCKED ? locked(null) : refused.audit("lock");
        String outcome = reply.json.optString("outcome", "");
        String path = reply.json.optString("path", "none");
        if ("success".equals(outcome) || lockState == DOOR_LOCKED) return locked(path);
        if ("blocked_driving".equals(outcome)) {
            return McpToolResult.error(McpErrors.CAR_ASLEEP, "The car won't lock from here while it's moving.")
                    .audit("lock");
        }
        if ("rate_limited".equals(outcome)) {
            return busy(30, "BYD's cloud is still busy with a previous command.").audit("lock");
        }
        if ("unconfirmed".equals(outcome) || "cloud_acknowledged".equals(outcome)) {
            JSONObject out = new JSONObject();
            put(out, "locked", lockState == DOOR_UNLOCKED ? Boolean.FALSE : null);
            put(out, "verified", false);
            put(out, "path", path);
            put(out, "message", ("cloud_acknowledged".equals(outcome)
                    ? "BYD's cloud accepted the lock" : "The lock was sent")
                    + ", but the car hasn't confirmed it's locked. Check get_vehicle_status in a minute before"
                    + " sending it again.");
            return McpToolResult.ok(out).audit("lock sent (not confirmed)");
        }
        return McpToolResult.error(McpErrors.FAILED, "The car didn't lock.").audit("lock");
    }

    static McpToolResult locked(String path) {
        JSONObject out = new JSONObject();
        put(out, "locked", true);
        put(out, "verified", true);
        put(out, "path", path);
        put(out, "message", "Locked; the car reads it back.");
        return McpToolResult.ok(out).audit("locked");
    }

    // ── set_sentry ───────────────────────────────────────────────────────

    /**
     * The Sentry route's answer plus get_sentry_status's state read after it ({@code enabled}, {@code armed},
     * {@code state}, {@code notArmedReason}); {@code state} null when it couldn't be read. Armed means that
     * state says armed: the route's {@code deferred} flag proves nothing.
     */
    static McpToolResult sentryResult(boolean armed, RouteReply reply, JSONObject state) {
        String audit = armed ? "Sentry on" : "Sentry off";
        if (reply == null) {
            return McpToolResult.error(McpErrors.INTERNAL, "Sentry control isn't reachable right now.").audit(audit);
        }
        McpToolResult refused = routeRefusal(reply, WHAT_SENTRY_OFF);
        if (refused != null) return refused.audit(audit);
        if (!reply.json.optBoolean("success", false)) {
            return McpToolResult.error(McpErrors.FAILED, "The car couldn't save the Sentry setting.").audit(audit);
        }
        JSONObject out = new JSONObject();
        if (state == null) {
            put(out, "verified", false);
            put(out, "message", "Sentry " + (armed ? "on" : "off") + " saved, but the car's Sentry state couldn't"
                    + " be read. Check get_sentry_status.");
            return McpToolResult.ok(out).audit(audit);
        }
        boolean enabled = state.optBoolean("enabled", false);
        boolean armedNow = state.optBoolean("armed", false);
        String reason = state.optString("notArmedReason", "");
        put(out, "sentryOn", enabled);
        put(out, "armedNow", armedNow);
        put(out, "state", state.optString("state", ""));
        if (!reason.isEmpty()) put(out, "notArmedReason", reason);
        boolean verified = enabled == armed;
        put(out, "verified", verified);
        String message;
        if (!verified) {
            message = "The car reports Sentry " + (enabled ? "on" : "off") + " after the change.";
        } else if (!armed) {
            message = "Sentry is off.";
        } else if (armedNow) {
            message = "Sentry is on and armed.";
        } else {
            message = "Sentry is on but not armed" + (reason.isEmpty() ? "." : ": " + reason);
        }
        put(out, "message", message);
        return verified ? McpToolResult.ok(out).audit(audit)
                : McpToolResult.error(McpErrors.FAILED, message).audit(audit);
    }

    /** get_sentry_status states that settle by themselves within seconds of switching Sentry on. */
    static boolean sentryStarting(JSONObject state) {
        if (state == null) return false;
        String s = state.optString("state", "");
        return "arming".equals(s) || "camera_not_running".equals(s);
    }

    // ── run_automation ───────────────────────────────────────────────────

    /**
     * An automation as the agent sees it: {@code name} as get_automations lists it, {@code rawName} as saved
     * (either finds it); mode is {@code automatic}, {@code manual} or {@code disabled}.
     */
    static final class AutomationEntry {
        final String id;
        final String name;
        final String rawName;
        final String mode;

        AutomationEntry(String id, String name, String mode) {
            this(id, name, name, mode);
        }

        AutomationEntry(String id, String name, String rawName, String mode) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.rawName = rawName == null ? this.name : rawName;
            this.mode = mode;
        }
    }

    /** The automation to run, or the error to return. */
    static final class Choice {
        final AutomationEntry automation;
        final McpToolResult error;

        private Choice(AutomationEntry automation, McpToolResult error) {
            this.automation = automation;
            this.error = error;
        }
    }

    static final int MAX_CANDIDATES = 5;
    /** get_automations lists a name through {@code ReadFormat.text(name, 80)}; the agent's list uses the same. */
    static final int LISTED_NAME_MAX = 80;

    /** By id (exact), else by name: one exact case-insensitive match, otherwise candidates or not_found. */
    static Choice chooseAutomation(String id, String name, List<AutomationEntry> all) {
        if (id != null) {
            for (AutomationEntry a : all) {
                if (a.id.equals(id)) return new Choice(a, null);
            }
            return new Choice(null, McpToolResult.error(McpErrors.NOT_FOUND,
                    "No automation has that id. get_automations lists them."));
        }
        String wanted = normaliseName(name);
        List<AutomationEntry> exact = new ArrayList<>();
        List<AutomationEntry> partial = new ArrayList<>();
        for (AutomationEntry a : all) {
            String have = normaliseName(a.name);
            String raw = normaliseName(a.rawName);
            if (have.isEmpty() && raw.isEmpty()) continue;
            if ((!have.isEmpty() && have.equals(wanted)) || (!raw.isEmpty() && raw.equals(wanted))) {
                exact.add(a);
            } else if (!have.isEmpty() && (have.contains(wanted) || (have.length() >= 3 && wanted.contains(have)))) {
                partial.add(a);
            }
        }
        if (exact.size() == 1) return new Choice(exact.get(0), null);
        if (exact.size() > 1) {
            return new Choice(null, McpToolResult.error(McpErrors.INVALID_ARGUMENT,
                    "More than one automation has that name. Ask the user which one, then pass its automation_id.",
                    candidates(exact)));
        }
        if (partial.isEmpty()) {
            return new Choice(null, McpToolResult.error(McpErrors.NOT_FOUND,
                    "No automation has that name. get_automations lists them."));
        }
        return new Choice(null, McpToolResult.error(McpErrors.INVALID_ARGUMENT,
                "No automation has exactly that name. Ask the user which one they mean, then pass its"
                        + " automation_id or exact name.", candidates(partial)));
    }

    /** Up to {@link #MAX_CANDIDATES} {id, name}, plus how many more there are. */
    static JSONObject candidates(List<AutomationEntry> list) {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < list.size() && i < MAX_CANDIDATES; i++) {
            JSONObject row = new JSONObject();
            put(row, "id", list.get(i).id);
            put(row, "name", list.get(i).name);
            rows.put(row);
        }
        JSONObject details = new JSONObject();
        put(details, "candidates", rows);
        if (list.size() > MAX_CANDIDATES) put(details, "more", list.size() - MAX_CANDIDATES);
        return details;
    }

    static String normaliseName(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static McpToolResult automationDisabled(AutomationEntry a) {
        return McpToolResult.error(McpErrors.NOT_SUPPORTED, "“" + clip(a.name, 60) + "” is switched off on the car"
                + " (disabled). The owner can enable it, or set it to manual, in OverDrive.", automationJson(a))
                .audit(automationAudit(a));
    }

    static McpToolResult automationRefusedByPolicy(AutomationEntry a, String offendingType) {
        JSONObject details = automationJson(a);
        String name = "“" + clip(a.name, 60) + "”";
        if (ControlAutomationPolicy.GONE.equals(offendingType)) {
            return McpToolResult.error(McpErrors.NOT_FOUND, name + " isn't saved on the car any more.", details)
                    .audit(automationAudit(a));
        }
        if (ControlAutomationPolicy.broken(offendingType)) {
            put(details, "problem", offendingType);
            return McpToolResult.error(McpErrors.NOT_SUPPORTED, name + " is broken or nested too deeply for an"
                    + " agent to run (a step without a type, a missing action group, a group that runs itself, or"
                    + " more than " + ControlAutomationPolicy.MAX_DEPTH + " levels of nesting). The owner can"
                    + " check it in OverDrive.", details).audit(automationAudit(a));
        }
        put(details, "action", offendingType);
        String why = notShort(offendingType)
                ? name + " isn't short enough for an agent to run: agents run only automations with no waits or"
                        + " loops, at most 15 s of pauses in total and at most 500 steps."
                : name + " includes an action an agent may not trigger (" + offendingType + "): agents run only "
                        + AGENT_STEPS + ".";
        return McpToolResult.error(McpErrors.NOT_SUPPORTED, why + " The owner can run it from OverDrive or the car.",
                details).audit(automationAudit(a));
    }

    /** The steps an agent's automation may have, as the descriptions and refusals name them. */
    static final String AGENT_STEPS = "climate, seat, steering-wheel heat, notification, speech, sound,"
            + " locking, Sentry and pause steps";

    /** A refusal for length, not for what a step does. */
    static boolean notShort(String offendingType) {
        return ControlAutomationPolicy.TOO_LONG.equals(offendingType)
                || ControlAutomationPolicy.TOO_BIG.equals(offendingType) || "loop".equals(offendingType)
                || "waitUntil".equals(offendingType) || "waitUntilState".equals(offendingType);
    }

    static McpToolResult automationIdUnusable(AutomationEntry a) {
        return McpToolResult.error(McpErrors.NOT_SUPPORTED, "That automation's id can't be used by an agent."
                + " The owner can run it from OverDrive or the car.", automationJson(a)).audit(automationAudit(a));
    }

    static McpToolResult automationPaused() {
        return McpToolResult.error(McpErrors.CONTROL_DISABLED,
                "Automations are paused during a service visit (Service Mode).");
    }

    /** Why an agent's run must not start (asked again on the automation runner right before it starts). */
    static final String RUN_REFUSED_AGENT_ACCESS = "agent_access_off";
    static final String RUN_REFUSED_TOKEN = "token";
    static final String RUN_REFUSED_CONTROL = "control_off";
    static final String RUN_REFUSED_LOCK = AutomationApiHandler.AGENT_SKIP_LOCK;
    static final String RUN_REFUSED_SERVICE = AutomationApiHandler.AGENT_SKIP_PAUSED;
    static final String RUN_REFUSED_AUTOMATION = "automation";

    /** Null when an agent's automation run may start now; else a {@code RUN_REFUSED_*} reason. */
    static String agentRunRefusal(boolean agentAccessOn, boolean tokenStillControl, boolean controlAllowed,
                                  boolean anyLockActionOn, boolean serviceVisit, boolean automationsPaused,
                                  boolean automationStillAllowed) {
        if (!agentAccessOn) return RUN_REFUSED_AGENT_ACCESS;
        if (!tokenStillControl) return RUN_REFUSED_TOKEN;
        if (!controlAllowed) return RUN_REFUSED_CONTROL;
        if (anyLockActionOn) return RUN_REFUSED_LOCK;
        if (serviceVisit || automationsPaused) return RUN_REFUSED_SERVICE;
        if (!automationStillAllowed) return RUN_REFUSED_AUTOMATION;
        return null;
    }

    /** How an agent's run went: {@code started}, {@code queued}, {@code busy} or {@code skipped} (with why). */
    static final class AutomationStart {
        final String state;
        final String skippedBecause;

        AutomationStart(String state, String skippedBecause) {
            this.state = state;
            this.skippedBecause = skippedBecause;
        }
    }

    /** What stops an agent's run: the owner's explicit runs, never an automation's own trigger. */
    static final String OWNER_PRIORITY = "An automation or action group the owner starts on the car (Run now, a"
            + " key, voice) takes priority and stops this run, and so does turning on the Face ID / fingerprint"
            + " lock, switching agent access or vehicle control off, or the owner changing this automation.";

    static McpToolResult automationStartResult(AutomationEntry a, AutomationStart start) {
        String audit = automationAudit(a);
        String name = "“" + clip(a.name, 60) + "”";
        if (start == null || start.state == null) {
            return McpToolResult.error(McpErrors.INTERNAL, "Automations aren't reachable right now.").audit(audit);
        }
        switch (start.state) {
            case "busy":
                return busy(30, "Another automation is still running or due now on the car; an agent's run"
                        + " never waits behind one.").audit(audit);
            case "started":
            case "queued": {
                boolean started = "started".equals(start.state);
                JSONObject out = new JSONObject();
                put(out, "started", started);
                put(out, "queued", !started);
                put(out, "automation", automationJson(a));
                put(out, "message", (started
                        ? "Started " + name + ". Its actions run on the car now; this doesn't wait for them to finish."
                        : name + " is queued and hasn't started yet. It starts in a moment unless agent access, vehicle"
                                + " control, the Face ID / fingerprint lock or the automation changes first.")
                        + " " + OWNER_PRIORITY);
                return McpToolResult.ok(out).audit(started ? audit : audit + " (queued)");
            }
            case "cancelled":
                return McpToolResult.error(McpErrors.FAILED, "The owner started an automation or action group on the"
                        + " car (Run now, a key, voice), which takes priority, so " + name + " was stopped.")
                        .audit(audit + " (stopped for the owner's run)");
            case "skipped":
                return skippedRunError(name, start.skippedBecause).audit(audit + " (skipped)");
            default:
                return McpToolResult.error(McpErrors.FAILED, "The car didn't start the automation.").audit(audit);
        }
    }

    private static McpToolResult skippedRunError(String name, String reason) {
        String didnt = " so " + name + " didn't run.";
        if (RUN_REFUSED_AGENT_ACCESS.equals(reason)) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED, "Agent access was switched off on the car," + didnt);
        }
        if (RUN_REFUSED_TOKEN.equals(reason)) {
            return McpToolResult.error(McpErrors.SCOPE_DENIED,
                    "This token was revoked or no longer has the control scope," + didnt);
        }
        if (RUN_REFUSED_CONTROL.equals(reason)) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED,
                    "\"Allow vehicle control\" was switched off on the car," + didnt);
        }
        if (RUN_REFUSED_LOCK.equals(reason)) return stepUpRefusal(WHAT_AUTOMATION);
        if (RUN_REFUSED_SERVICE.equals(reason)) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED,
                    "Vehicle control is paused during a service visit," + didnt);
        }
        if (RUN_REFUSED_AUTOMATION.equals(reason)) {
            return McpToolResult.error(McpErrors.NOT_SUPPORTED, name + " changed just now (switched off, removed, or"
                    + " edited so an agent may not run it), so it didn't run.");
        }
        return McpToolResult.error(McpErrors.FAILED, "The car didn't start " + name + ".");
    }

    private static JSONObject automationJson(AutomationEntry a) {
        JSONObject out = new JSONObject();
        put(out, "id", a.id);
        put(out, "name", a.name);
        put(out, "mode", a.mode);
        return out;
    }

    static String automationAudit(AutomationEntry a) {
        return "run automation “" + clip(a.name, 60) + "”";
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    static Set<String> set(String... values) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
    }

    /** {@code JSONObject.put} without the checked exception Android's org.json declares. */
    static JSONObject put(JSONObject o, String key, Object value) {
        try {
            return o.put(key, value);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String capitalise(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return UNKNOWN;
        }
    }
}
