package com.overdrive.app.mcp.tools;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpSchema;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * The vehicle control tools: a second front-end onto controls the car already has, never a new path.
 * Home Assistant's catalog commands (climate with the car on, seats, steering wheel, charge limit), and
 * the existing routes for the rest (the iPhone Shortcut's remote climate start, lock, Sentry, Run now).
 * The {@code /mcp} handler has already refused read-only tokens and "Allow vehicle control" off; these
 * add the owner's Face ID / fingerprint lock, checked on the request thread before anything acts.
 */
public final class ControlTools {

    private ControlTools() {}

    public static List<McpTool> all() {
        return Collections.unmodifiableList(Arrays.<McpTool>asList(
                new Tool("set_climate", "Set climate", CLIMATE_DESCRIPTION, climateSchema(), false, true,
                        (args, ctx) -> {
                            ClimateArgs a = climateArgs(args);
                            return ControlFlows.climate(a.on, a.tempC, a.fan, ControlCar.gates(ctx), ControlCar.LIVE);
                        }),
                new Tool("set_charge_limit", "Set charge limit", CHARGE_DESCRIPTION, chargeSchema(), false, true,
                        (args, ctx) -> ControlFlows.chargeLimit(chargeArgs(args), ControlCar.LIVE)),
                new Tool("set_seat_heating", "Seat heating", seatDescription(true), seatSchema(true), false, true,
                        (args, ctx) -> {
                            SeatArgs a = seatArgs(args);
                            return ControlFlows.seat(true, a.seat, a.level, ControlCar.LIVE);
                        }),
                new Tool("set_seat_ventilation", "Seat ventilation", seatDescription(false), seatSchema(false),
                        false, true, (args, ctx) -> {
                            SeatArgs a = seatArgs(args);
                            return ControlFlows.seat(false, a.seat, a.level, ControlCar.LIVE);
                        }),
                new Tool("set_steering_wheel_heating", "Steering wheel heating", STEERING_DESCRIPTION,
                        McpSchema.object().bool("on", "true for on, false for off").required("on").build(),
                        false, true, (args, ctx) -> ControlFlows.steering(onArg(args, "on"), ControlCar.LIVE)),
                new Tool("set_sentry", "Sentry", SENTRY_DESCRIPTION,
                        McpSchema.object().bool("armed", "true to arm Sentry, false to disarm it")
                                .required("armed").build(),
                        true, true, (args, ctx) -> ControlFlows.sentry(onArg(args, "armed"),
                                ControlCar.gates(ctx), ControlCar.LIVE)),
                new Tool("run_automation", "Run automation", AUTOMATION_DESCRIPTION, automationSchema(), true, false,
                        (args, ctx) -> {
                            AutomationArgs a = automationArgs(args);
                            return ControlFlows.automation(a.id, a.name, ctx == null ? null : ctx.tokenId,
                                    ControlCar.gates(ctx), ControlCar.LIVE);
                        }),
                new Tool("lock_car", "Lock car", LOCK_DESCRIPTION, McpSchema.empty(), false, true,
                        (args, ctx) -> {
                            McpArgs.onlyKeys(args, Collections.<String>emptySet());
                            return ControlFlows.lock(ControlCar.LIVE);
                        })));
    }

    // ── Descriptions (the owner's Muse guide, R1.1, adjusted to what the tools do) ──

    static final String CLIMATE_DESCRIPTION = "Start/stop climate, target temperature (°C), fan level. Requires a"
            + " control-scoped token and the in-car 'Allow vehicle control'. Refused if the owner's Face ID /"
            + " fingerprint lock covers switching the car on (a remote start); with that lock on, a climate start or"
            + " temperature change is refused even with the car on (either can switch it on), but switching the"
            + " climate off and the fan never are. Car on: the cabin climate starts at temperature_c (22 °C if left"
            + " out; whole degrees 17–32) with fan_level 1–7. Car off: a 20-minute timed remote climate start"
            + " (17–31 °C) where the car supports it, else car_asleep; while it runs, only a new temperature_c"
            + " restarts it. Returns what the car reads back. Typical flow: pre-cool ~15 min before a calendar"
            + " departure, after checking charge is enough. Ask the user first unless they asked for it.";

    static final String CHARGE_DESCRIPTION = "Charge limit 50–100 % in steps of 5; it also switches the limit on."
            + " Requires a control-scoped token and the in-car 'Allow vehicle control' (the Face ID / fingerprint"
            + " lock doesn't cover it). Only on cars where OverDrive has verified the charge-limit control, else"
            + " not_supported. Returns the limit the car reads back.";

    static String seatDescription(boolean heat) {
        String what = heat ? "heating" : "ventilation";
        return "Driver or passenger seat " + what + ", level 0 (off) to 3. OverDrive sets off, low or high only:"
                + " 1 is low, and 2 and 3 both mean high. Requires a control-scoped token and the in-car 'Allow"
                + " vehicle control' (the Face ID / fingerprint lock doesn't cover it). Returns the level set and"
                + " whether the car read it back.";
    }

    static final String STEERING_DESCRIPTION = "Steering wheel heating on or off. Requires a control-scoped token"
            + " and the in-car 'Allow vehicle control' (the Face ID / fingerprint lock doesn't cover it)."
            + " not_supported on a car without a heated wheel. Returns whether the car read it back.";

    static final String SENTRY_DESCRIPTION = "Arm or disarm Sentry. Requires a control-scoped token and the in-car"
            + " 'Allow vehicle control'; turning it off is refused while the owner's Face ID / fingerprint lock is"
            + " on. Returns the Sentry setting and whether Sentry is armed now, as get_sentry_status reports it:"
            + " Sentry on can still be unarmed (car switched on, safe zone, schedule, low battery), and the result"
            + " says why.";

    static final String AUTOMATION_DESCRIPTION = "Run an existing automation by name or id; pass exactly one."
            + " Requires a control-scoped token and the in-car 'Allow vehicle control'. Refused while the owner's"
            + " Face ID / fingerprint lock is on, and unless get_automations' agentCanRun is true: not disabled,"
            + " and only " + ControlLogic.AGENT_STEPS + " (at most 15 s of pauses and 500 steps). Any other step"
            + " (apps, media, volume, screens, lights, doors, windows, unlocking, power, driving settings,"
            + " variables, shell, web or MQTT), wait or loop rules it out. Climate steps can start the climate"
            + " remotely, which switches the car on. Turning the lock on, agent access or vehicle control off, or"
            + " the owner changing it stops it at its next step. An automation or action group the owner starts on"
            + " the car (Run now, a key, voice) stops it too. Busy while any other automation is running or due"
            + " now. An ambiguous name returns candidates: ask the user which one.";

    static final String LOCK_DESCRIPTION = "Lock the car. It never unlocks. Requires a control-scoped token and"
            + " the in-car 'Allow vehicle control'; the Face ID / fingerprint lock never refuses locking. Returns"
            + " the lock state the car reads back (a lock through BYD's cloud can take up to 30 s to confirm).";

    // ── Schemas ──────────────────────────────────────────────────────────

    static JSONObject climateSchema() {
        return McpSchema.object()
                .bool("on", "true to start the climate, false to switch it off")
                .integer("temperature_c", "Target temperature in whole °C (17–32; a remote start with the car off"
                        + " takes 17–31). Only with on=true.", ControlLogic.CLIMATE_MIN_C, ControlLogic.CLIMATE_MAX_C)
                .integer("fan_level", "Fan level 1–7. Only with on=true.", ControlLogic.FAN_MIN, ControlLogic.FAN_MAX)
                .required("on")
                .build();
    }

    static JSONObject chargeSchema() {
        JSONObject schema = McpSchema.object()
                .integer("percent", "Charge limit in % (50–100, steps of 5)", ControlLogic.CHARGE_MIN,
                        ControlLogic.CHARGE_MAX)
                .required("percent")
                .build();
        try {
            schema.getJSONObject("properties").getJSONObject("percent").put("multipleOf", ControlLogic.CHARGE_STEP);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return schema;
    }

    static JSONObject seatSchema(boolean heat) {
        return McpSchema.object()
                .enumeration("seat", "Which front seat", ControlLogic.SEAT_DRIVER, ControlLogic.SEAT_PASSENGER)
                .integer("level", (heat ? "Heating" : "Ventilation") + " level: 0 off, 1 low, 2 or 3 high", 0,
                        ControlLogic.SEAT_LEVEL_MAX)
                .required("seat", "level")
                .build();
    }

    static JSONObject automationSchema() {
        return McpSchema.object()
                .string("automation_id", "The automation's id from get_automations", 64)
                .string("name", "The automation's exact name (case-insensitive)", 120)
                .build();
    }

    // ── Arguments ────────────────────────────────────────────────────────

    private static final Set<String> CLIMATE_KEYS = ControlLogic.set("on", "temperature_c", "fan_level");
    private static final Set<String> CHARGE_KEYS = ControlLogic.set("percent");
    private static final Set<String> SEAT_KEYS = ControlLogic.set("seat", "level");
    private static final Set<String> AUTOMATION_KEYS = ControlLogic.set("automation_id", "name");

    static final class ClimateArgs {
        final boolean on;
        final Integer tempC;
        final Integer fan;

        ClimateArgs(boolean on, Integer tempC, Integer fan) {
            this.on = on;
            this.tempC = tempC;
            this.fan = fan;
        }
    }

    static ClimateArgs climateArgs(JSONObject args) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, CLIMATE_KEYS);
        boolean on = McpArgs.bool(args, "on", true, false);
        Integer temp = optionalInt(args, "temperature_c", ControlLogic.CLIMATE_MIN_C, ControlLogic.CLIMATE_MAX_C);
        Integer fan = optionalInt(args, "fan_level", ControlLogic.FAN_MIN, ControlLogic.FAN_MAX);
        return new ClimateArgs(on, temp, fan);
    }

    static int chargeArgs(JSONObject args) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, CHARGE_KEYS);
        int percent = McpArgs.intIn(args, "percent", ControlLogic.CHARGE_MIN, ControlLogic.CHARGE_MAX, true, 0);
        String problem = ControlLogic.chargeLimitProblem(percent, ControlLogic.UNKNOWN, ControlLogic.UNKNOWN);
        if (problem != null) throw new McpArgs.Invalid(problem);
        return percent;
    }

    static final class SeatArgs {
        final String seat;
        final int level;

        SeatArgs(String seat, int level) {
            this.seat = seat;
            this.level = level;
        }
    }

    static SeatArgs seatArgs(JSONObject args) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, SEAT_KEYS);
        String seat = McpArgs.oneOf(args, "seat", ControlLogic.SEATS, true);
        int level = McpArgs.intIn(args, "level", 0, ControlLogic.SEAT_LEVEL_MAX, true, 0);
        return new SeatArgs(seat, level);
    }

    /** The one boolean argument of set_steering_wheel_heating ("on") or set_sentry ("armed"). */
    static boolean onArg(JSONObject args, String key) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, Collections.singleton(key));
        return McpArgs.bool(args, key, true, false);
    }

    static final class AutomationArgs {
        final String id;
        final String name;

        AutomationArgs(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    static AutomationArgs automationArgs(JSONObject args) throws McpArgs.Invalid {
        McpArgs.onlyKeys(args, AUTOMATION_KEYS);
        String id = McpArgs.str(args, "automation_id", 64, false);
        String name = McpArgs.str(args, "name", 120, false);
        if ((id == null) == (name == null)) {
            throw new McpArgs.Invalid("Pass exactly one of 'automation_id' or 'name'.");
        }
        if (id != null && !McpArgs.isSafeId(id)) {
            throw new McpArgs.Invalid("'automation_id' isn't an id this tool takes; pass the automation's name"
                    + " instead.");
        }
        return new AutomationArgs(id, name);
    }

    private static Integer optionalInt(JSONObject args, String key, int min, int max) throws McpArgs.Invalid {
        if (args == null || args.isNull(key)) return null;
        return McpArgs.intIn(args, key, min, max, true, 0);
    }

    // ── The tool type ────────────────────────────────────────────────────

    interface Body {
        McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception;
    }

    static final class Tool implements McpTool {
        private final String name;
        private final String title;
        private final String description;
        private final JSONObject schema;
        private final boolean destructive;
        private final boolean idempotent;
        private final Body body;

        Tool(String name, String title, String description, JSONObject schema, boolean destructive,
             boolean idempotent, Body body) {
            this.name = name;
            this.title = title;
            this.description = description;
            this.schema = schema;
            this.destructive = destructive;
            this.idempotent = idempotent;
            this.body = body;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String title() {
            return title;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public JSONObject inputSchema() {
            return schema;
        }

        @Override
        public McpScope scope() {
            return McpScope.CONTROL;
        }

        @Override
        public boolean destructive() {
            return destructive;
        }

        @Override
        public boolean idempotent() {
            return idempotent;
        }

        @Override
        public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            return body.call(args, ctx);
        }
    }
}
