package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.AppProcesses;
import com.overdrive.app.automation.AutomationCondition;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.automation.value.StringValue;
import com.overdrive.app.automation.value.Value;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * Condition: whether an app is running right now, shown or in the background: "on" while it has a
 * live process, "off" when it has none. Read LIVE from /proc ({@link AppProcesses}) when the
 * condition is evaluated; no value (no rule matches) when the process list cannot be read.
 * CONDITION-ONLY: an app starting or stopping publishes no event.
 *
 * <p>Example: steering key Mode + app running com.example.music == off -> open the app, so the key
 * does not open it again while it is already running.
 */
public class AppRunningCondition extends EventCondition {
    public static final String TYPE = "appRunning";
    static final String PACKAGE = "package";

    private static final AppType PACKAGE_TYPE = new AppType(new Label(PACKAGE, "automation.app_running_package"));

    public AppRunningCondition() {
        super(new Label(TYPE, "automation.app_running"), "automation.app_running_description",
                new EnumType(new Label("state", "automation.state"),
                        new Label("on", "automation.app_running_on"),
                        new Label("off", "automation.app_running_off")));
    }

    @Override
    public boolean canTrigger() { return false; }

    @Override
    public EventData eventData(JSONObject input) {
        JSONObject vars = input.optJSONObject("variables");
        if (vars == null) return null;
        String pkg = vars.optString(PACKAGE, "").trim();
        if (!PACKAGE_TYPE.isValidValue(pkg)) return null;
        Map<String, String> out = new HashMap<>();
        out.put(PACKAGE, pkg);
        return new EventData(TYPE, out);
    }

    @Override
    public AutomationCondition automationCondition(JSONObject input) {
        try {
            EventData e = eventData(input);
            if (e == null) return null;
            String comparator = input.getString("comparator");
            if (!getValue().isValidComparator(comparator)) return null;
            Object value = input.get("value");
            if (!isAcceptableConditionValue(value)) return null;
            return new AutomationCondition(e, comparator, value);
        } catch (Exception ex) {
            return null;
        }
    }

    @Override
    public JSONObject toJson() {
        JSONObject json = getLabel().toJson();
        try {
            json.put("type", "event");
            JSONArray variables = new JSONArray();
            variables.put(PACKAGE_TYPE.toJson());
            json.put("variables", variables);
            json.put("description", getDescription());
            json.put("comparator", getValue().getComparators().toJson());
            json.put("value", getValue().toJson());
        } catch (Exception ignored) { }
        return json;
    }

    /** "on" or "off" for the key's package; null (no value) for a malformed key or an unreadable process list. */
    public static Value liveValue(EventData key) {
        try {
            String pkg = key.getVariables().get(PACKAGE);
            Boolean running = AppProcesses.isRunning(pkg);
            return running == null ? null : new StringValue(running ? "on" : "off");
        } catch (Throwable t) {
            return null;
        }
    }
}
