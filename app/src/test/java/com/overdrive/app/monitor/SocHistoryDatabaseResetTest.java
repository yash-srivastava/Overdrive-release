package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.PerformanceApiHandler;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** "Reset data → SOC history" against a real H2 store: recovery and the reason it reports. */
public class SocHistoryDatabaseResetTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private SocHistoryDatabase database;
    private Object previousInstance;
    private boolean instanceSwapped;

    @After
    public void tearDown() throws Exception {
        if (instanceSwapped) setStatic("instance", previousInstance);
        if (database != null) {
            Connection c = (Connection) get(database, "connection");
            if (c != null && !c.isClosed()) c.close();
        }
    }

    @Test
    public void resetReopensAStoreClosedUnderneathIt() throws Exception {
        database = openStore();
        seedSocRows(5);
        ((Connection) get(database, "connection")).close();

        SocHistoryDatabase.ResetOutcome outcome = database.resetAllWithReason();

        assertEquals(5L, outcome.rowsDeleted);
        assertNull(outcome.errorKey);
        assertEquals(0L, socRows());
    }

    @Test
    public void resetReopensADroppedStore() throws Exception {
        database = openStore();
        seedSocRows(3);
        Connection dropped = (Connection) get(database, "connection");
        set(database, "connection", null);
        dropped.close();

        SocHistoryDatabase.ResetOutcome outcome = database.resetAllWithReason();

        assertEquals(3L, outcome.rowsDeleted);
        assertNull(outcome.errorKey);
        assertEquals(0L, socRows());
    }

    @Test
    public void resetExplainsAStoreThatCannotOpen() throws Exception {
        database = openStore();
        Connection open = (Connection) get(database, "connection");
        set(database, "connection", null);
        open.close();
        set(database, "isRunning", false); // stopped: reconnect() must not reopen

        SocHistoryDatabase.ResetOutcome outcome = database.resetAllWithReason();

        assertEquals(-1L, outcome.rowsDeleted);
        assertEquals(SocHistoryDatabase.RESET_ERROR_UNAVAILABLE, outcome.errorKey);
        assertNull(outcome.errorDetail);
    }

    @Test
    public void resetExplainsAnEarlierMaintenanceThatIsStillUnresolved() throws Exception {
        database = openStore();
        seedSocRows(2);
        // An earlier clear whose outcome cannot be read back (its table check fails).
        set(database, "pendingChargingMaintenanceIntent", maintenanceIntent("clearChargingHistory"));
        execute("DROP TABLE charging_daily");

        SocHistoryDatabase.ResetOutcome outcome = database.resetAllWithReason();

        assertEquals(-1L, outcome.rowsDeleted);
        assertEquals(SocHistoryDatabase.RESET_ERROR_PENDING, outcome.errorKey);
        assertEquals(2L, socRows());
    }

    @Test
    public void resetReportsTheDatabaseErrorWhenTheWipeFails() throws Exception {
        database = openStore();
        seedSocRows(2);
        execute("DROP TABLE acc_events");

        SocHistoryDatabase.ResetOutcome outcome = database.resetAllWithReason();

        assertEquals(-1L, outcome.rowsDeleted);
        assertEquals(SocHistoryDatabase.RESET_ERROR_FAILED, outcome.errorKey);
        assertNotNull(outcome.errorDetail);
        assertTrue(outcome.errorDetail, outcome.errorDetail.toUpperCase().contains("ACC_EVENTS"));
        // One readable line: no newline, statement echo or H2 error code.
        assertFalse(outcome.errorDetail, outcome.errorDetail.contains("\n"));
        assertFalse(outcome.errorDetail, outcome.errorDetail.contains("SQL statement"));
        assertFalse(outcome.errorDetail, outcome.errorDetail.matches(".*\\[\\d+-\\d+]$"));
        assertEquals(2L, socRows());
    }

    @Test
    public void successfulResetClearsAnEarlierFailureReason() throws Exception {
        database = openStore();
        seedSocRows(1);
        set(database, "isRunning", false);
        Connection open = (Connection) get(database, "connection");
        set(database, "connection", null);
        assertEquals(SocHistoryDatabase.RESET_ERROR_UNAVAILABLE,
                database.resetAllWithReason().errorKey);

        set(database, "connection", open);
        SocHistoryDatabase.ResetOutcome outcome = database.resetAllWithReason();

        assertEquals(1L, outcome.rowsDeleted);
        assertNull(outcome.errorKey);
        assertNull(outcome.errorDetail);
    }

    @Test
    public void resetCategoryResponseCarriesTheReason() throws Exception {
        database = openStore();
        swapSingleton(database);
        Connection open = (Connection) get(database, "connection");
        set(database, "connection", null);
        open.close();
        set(database, "isRunning", false);

        JSONObject category = postReset().getJSONObject("results").getJSONObject("socHistory");

        assertFalse(category.getBoolean("success"));
        assertEquals(-1L, category.getLong("rowsDeleted"));
        // No server-i18n catalog on the JVM, so Messages returns the key itself.
        assertEquals(SocHistoryDatabase.RESET_ERROR_UNAVAILABLE, category.getString("error"));
    }

    @Test
    public void successfulResetCategoryResponseHasNoError() throws Exception {
        database = openStore();
        swapSingleton(database);
        seedSocRows(4);

        JSONObject category = postReset().getJSONObject("results").getJSONObject("socHistory");

        assertTrue(category.getBoolean("success"));
        assertEquals(4L, category.getLong("rowsDeleted"));
        assertFalse(category.has("error"));
    }

    // ---- helpers -------------------------------------------------------------------------

    private SocHistoryDatabase openStore() throws Exception {
        File dir = temp.newFolder();
        SocHistoryDatabase db = new SocHistoryDatabase(
                new File(dir, "journal.json"), new File(dir, "soc").getAbsolutePath());
        db.init();
        assertTrue("store failed to open", (Boolean) get(db, "isInitialized"));
        set(db, "isRunning", true); // as after start(), without its recording schedulers
        return db;
    }

    private JSONObject postReset() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(PerformanceApiHandler.handle("POST", "/api/performance/reset",
                "{\"categories\":[\"socHistory\"]}", out));
        String response = new String(out.toByteArray(), StandardCharsets.UTF_8);
        return new JSONObject(response.substring(response.indexOf("\r\n\r\n") + 4));
    }

    private void swapSingleton(SocHistoryDatabase db) throws Exception {
        previousInstance = getStatic("instance");
        setStatic("instance", db);
        instanceSwapped = true;
    }

    private void seedSocRows(int count) throws Exception {
        long now = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            execute("INSERT INTO soc_history (timestamp, soc_percent) VALUES ("
                    + (now - i * 120_000L) + ", 25.0)");
        }
    }

    private long socRows() throws Exception {
        try (Statement s = ((Connection) get(database, "connection")).createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM soc_history")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void execute(String sql) throws Exception {
        try (Statement s = ((Connection) get(database, "connection")).createStatement()) {
            s.execute(sql);
        }
    }

    private static Object maintenanceIntent(String operation) throws Exception {
        Class<?> type = Class.forName(
                "com.overdrive.app.monitor.SocHistoryDatabase$ChargingMaintenanceIntent");
        Constructor<?> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object intent = constructor.newInstance();
        Field field = type.getDeclaredField("operation");
        field.setAccessible(true);
        field.set(intent, operation);
        return intent;
    }

    private static Object get(Object target, String name) throws Exception {
        Field f = SocHistoryDatabase.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = SocHistoryDatabase.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getStatic(String name) throws Exception {
        return get(null, name);
    }

    private static void setStatic(String name, Object value) throws Exception {
        set(null, name, value);
    }
}
