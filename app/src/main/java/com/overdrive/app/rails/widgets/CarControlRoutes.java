package com.overdrive.app.rails.widgets;

import androidx.annotation.Nullable;

import com.overdrive.glasskit.car.CarControls;
import com.overdrive.rails.widgets.WidgetsContract;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Car controls (WidgetsContract 8): which automation action each Home control runs, with its variables. The action
 * runs through its own path ({@link CarControlRunner}), so a tile meets every check an automation meets. Pure: tested
 * on the JVM against the automation catalog itself.
 */
final class CarControlRoutes {
    private CarControlRoutes() {}

    /** One control's run: an automation action's id ({@code Actions}), its variables, and the step-up gate it needs. */
    static final class Route {
        final String action;
        final Map<String, Object> vars;
        /** A StepUpGate action (unlock, boot open), or null. */
        @Nullable final String gate;

        Route(String action, Map<String, Object> vars, @Nullable String gate) {
            this.action = action;
            this.vars = vars;
            this.gate = gate;
        }

        @Override
        public String toString() {
            return action + vars + (gate != null ? " gate=" + gate : "");
        }
    }

    /** StepUpGate's names, as the rails' own unlock and boot routes use them. */
    static final String GATE_UNLOCK = com.overdrive.app.auth.StepUpStore.UNLOCK;
    static final String GATE_TRUNK_OPEN = com.overdrive.app.auth.StepUpStore.TRUNK_OPEN;

    /** Whether {@code arg} is one {@code c} takes: a toggle's 1 or 0, a cycle's option, a step's notch or target. */
    static boolean validArg(CarControls.Control c, int arg) {
        switch (c.getKind()) {
            case TAP:
                return arg == 0 || arg == 1;
            case TOGGLE:
                return arg == WidgetsContract.CONTROL_ON || arg == WidgetsContract.CONTROL_OFF;
            case CYCLE:
                return arg >= 0 && arg < c.getOptions().size();
            case STEP:
                if (c.getRelative()) return arg == 1 || arg == -1;
                return arg >= c.getMin() && arg <= c.getMax() && (arg - c.getMin()) % Math.max(1, c.getStep()) == 0;
            default:
                return false;
        }
    }

    /**
     * Control {@code id}'s run with {@code arg}, or null for an id this core doesn't know or an arg it doesn't take.
     * {@code setpointC} is the climate's dial now in °C (NaN unknown): climate on keeps it (22 °C, the route's own
     * default, when it isn't known).
     */
    @Nullable
    static Route of(String id, int arg, double setpointC) {
        CarControls.Control c = CarControls.INSTANCE.of(id);
        if (c == null || !validArg(c, arg)) return null;
        boolean on = arg == WidgetsContract.CONTROL_ON;
        String onOff = on ? "on" : "off";
        String option = c.getKind() == CarControls.Kind.CYCLE ? c.getOptions().get(arg).getValue() : null;
        switch (id) {
            // doors and windows
            case "locks": return on ? r("lock") : gated(GATE_UNLOCK, "unlock");
            case "lock": return r("lock");
            case "unlock": return gated(GATE_UNLOCK, "unlock");
            case "windows_close": return r("windowsAll", "command", "2");
            case "windows_open": return r("windowsAll", "command", "1");
            case "windows_vent": return r("windowsVent");
            case "sunroof": return r("sunroof", "payload", on ? "open" : "close");
            case "sunshade": return r("sunshade", "payload", on ? "open" : "close");
            case "boot": return on ? gated(GATE_TRUNK_OPEN, "tailgate", "action", "open") : r("tailgate", "action", "close");
            case "mirrors": return r("mirror_fold", "payload", onOff);
            case "child_lock": return r("child_lock", "payload", onOff);
            // lights
            case "flash": return r("flash");
            case "find_car": return r("findCar");
            case "hazard": return r("hazard", "payload", onOff);
            case "drl": return r("drl", "payload", onOff);
            case "headlights": return r("headlight_mode", "payload", option);
            case "ambient_light": return r("ambientPower", "state", on ? "100" : "0", "zone", "both");
            // climate
            case "climate":
                return r("setAc", "action", onOff, "temp", climateTemp(setpointC), "remoteDurationMinutes", "20",
                        "autoOffMinutes", "0");
            case "temperature": return r("stepAcTemp", "delta", arg > 0 ? "1" : "-1", "zone", "0");
            case "fan": return r("stepAcFan", "delta", arg > 0 ? "1" : "-1");
            case "climate_auto": return r("acAuto", "action", onOff);
            case "sync": return r("acSync", "action", onOff);
            case "recirculation": return r("recirculation", "mode", onOff);
            case "defrost_front": return r("frontDefrost", "action", onOff);
            case "defrost_rear": return r("rearDefrost", "action", onOff);
            case "steering_heat": return r("steeringHeat", "action", onOff);
            case "air_purifier": return r("airPurify", "action", onOff);
            case "max_cooling": return r("maxCool", "action", onOff);
            case "fan_only": return r("fanOnly", "action", onOff);
            // seats
            case "seat_heat_driver": return r("seat", "type", "heat", "area", "driver", "payload", option);
            case "seat_heat_passenger": return r("seat", "type", "heat", "area", "passenger", "payload", option);
            case "seat_vent_driver": return r("seat", "type", "vent", "area", "driver", "payload", option);
            case "seat_vent_passenger": return r("seat", "type", "vent", "area", "passenger", "payload", option);
            // driving
            case "drive_mode": return r("drive_mode", "payload", option);
            case "powertrain_mode": return r("powertrain_mode", "payload", option);
            case "regen_level": return r("regen_level", "payload", option);
            case "steering_feel": return r("steering_mode", "payload", option);
            // charging
            case "start_charging": return r("startChargingNow");
            case "charge_limit": return r("charge_cap_percent", "payload", arg);
            case "smart_charging": return r("smartCharging", "enabled", on ? "true" : "false");
            case "phone_charger": return r("wireless_charging", "payload", onOff);
            // security
            case "sentry": return r("surveillance", "action", on ? "enable" : "disable");
            default:
                return null;
        }
    }

    /**
     * Climate on at the dial's own setting, to the whole degree the automation's action takes (15..33 °C), else 22 °C
     * (the climate route's own default, which the bar's key gets).
     */
    static Integer climateTemp(double setpointC) {
        if (Double.isNaN(setpointC) || setpointC < 15.0 || setpointC > 33.0) return 22;
        return (int) Math.round(setpointC);
    }

    /** A route to [action] with its variables as name, value pairs (an enum's word as text, a number as an Integer). */
    private static Route r(String action, Object... kv) {
        return new Route(action, vars(kv), null);
    }

    private static Route gated(String gate, String action, Object... kv) {
        return new Route(action, vars(kv), gate);
    }

    private static Map<String, Object> vars(Object... kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
