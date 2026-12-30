package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.AutomationCondition;
import com.overdrive.app.automation.type.AppType;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.automation.value.StringValue;
import com.overdrive.app.automation.value.Value;
import com.overdrive.app.launcher.ClusterCast;
import com.overdrive.app.launcher.ClusterLayouts;
import com.overdrive.app.launcher.ClusterTask;
import com.overdrive.app.launcher.ClusterTaskSnapshot;
import com.overdrive.app.launcher.layout.ClusterLayoutAppOverlay;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Condition: where an app's window is visible right now: "head" (the head-unit screen),
 * "cluster" (the driver cluster) or "none". Read LIVE from the activity task manager
 * (ClusterTaskSnapshot) when the condition is evaluated; no value when it cannot be read.
 * CONDITION-ONLY.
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

    /**
     * "head", "cluster" or "none" for the key's package; null (no value, so no rule matches) when
     * the key is malformed or the task list cannot be read.
     */
    public static Value liveValue(EventData key) {
        String pkg = key.getVariables().get(PACKAGE);
        if (pkg == null) return null;
        String where = where(pkg);
        return where == null ? null : new StringValue(where);
    }

    /** Where [pkg] has a visible window: "head", "cluster" or "none"; null when it cannot be read. */
    public static String where(String pkg) {
        List<ClusterTask> tasks = ClusterTaskSnapshot.read();
        return tasks == null ? null : where(tasks, pkg, clusterDisplays());
    }

    /** Pure: a visible task on display 0 is "head", one on a [cluster] display "cluster". */
    static String where(List<ClusterTask> tasks, String pkg, Set<Integer> cluster) {
        String found = "none";
        for (ClusterTask t : tasks) {
            if (!t.getVisible() || !pkg.equals(t.getPkg())) continue;
            if (t.getDisplayId() == 0) return "head";
            if (cluster.contains(t.getDisplayId())) found = "cluster";
        }
        return found;
    }

    /**
     * The driver-cluster displays: those named fission, the projection's, and a running layout's
     * slots and app overlay. Other displays (OverDrive's own head-unit panes) are not the cluster.
     */
    private static Set<Integer> clusterDisplays() {
        Set<Integer> out = new HashSet<>(ClusterTaskSnapshot.fissionByName());
        out.add(ClusterCast.knownProjectionDisplayId());
        for (ClusterLayouts.InputSlot s : ClusterLayouts.inputSlots()) out.add(s.displayId);
        out.add(ClusterLayoutAppOverlay.currentDisplayId());
        out.removeIf(d -> d == null || d <= 0);
        return out;
    }
}
