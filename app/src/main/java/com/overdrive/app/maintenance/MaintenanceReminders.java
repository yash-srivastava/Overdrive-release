package com.overdrive.app.maintenance;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.notifications.NotificationBus;
import com.overdrive.app.notifications.NotificationEvent;
import com.overdrive.app.server.Messages;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Maintenance reminders by odometer km and/or date (#2737).
 *
 * <p>Items live in their own {@code maintenance} section of the settings
 * file, so config backups include them. With an empty list nothing is
 * started: no checker thread, no notifications, nothing shown. The checker
 * only starts once at least one item exists, and each pass is a no-op
 * unless the odometer moved or the calendar day rolled over, so a parked
 * car gets no extra wake-ups from this feature.
 *
 * <p>Distances are stored in km ({@link BydVehicleData#totalMileageKm} is
 * km on every car) and converted only for display, in the distance unit
 * the driver chose for Trips.
 */
public final class MaintenanceReminders {

    public static final String SECTION = "maintenance";
    public static final String CATEGORY = "vehicle.maintenance.due";

    /** Due-soon window: within this distance or this many days. */
    static final int DUE_SOON_KM = 500;
    static final long DUE_SOON_MS = 30L * 24 * 60 * 60 * 1000;

    private static final DaemonLogger logger = DaemonLogger.getInstance("MaintenanceReminders");
    private static final Object LOCK = new Object();
    private static ScheduledExecutorService checker;
    private static int lastCheckedOdometerKm = Integer.MIN_VALUE;
    private static int lastCheckedDay = -1;

    private MaintenanceReminders() {}

    // ==================== storage ====================

    /** The stored items array (empty when the section is absent). */
    public static JSONArray items() {
        JSONObject section = UnifiedConfigManager.loadConfig().optJSONObject(SECTION);
        JSONArray items = section != null ? section.optJSONArray("items") : null;
        return items != null ? items : new JSONArray();
    }

    /**
     * Validate and persist a full replacement item list. Returns an error
     * message key suffix, or null on success. The notified flag survives a
     * save only when the item's due target is unchanged, so editing an
     * interval re-arms its notification.
     *
     * <p>Every read-change-write of the list holds the class monitor.
     */
    public static synchronized String saveItems(JSONArray incoming) {
        if (incoming == null) return "invalid";
        if (incoming.length() > 50) return "too_many";
        JSONArray previous = items();
        JSONArray cleaned = new JSONArray();
        try {
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject in = incoming.optJSONObject(i);
                if (in == null) return "invalid";
                String name = in.optString("name", "").trim();
                int intervalKm = in.optInt("intervalKm", 0);
                int intervalMonths = in.optInt("intervalMonths", 0);
                int lastDoneKm = in.optInt("lastDoneKm", -1);
                long lastDoneMs = in.optLong("lastDoneMs", 0);
                if (name.isEmpty() || name.length() > 80) return "name";
                if (intervalKm < 0 || intervalKm > 1_000_000
                        || intervalMonths < 0 || intervalMonths > 240) return "interval";
                if (intervalKm == 0 && intervalMonths == 0) return "interval";
                if (intervalKm > 0 && lastDoneKm < 0) return "last_done";
                if (intervalMonths > 0 && lastDoneMs <= 0) return "last_done";
                String id = in.optString("id", "").trim();
                if (id.isEmpty()) id = UUID.randomUUID().toString();
                JSONObject item = new JSONObject();
                item.put("id", id);
                item.put("name", name);
                item.put("intervalKm", intervalKm);
                item.put("intervalMonths", intervalMonths);
                item.put("lastDoneKm", lastDoneKm);
                item.put("lastDoneMs", lastDoneMs);
                JSONObject old = findById(previous, id);
                boolean sameTarget = old != null
                        && nextDueKm(old) == nextDueKm(item)
                        && nextDueMs(old) == nextDueMs(item);
                item.put("notified", sameTarget && old.optBoolean("notified", false));
                cleaned.put(item);
            }
        } catch (Exception e) {
            return "invalid";
        }
        if (!store(cleaned)) return "save_failed";
        if (cleaned.length() > 0) {
            startChecker();
            checkNow();
        }
        return null;
    }

    private static boolean store(JSONArray items) {
        try {
            return UnifiedConfigManager.replaceSection(SECTION, new JSONObject().put("items", items));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Mark one item done at the current odometer/date and re-arm it. Returns an error
     * message key suffix, or null on success.
     */
    public static synchronized String markDone(String id, int odometerKm, long nowMs) {
        try {
            // loadConfig() hands out the shared cached object: change a copy.
            JSONArray items = new JSONArray(items().toString());
            JSONObject item = findById(items, id);
            if (item == null) return "not_found";
            if (item.optInt("intervalKm", 0) > 0) {
                if (odometerKm < 0) return "no_odometer";
                item.put("lastDoneKm", odometerKm);
            }
            if (item.optInt("intervalMonths", 0) > 0) {
                item.put("lastDoneMs", nowMs);
            }
            item.put("notified", false);
            return store(items) ? null : "save_failed";
        } catch (Exception e) {
            return "invalid";
        }
    }

    private static JSONObject findById(JSONArray items, String id) {
        if (id == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) return item;
        }
        return null;
    }

    // ==================== due computation ====================

    /** Next due odometer in km, or -1 when the item has no distance interval. */
    public static int nextDueKm(JSONObject item) {
        int interval = item.optInt("intervalKm", 0);
        int lastDone = item.optInt("lastDoneKm", -1);
        return interval > 0 && lastDone >= 0 ? lastDone + interval : -1;
    }

    /** Next due time in epoch ms, or 0 when the item has no date interval. */
    public static long nextDueMs(JSONObject item) {
        int months = item.optInt("intervalMonths", 0);
        long lastDone = item.optLong("lastDoneMs", 0);
        if (months <= 0 || lastDone <= 0) return 0;
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(lastDone);
        cal.add(Calendar.MONTH, months);
        return cal.getTimeInMillis();
    }

    /** "due", "soon", or "ok" for the given odometer (-1 = unknown) and time. */
    public static String state(JSONObject item, int odometerKm, long nowMs) {
        int dueKm = nextDueKm(item);
        long dueMs = nextDueMs(item);
        boolean due = (dueKm >= 0 && odometerKm >= dueKm)
                || (dueMs > 0 && nowMs >= dueMs);
        if (due) return "due";
        boolean soon = (dueKm >= 0 && odometerKm >= 0 && dueKm - odometerKm <= DUE_SOON_KM)
                || (dueMs > 0 && dueMs - nowMs <= DUE_SOON_MS);
        return soon ? "soon" : "ok";
    }

    /** True when the driver chose miles for Trips. */
    public static boolean miles() {
        JSONObject trips = UnifiedConfigManager.loadConfig().optJSONObject("tripAnalytics");
        return trips != null && "mi".equals(trips.optString("distanceUnit"));
    }

    /** Format a km distance in the driver's chosen unit. */
    public static String formatDistance(int km, boolean miles) {
        if (miles) {
            return String.format(Locale.US, "%,d mi", Math.round(km / 1.609344));
        }
        return String.format(Locale.US, "%,d km", km);
    }

    // ==================== daemon checker ====================

    /**
     * Start the checker when items exist; with an empty list this is a
     * no-op and nothing runs. Safe to call repeatedly (daemon init paths
     * and the API after the first item is added).
     */
    public static void startIfConfigured() {
        try {
            if (items().length() > 0) startChecker();
        } catch (Throwable t) {
            logger.warn("start check failed: " + t.getMessage());
        }
    }

    private static void startChecker() {
        synchronized (LOCK) {
            if (checker != null) return;
            checker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "MaintenanceReminders");
                t.setDaemon(true);
                return t;
            });
            // A cheap in-memory snapshot read; check() itself only does
            // work when the odometer moved or the day changed.
            checker.scheduleWithFixedDelay(MaintenanceReminders::runCheck, 30, 300, TimeUnit.SECONDS);
            logger.info("maintenance checker started");
        }
    }

    /** Check a changed list right away: an item can be due already when it is added. */
    private static void checkNow() {
        synchronized (LOCK) {
            lastCheckedDay = -1;
            if (checker != null) checker.execute(MaintenanceReminders::runCheck);
        }
    }

    private static void runCheck() {
        try {
            check();
        } catch (Throwable t) {
            logger.warn("check failed: " + t.getMessage());
        }
    }

    private static void check() {
        if (items().length() == 0) return;
        BydVehicleData snap = BydDataCollector.getInstance().getData();
        int odometerKm = snap != null ? snap.totalMileageKm : BydVehicleData.UNAVAILABLE;
        long nowMs = System.currentTimeMillis();
        Calendar cal = Calendar.getInstance();
        int day = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR);
        synchronized (LOCK) {
            if (odometerKm == lastCheckedOdometerKm && day == lastCheckedDay) return;
            lastCheckedOdometerKm = odometerKm;
            lastCheckedDay = day;
        }
        for (JSONObject item : takeDue(odometerKm, nowMs)) publishDue(item, odometerKm);
    }

    /** The newly due items, returned only once their sent flags are stored, so none is sent twice. */
    private static synchronized List<JSONObject> takeDue(int odometerKm, long nowMs) {
        List<JSONObject> due = new ArrayList<>();
        try {
            JSONArray items = new JSONArray(items().toString());
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null || item.optBoolean("notified", false)) continue;
                if (!"due".equals(state(item, odometerKm, nowMs))) continue;
                item.put("notified", true);
                due.add(item);
            }
            if (due.isEmpty() || store(items)) return due;
            logger.warn("sent flags not saved, trying again on the next pass");
        } catch (Exception e) {
            logger.warn("reading due items failed: " + e.getMessage());
        }
        synchronized (LOCK) {
            lastCheckedDay = -1;
        }
        return Collections.emptyList();
    }

    private static void publishDue(JSONObject item, int odometerKm) {
        String name = item.optString("name");
        int dueKm = nextDueKm(item);
        String body;
        if (dueKm >= 0 && odometerKm >= dueKm) {
            body = Messages.get("notifications.maintenance_due_km",
                    formatDistance(dueKm, miles()));
        } else {
            body = Messages.get("notifications.maintenance_due_date");
        }
        JSONObject data = new JSONObject();
        try {
            data.put("itemId", item.optString("id"));
            data.put("name", name);
        } catch (Exception ignored) {}
        NotificationBus.get().publish(new NotificationEvent(
                CATEGORY,
                NotificationEvent.Severity.WARN,
                Messages.get("notifications.maintenance_due_title", name),
                body,
                "maintenance-" + item.optString("id"),
                "/maintenance.html",
                data));
        logger.info("maintenance due: " + name);
    }
}
