package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.AutomationCondition;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.automation.value.StringValue;
import com.overdrive.app.automation.value.Value;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Condition: where an app's window is visible right now: "head" (the head-unit screen),
 * "cluster" (any other display, i.e. the driver cluster) or "none". Read LIVE from the
 * activity task manager (getAllStackInfos: visible stacks and their top activity) when the
 * condition is evaluated; CONDITION-ONLY.
 *
 * <p>Example: app window com.example.phone != none -> send the app a "scroll up" command, so a
 * key scrolls the app's list only while the app is shown.
 */
public class AppWindowCondition extends EventCondition {
    public static final String TYPE = "appWindow";
    static final String PACKAGE = "package";

    private static final AppType PACKAGE_TYPE = new AppType(new Label(PACKAGE, "automation.app_window_package"));

    public AppWindowCondition() {
        super(new Label(TYPE, "automation.app_window"), "automation.app_window_description",
                new EnumType(new Label("state", "automation.state"),
                        new Label("none", "automation.app_window_none"),
                        new Label("head", "automation.app_window_head"),
                        new Label("cluster", "automation.app_window_cluster")));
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

    /** "head", "cluster" or "none" for the key's package; null only when the key is malformed. */
    public static Value liveValue(EventData key) {
        String pkg = key.getVariables().get(PACKAGE);
        if (pkg == null) return null;
        return new StringValue(where(pkg));
    }

    /** Where [pkg] has a visible window: "head", "cluster" or "none" (also when the query fails). */
    public static String where(String pkg) {
        try {
            Object svc = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            Object result;
            try { result = svc.getClass().getMethod("getAllStackInfos").invoke(svc); }
            catch (NoSuchMethodException e) { result = svc.getClass().getMethod("getAllRootTaskInfos").invoke(svc); }
            String found = "none";
            for (Object si : (List<?>) result) {
                Class<?> k = si.getClass();
                boolean visible;
                try { visible = k.getField("visible").getBoolean(si); } catch (NoSuchFieldException e) { visible = true; }
                if (!visible) continue;
                Object top = k.getField("topActivity").get(si);
                if (!(top instanceof android.content.ComponentName)) continue;
                if (!pkg.equals(((android.content.ComponentName) top).getPackageName())) continue;
                int display = k.getField("displayId").getInt(si);
                if (display == 0) return "head";
                found = "cluster";
            }
            return found;
        } catch (Throwable t) {
            return "none";
        }
    }
}
