package com.overdrive.app.server;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.maintenance.MaintenanceReminders;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.OutputStream;

/**
 * Maintenance reminders API (#2737).
 *
 * <ul>
 *   <li>{@code GET  /api/maintenance} — items with computed due state,
 *       current odometer (km) and the driver's distance unit</li>
 *   <li>{@code POST /api/maintenance} — replace the item list
 *       ({@code {items: [...]}}); distances in km</li>
 *   <li>{@code POST /api/maintenance/done} — {@code {id}} mark done at the
 *       current odometer/date</li>
 * </ul>
 */
public final class MaintenanceApiHandler {

    private MaintenanceApiHandler() {}

    public static boolean handle(String method, String path, String body, OutputStream out)
            throws Exception {
        String pathOnly = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;
        if (pathOnly.equals("/api/maintenance") && "GET".equals(method)) {
            sendState(out);
            return true;
        }
        if (pathOnly.equals("/api/maintenance") && "POST".equals(method)) {
            JSONObject incoming = parse(body);
            JSONArray items = incoming != null ? incoming.optJSONArray("items") : null;
            String error = MaintenanceReminders.saveItems(items);
            if (error != null) {
                HttpResponse.sendJsonError(out,
                        Messages.get("errors.maintenance_" + error));
                return true;
            }
            sendState(out);
            return true;
        }
        if (pathOnly.equals("/api/maintenance/done") && "POST".equals(method)) {
            JSONObject incoming = parse(body);
            String id = incoming != null ? incoming.optString("id", "") : "";
            String error = MaintenanceReminders.markDone(
                    id, odometerKm(), System.currentTimeMillis());
            if (error != null) {
                HttpResponse.sendJsonError(out,
                        Messages.get("errors.maintenance_" + error));
                return true;
            }
            sendState(out);
            return true;
        }
        return false;
    }

    private static JSONObject parse(String body) {
        if (body == null || body.isEmpty()) return null;
        try {
            Object value = new JSONTokener(body).nextValue();
            return value instanceof JSONObject ? (JSONObject) value : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static int odometerKm() {
        BydVehicleData snap = BydDataCollector.getInstance().getData();
        return snap != null ? snap.totalMileageKm : BydVehicleData.UNAVAILABLE;
    }

    private static void sendState(OutputStream out) throws Exception {
        int odometerKm = odometerKm();
        long nowMs = System.currentTimeMillis();
        JSONArray stored = MaintenanceReminders.items();
        JSONArray items = new JSONArray();
        for (int i = 0; i < stored.length(); i++) {
            JSONObject item = stored.optJSONObject(i);
            if (item == null) continue;
            JSONObject view = new JSONObject(item.toString());
            view.put("nextDueKm", MaintenanceReminders.nextDueKm(item));
            view.put("nextDueMs", MaintenanceReminders.nextDueMs(item));
            view.put("state", MaintenanceReminders.state(item, odometerKm, nowMs));
            items.put(view);
        }
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("items", items);
        response.put("odometerKm", odometerKm);
        response.put("distanceUnit", MaintenanceReminders.miles() ? "mi" : "km");
        HttpResponse.sendJson(out, response.toString());
    }
}
