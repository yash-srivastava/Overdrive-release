package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.charging.ChargingCsvExporter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** #2461/#2869: BMS stop-state vocabulary and stop-diagnostics persistence. */
public class SocHistoryDatabaseStopDiagnosticsTest {

    private static final long HOUR = 3_600_000L;
    private static final String[] SOURCES = {"edge-unplug", "v2l-export",
            "v2l-export-callback", "completed-session-barrier", "l1-bms-negative",
            "bms-terminal-callback"};

    private Path journal;
    private Connection connection;
    private SocHistoryDatabase database;

    @Before
    public void setUp() throws Exception {
        journal = Files.createTempFile("stop-diagnostics", ".json");
        Files.deleteIfExists(journal);
        Class.forName("org.h2.Driver");
        connection = DriverManager.getConnection(
                "jdbc:h2:mem:stop-diag-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1",
                "sa", "");
        database = new SocHistoryDatabase(journal.toFile());
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE charging_sessions (id IDENTITY PRIMARY KEY,"
                    + " start_time BIGINT NOT NULL, end_time BIGINT, start_soc REAL NOT NULL,"
                    + " end_soc REAL, energy_added_kwh REAL, peak_power_kw REAL)");
        }
        setField(database, "connection", connection);
        Method create = SocHistoryDatabase.class.getDeclaredMethod("createTables");
        create.setAccessible(true);
        create.invoke(database);
        setField(database, "isInitialized", true);
    }

    @After
    public void tearDown() throws Exception {
        if (connection != null) connection.close();
        Files.deleteIfExists(journal);
        Files.deleteIfExists(Paths.get(journal.toString() + ".tmp"));
    }

    private void insertOpenSession(long start) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute("INSERT INTO charging_sessions (start_time, start_soc)"
                    + " VALUES (" + start + ", 20)");
        }
    }

    private void closeSession(long start) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute("UPDATE charging_sessions SET end_time = " + (start + HOUR)
                    + ", end_soc = 80 WHERE start_time = " + start);
        }
    }

    @Test
    public void everyStopSourceAndNoCodeRoundTripThroughReadersAndCsv()
            throws Exception {
        long base = System.currentTimeMillis() - 30 * HOUR;
        for (int i = 0; i < SOURCES.length; i++) {
            long start = base + i * 3 * HOUR;
            insertOpenSession(start);
            Integer code = "v2l-export".equals(SOURCES[i])
                    ? ChargingStateData.CHARGING_BATTERY_STATE_DISCHARG
                    : "v2l-export-callback".equals(SOURCES[i])
                            ? ChargingStateData.CHARGING_BATTERY_STATE_DISCHARG_CBU
                            : ChargingStateData.CHARGING_BATTERY_STATE_CHARG_FINISH;
            database.recordStopDiagnostics(start, SOURCES[i], code,
                    402.0, -12.5, -5.03);
            closeSession(start);
        }
        long noCodeStart = base + SOURCES.length * 3 * HOUR;
        insertOpenSession(noCodeStart);
        database.recordStopDiagnostics(noCodeStart, "edge-unplug", null,
                null, null, null);
        closeSession(noCodeStart);

        JSONArray rows = database.getChargingSessionsV2RangeStrict(
                0L, Long.MAX_VALUE, 20, 0);
        assertEquals(SOURCES.length + 1, rows.length());
        String csv = ChargingCsvExporter.csv(rows);
        assertTrue(csv.contains("stop_source,last_bms_state,last_bms_state_code,"));
        for (int i = 0; i < SOURCES.length; i++) {
            JSONObject byId = database.getChargingSessionByIdStrict(
                    rows.getJSONObject(SOURCES.length - i).getLong("id"));
            assertEquals(SOURCES[i], byId.getString("stopSource"));
            assertTrue(!byId.isNull("lastBmsStateCode"));
            assertTrue(!byId.isNull("lastBmsStateName"));
            assertEquals(402.0, byId.getDouble("lastPackVoltageV"), 0.001);
            assertEquals(-5.03, byId.getDouble("lastPackPowerKw"), 0.001);
            assertTrue(csv.contains("," + SOURCES[i] + ","));
        }
        JSONObject noCode = rows.getJSONObject(0);
        assertEquals("edge-unplug", noCode.getString("stopSource"));
        assertTrue(noCode.isNull("lastBmsStateCode"));
        assertTrue(noCode.isNull("lastBmsStateName"));
        assertTrue(noCode.isNull("lastPackPowerKw"));
    }

    @Test
    public void stopResumeUnplugKeepsOnlyTheFinalStop() throws Exception {
        long start = System.currentTimeMillis() - HOUR;
        insertOpenSession(start);
        database.recordStopDiagnostics(start, "completed-session-barrier",
                ChargingStateData.CHARGING_BATTERY_STATE_CHARG_FINISH,
                402.0, 0.0, 0.0);
        closeSession(start);

        Method resume = SocHistoryDatabase.class.getDeclaredMethod(
                "tryResumeChargingSession", long.class, double.class);
        resume.setAccessible(true);
        assertTrue((Boolean) resume.invoke(
                database, System.currentTimeMillis(), 80.0));

        database.recordStopDiagnostics(start, "edge-unplug",
                ChargingStateData.CHARGING_BATTERY_STATE_READY,
                401.0, -1.0, -0.4);
        closeSession(start);
        JSONArray rows = database.getChargingSessionsV2RangeStrict(
                0L, Long.MAX_VALUE, 20, 0);
        assertEquals(1, rows.length());
        assertEquals("edge-unplug", rows.getJSONObject(0).getString("stopSource"));
        assertEquals("ready", rows.getJSONObject(0).getString("lastBmsStateName"));
    }

    @Test
    public void terminalCodesMapToStopTokens() {
        assertEquals("finished", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_CHARG_FINISH));
        assertEquals("terminated", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_CHARG_TERMINATE));
        assertEquals("scheduled", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_SCHEDULE));
        assertEquals("timeout", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_TIMEOUT));
    }

    @Test
    public void breakdownCodesMapToFault() {
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_C10));
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_CHARGING_GUN));
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_AC));
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_CHARGER));
    }

    @Test
    public void everyKnownCodeMapsToAToken() {
        assertEquals("ready", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_READY));
        assertEquals("charging", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_CHARGING));
        assertEquals("discharging", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_DISCHARG));
        assertEquals("discharging-cbu", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_DISCHARG_CBU));
        assertEquals("discharge-finished", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_DISCHARG_FINISH));
        assertEquals("idle", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_IDLE));
    }

    @Test
    public void onlyEvidenceStopSourcesAreRecordable() {
        for (String source : SOURCES) {
            assertTrue(source, SocHistoryDatabase.isRecordableStopSource(source));
        }
        org.junit.Assert.assertFalse(
                SocHistoryDatabase.isRecordableStopSource("l2-power-negative"));
        org.junit.Assert.assertFalse(
                SocHistoryDatabase.isRecordableStopSource("l3-not-inferred"));
        org.junit.Assert.assertFalse(
                SocHistoryDatabase.isRecordableStopSource("external-telemetry"));
        org.junit.Assert.assertFalse(SocHistoryDatabase.isRecordableStopSource(""));
        org.junit.Assert.assertFalse(SocHistoryDatabase.isRecordableStopSource(null));
    }

    @Test
    public void noCodeAndUnknownCodesStayEmpty() {
        assertEquals("", SocHistoryDatabase.bmsStopStateName(null));
        assertEquals("", SocHistoryDatabase.bmsStopStateName(99));
    }

    private static void setField(Object target, String name, Object value)
            throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
