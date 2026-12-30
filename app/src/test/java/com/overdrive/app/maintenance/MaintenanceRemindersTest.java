package com.overdrive.app.maintenance;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Calendar;

public class MaintenanceRemindersTest {

    private static JSONObject item(int intervalKm, int intervalMonths,
                                   int lastDoneKm, long lastDoneMs) throws Exception {
        JSONObject item = new JSONObject();
        item.put("name", "Engine oil");
        item.put("intervalKm", intervalKm);
        item.put("intervalMonths", intervalMonths);
        item.put("lastDoneKm", lastDoneKm);
        item.put("lastDoneMs", lastDoneMs);
        return item;
    }

    @Test public void distanceDueSoonAndDue() throws Exception {
        JSONObject item = item(10_000, 0, 40_000, 0);
        assertEquals(50_000, MaintenanceReminders.nextDueKm(item));
        assertEquals(0, MaintenanceReminders.nextDueMs(item));
        assertEquals("ok", MaintenanceReminders.state(item, 49_000, 0));
        assertEquals("soon", MaintenanceReminders.state(item, 49_600, 0));
        assertEquals("due", MaintenanceReminders.state(item, 50_000, 0));
        // Unknown odometer never makes a distance item due.
        assertEquals("ok", MaintenanceReminders.state(item, -1, 0));
    }

    @Test public void dateDueByMonths() throws Exception {
        Calendar lastDone = Calendar.getInstance();
        lastDone.set(2026, Calendar.JANUARY, 31, 12, 0, 0);
        JSONObject item = item(0, 12, -1, lastDone.getTimeInMillis());
        Calendar expected = (Calendar) lastDone.clone();
        expected.set(2027, Calendar.JANUARY, 31, 12, 0, 0);
        assertEquals(expected.getTimeInMillis(), MaintenanceReminders.nextDueMs(item));
        assertEquals(-1, MaintenanceReminders.nextDueKm(item));
        assertEquals("ok", MaintenanceReminders.state(
                item, -1, expected.getTimeInMillis() - 60L * 24 * 3600 * 1000));
        assertEquals("soon", MaintenanceReminders.state(
                item, -1, expected.getTimeInMillis() - 10L * 24 * 3600 * 1000));
        assertEquals("due", MaintenanceReminders.state(
                item, -1, expected.getTimeInMillis()));
    }

    @Test public void whicheverComesFirst() throws Exception {
        long now = System.currentTimeMillis();
        JSONObject item = item(10_000, 12, 40_000, now);
        assertEquals("due", MaintenanceReminders.state(item, 55_000, now));
        assertEquals("ok", MaintenanceReminders.state(item, 41_000, now));
    }

    @Test public void distanceFormattingUsesChosenUnit() {
        assertEquals("50,000 km", MaintenanceReminders.formatDistance(50_000, false));
        assertEquals("31,069 mi", MaintenanceReminders.formatDistance(50_000, true));
    }
}
