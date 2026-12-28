package com.overdrive.app.rails.widgets;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.glasskit.car.CarControls;
import com.overdrive.rails.CommandResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Car controls (WidgetsContract 8): runs a Home control's automation action ({@link CarControlRoutes}) the way an
 * automation runs it, after what the car's own surfaces ask first: the on-car policy (Launcher Modes, {@code
 * OnCarPolicy.HOME}) and the rails' step-up rule (unlock and boot open need Face ID while someone controls the screen
 * remotely). Its reply becomes the bar's phases and reasons. Knows which controls this car can do: the catalog's
 * capability gates, a hybrid's own controls, and every control that answered "not supported" since core started
 * ({@link #version} moves then, so launchers ask again).
 *
 * <p>The widgets extension's action thread: a run can take seconds (the car's own confirmation).
 */
final class CarControlRunner {
    /** What runs a route: the daemon's automation actions ({@link #DAEMON}), or a test's. */
    interface Car {
        /** The car's dial now, °C (NaN unknown), for climate on. */
        double setpointC();

        /** OnCarPolicy.allows for the Home surface. */
        boolean policyAllows(String id);

        /** Whether step-up gate {@code gate} would need Face ID or fingerprint now. */
        boolean stepUpBlocks(String gate);

        /** Runs {@code route}; its outcome. */
        Outcome run(CarControlRoutes.Route route);

        /** Whether this car has control {@code c} at all (its capability gates); unknown counts as yes. */
        boolean capable(CarControls.Control c);
    }

    /** A run's end: a CommandResult phase and reason, and an English diagnostic (logs only). */
    static final class Outcome {
        final int phase;
        final int reason;
        final String why;
        /** What the tile may say for it: the car's own words for a refusal ("Climate is off"), else "". */
        final String say;

        Outcome(int phase, int reason, String why) {
            this(phase, reason, why, "");
        }

        Outcome(int phase, int reason, String why, String say) {
            this.phase = phase;
            this.reason = reason;
            this.why = why;
            this.say = say;
        }

        static Outcome confirmed(String why) {
            return new Outcome(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, why);
        }

        static Outcome reverted(int reason, String why) {
            return new Outcome(CommandResult.PHASE_REVERTED, reason, why);
        }

        /** Refused for [reason] in the car's own [words] (a handler's message, the router's display text). */
        static Outcome refused(int reason, String words) {
            return new Outcome(CommandResult.PHASE_REVERTED, reason, words, shown(words));
        }

        @Override
        public String toString() {
            return CommandResult.phaseName(phase) + "/" + reason + " (" + why + ")";
        }
    }

    /** Words the tile may show: at most 64 characters on one line, no control characters, no links; "" otherwise. */
    static String shown(@Nullable String words) {
        if (words == null) return "";
        String s = words.replaceAll("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]", " ").replaceAll("\\s+", " ").trim();
        if (s.isEmpty() || s.length() > 64) return "";
        String low = s.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("://") || low.contains("www.") || low.contains("javascript:")) return "";
        return s;
    }

    private static final DaemonLogger log = DaemonLogger.getInstance("LauncherWidgets");

    private final Car car;
    private final Set<String> unsupported = ConcurrentHashMap.newKeySet();
    private final AtomicInteger version = new AtomicInteger(1);

    CarControlRunner(Car car) {
        this.car = car;
    }

    /** Moves when what this car can do may have changed (a control answered "not supported"). */
    int version() {
        return version.get();
    }

    /** Whether this car can do {@code c} now. */
    boolean supported(CarControls.Control c) {
        if (unsupported.contains(c.getId())) return false;
        try {
            return car.capable(c);
        } catch (Throwable t) {
            return true;
        }
    }

    /** This car's controls, {"controls":[{"id","ok"}]} in the catalog's order. */
    String json() {
        JSONArray a = new JSONArray();
        try {
            for (CarControls.Control c : CarControls.INSTANCE.getALL()) {
                a.put(new JSONObject().put("id", c.getId()).put("ok", supported(c)));
            }
            return new JSONObject().put("controls", a).toString();
        } catch (org.json.JSONException impossible) {
            return "{\"controls\":[]}";
        }
    }

    /** Runs control {@code id} with {@code arg}: every refusal first, then its action. Never throws. */
    Outcome run(String id, int arg) {
        CarControls.Control c = CarControls.INSTANCE.of(id);
        if (c == null) return Outcome.reverted(CommandResult.REASON_INVALID, "no such control");
        if (!CarControlRoutes.validArg(c, arg)) return Outcome.reverted(CommandResult.REASON_INVALID, "bad argument");
        if (!supported(c)) return Outcome.reverted(CommandResult.REASON_UNSUPPORTED, "not on this car");
        // a Launcher Mode may lock it, on the car's surfaces (the phone is never asked)
        boolean allowed;
        try {
            allowed = car.policyAllows(id);
        } catch (Throwable t) {
            allowed = true;
        }
        if (!allowed) return Outcome.reverted(CommandResult.REASON_REFUSED, "locked by the on-car policy");
        double setpoint;
        try {
            setpoint = car.setpointC();
        } catch (Throwable t) {
            setpoint = Double.NaN;
        }
        CarControlRoutes.Route route = CarControlRoutes.of(id, arg, setpoint);
        if (route == null) return Outcome.reverted(CommandResult.REASON_INVALID, "no route");
        if (route.gate != null) {
            boolean blocks;
            try {
                blocks = car.stepUpBlocks(route.gate);
            } catch (Throwable t) {
                blocks = false;
            }
            if (blocks) {
                return Outcome.reverted(CommandResult.REASON_STEP_UP,
                        "needs Face ID or fingerprint while remote screen control is active");
            }
        }
        Outcome o;
        try {
            o = car.run(route);
        } catch (Throwable t) {
            o = Outcome.reverted(CommandResult.REASON_FAILED, t.getClass().getSimpleName());
        }
        if (o.reason == CommandResult.REASON_UNSUPPORTED && unsupported.add(id)) {
            version.incrementAndGet();
            log.info("Widgets: control " + id + " is not on this car: launchers are told");
        }
        return o;
    }

    // ── replies ─────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * An action route's in-process reply (status line, headers, JSON) as an outcome, the way the rails read the vehicle
     * paths' replies: success (or an async start) confirms; a step-up, a driving gate, "not supported" and the seat's
     * hold reasons say so; null (not routed, refused by the allowlist) is a failure.
     */
    static Outcome ofReply(@Nullable String reply) {
        if (reply == null) return Outcome.reverted(CommandResult.REASON_FAILED, "not run");
        int status = 200;
        String t = reply.trim();
        if (t.startsWith("HTTP/")) {
            int sp = t.indexOf(' ');
            try {
                status = Integer.parseInt(t.substring(sp + 1, Math.min(t.length(), sp + 4)));
            } catch (Throwable ignored) {
                status = 500;
            }
        }
        JSONObject j = null;
        int brace = reply.indexOf('{');
        if (brace >= 0) {
            try {
                j = new JSONObject(reply.substring(brace));
            } catch (Throwable ignored) {
                j = null;
            }
        }
        String outcome = j != null ? j.optString("outcome", "") : "";
        String error = j != null ? j.optString("error", "") : "";
        String message = j != null ? j.optString("message", error) : "";
        // a refusal's own words go to the tile (its "message"; an "error" code alone says nothing there)
        String words = j != null ? j.optString("message", "") : "";
        boolean ok = status >= 200 && status < 300 && (j == null || j.optBoolean("starting", false)
                || j.optBoolean("success", j.optBoolean("ok", !j.has("success"))));
        if (ok) return Outcome.confirmed(message.isEmpty() ? "accepted" : message);
        if (error.startsWith("step_up_") || status == 428) return Outcome.reverted(CommandResult.REASON_STEP_UP, error);
        if ("blocked_driving".equals(outcome)) return Outcome.refused(CommandResult.REASON_BLOCKED, words.isEmpty() ? message : words);
        if ("not_supported".equals(outcome) || "auth_required".equals(outcome) || status == 404 || status == 501) {
            return words.isEmpty() ? Outcome.reverted(CommandResult.REASON_UNSUPPORTED, message.isEmpty() ? outcome : message)
                    : Outcome.refused(CommandResult.REASON_UNSUPPORTED, words);
        }
        if ("rate_limited".equals(outcome)) return Outcome.refused(CommandResult.REASON_BUSY, words);
        String hold = j != null ? j.optString("reason", "") : "";
        if ("car_off".equals(hold)) return Outcome.refused(CommandResult.REASON_NEEDS_POWER, words);
        if ("seat_memory_moving".equals(hold)) return Outcome.refused(CommandResult.REASON_MOVING, words);
        if (status == 403) return Outcome.refused(CommandResult.REASON_REFUSED, words);
        return words.isEmpty() ? Outcome.reverted(CommandResult.REASON_FAILED, message.isEmpty() ? "HTTP " + status : message)
                : Outcome.refused(CommandResult.REASON_FAILED, words);
    }

    /** The router's result as an outcome. */
    static Outcome ofRouter(@Nullable com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult r) {
        if (r == null || r.outcome == null) return Outcome.reverted(CommandResult.REASON_FAILED, "no command");
        String m = r.displayMessage != null ? r.displayMessage : "";
        switch (r.outcome) {
            case SUCCESS:
            case ACCEPTED_UNVERIFIED:
                return Outcome.confirmed(m.isEmpty() ? "accepted" : m);
            // the router's display text is for the owner: the tile says it
            case BLOCKED_DRIVING:
                return Outcome.refused(CommandResult.REASON_BLOCKED, m);
            case NOT_SUPPORTED:
            case AUTH_REQUIRED:
                return Outcome.refused(CommandResult.REASON_UNSUPPORTED, m);
            case RATE_LIMITED:
                return Outcome.refused(CommandResult.REASON_BUSY, m);
            case VEHICLE_UNREACHABLE:
                return Outcome.refused(CommandResult.REASON_NOT_CONNECTED, m);
            case REJECTED:
                return Outcome.refused(CommandResult.REASON_REFUSED, m);
            default:
                return m.isEmpty() ? Outcome.reverted(CommandResult.REASON_FAILED, "no result") : Outcome.refused(CommandResult.REASON_FAILED, m);
        }
    }

    // ── the daemon's car ────────────────────────────────────────────────────────────────────────────────────────

    static final Car DAEMON = new Car() {
        @Override
        public double setpointC() {
            com.overdrive.app.automation.value.Value v = com.overdrive.app.automation.Automations.getStateValue(
                    com.overdrive.app.automation.condition.BydEvent.AC_SETPOINT);
            if (v instanceof com.overdrive.app.automation.value.BaseValue) {
                Object raw = ((com.overdrive.app.automation.value.BaseValue<?>) v).getValue();
                if (raw instanceof Number) return ((Number) raw).doubleValue();
            }
            return Double.NaN;
        }

        @Override
        public boolean policyAllows(String id) {
            return com.overdrive.app.policy.OnCarPolicy.allows(com.overdrive.app.policy.OnCarPolicy.HOME, id);
        }

        @Override
        public boolean stepUpBlocks(String gate) {
            if (DebugCarHooks.on()) return false;
            // core treats the launcher as the car screen: exempt, unless someone controls that screen remotely (the rails')
            try {
                return com.overdrive.app.server.StepUpGate.isGated(gate)
                        && com.overdrive.app.server.RemoteDevViewApiHandler.isSessionActive();
            } catch (Throwable unreadable) {
                return false;
            }
        }

        @Override
        public Outcome run(CarControlRoutes.Route route) {
            com.overdrive.app.automation.action.Action a = com.overdrive.app.automation.Automations.getAction(route.action);
            if (a == null) return Outcome.reverted(CommandResult.REASON_UNSUPPORTED, "no action " + route.action);
            com.overdrive.app.automation.AutomationAction call =
                    new com.overdrive.app.automation.AutomationAction(route.action, new java.util.HashMap<>(route.vars));
            DebugCarHooks debug = DebugCarHooks.get();
            boolean fake = debug != null && debug.active();
            if (a instanceof com.overdrive.app.automation.action.ApiAction) {
                com.overdrive.app.automation.action.ApiAction api = (com.overdrive.app.automation.action.ApiAction) a;
                if (fake) {
                    // the emulator's scripted car: the request the action would send, to the scene, never a car
                    String[] req = api.requestOf(call);
                    if (req == null) return Outcome.reverted(CommandResult.REASON_INVALID, "variables");
                    return ofReply(debug.execute(req[0], req[1]).toString());
                }
                return ofReply(api.request(call));
            }
            if (a instanceof com.overdrive.app.automation.action.VehicleControlAction) {
                com.overdrive.app.automation.action.VehicleControlAction vc =
                        (com.overdrive.app.automation.action.VehicleControlAction) a;
                if (fake) {
                    com.overdrive.app.mqtt.VehicleControlCatalog.ControlEntity e = vc.entityOf(call);
                    if (e == null) return Outcome.reverted(CommandResult.REASON_UNSUPPORTED, "no entity");
                    Object payload = route.vars.get("payload");
                    return ofReply(debug.execute(RailsCatalogRoute.PREFIX + e.key,
                            "{\"payload\":" + JSONObject.quote(payload != null ? payload.toString() : "") + "}").toString());
                }
                return ofRouter(vc.run(call));
            }
            return Outcome.reverted(CommandResult.REASON_UNSUPPORTED, "not a vehicle action");
        }

        @Override
        public boolean capable(CarControls.Control c) {
            if (c.getHybrid() && !com.overdrive.app.automation.AutomationCategories.supportsHybridOnlyItemsOnCurrentVehicle()) {
                return false;
            }
            DebugCarHooks debug = DebugCarHooks.get();
            if (debug != null && debug.active()) return debug.controlSupported(c.getId());
            if ("charge_limit".equals(c.getId())) {
                Boolean cap = com.overdrive.app.byd.BydDataCollector.getInstance().isChargeCapSupported();
                if (Boolean.FALSE.equals(cap)) return false;
            }
            // any run of it names its action and entity: a toggle's on, a cycle's second choice, a step's notch or floor
            int sample = c.getKind() == CarControls.Kind.STEP && !c.getRelative() ? c.getMin() : 1;
            CarControlRoutes.Route r = CarControlRoutes.of(c.getId(), sample, Double.NaN);
            if (r == null) return true;
            com.overdrive.app.automation.action.Action a = com.overdrive.app.automation.Automations.getAction(r.action);
            if (a instanceof com.overdrive.app.automation.action.VehicleControlAction) {
                com.overdrive.app.mqtt.VehicleControlCatalog.ControlEntity e =
                        ((com.overdrive.app.automation.action.VehicleControlAction) a).entityOf(
                                new com.overdrive.app.automation.AutomationAction(r.action, new java.util.HashMap<>(r.vars)));
                if (e == null) return false;
                return e.isAvailable(com.overdrive.app.byd.BydDataCollector.getInstance().getData());
            }
            return a != null;
        }
    };

    /** The debug car's path for a catalog entity's command (its rails' rotation uses the same prefix). */
    static final class RailsCatalogRoute {
        static final String PREFIX = "catalog:";

        private RailsCatalogRoute() {}
    }
}
