package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.logging.DaemonLogger;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SocHistoryDatabaseLiveChargeTest {
    private static final long HOUR = 3_600_000L;

    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private Connection connection;
    private SocHistoryDatabase database;
    private final List<String> prepared = new ArrayList<>();
    private final long start = System.currentTimeMillis() - HOUR;

    private static DaemonLogger.Config previousConfig;

    @BeforeClass
    public static void disableAndroidLogging() {
        previousConfig = DaemonLogger.getConfig();
        DaemonLogger.configure(DaemonLogger.Config.defaults()
                .withConsoleLog(false).withFileLog(false).withStdoutLog(false));
    }

    @AfterClass
    public static void restoreLogging() {
        DaemonLogger.configure(previousConfig);
    }

    @Before
    public void setUp() throws Exception {
        database = new SocHistoryDatabase(
                new java.io.File(folder.getRoot(), "lifecycle.json"),
                new java.io.File(folder.getRoot(), "soc").getPath());
        connection = DriverManager.getConnection("jdbc:h2:mem:live-charge-" + System.nanoTime());
        set("connection", connection);
        Method migrate = SocHistoryDatabase.class.getDeclaredMethod("createTables");
        migrate.setAccessible(true);
        migrate.invoke(database);
        set("isInitialized", true);
        set("connection", counted());
    }

    @After
    public void closeConnection() throws Exception {
        if (connection != null) connection.close();
    }

    @Test
    public void keepsFreshPeakAndPoisonVerdictWithoutHistoryAggregates() throws Exception {
        insertSession(start - 2 * HOUR, true, 1_000);
        insertSession(start, false, 1_130);
        set("wasCharging", true);
        set("chargingStartTime", start);
        set("physicalChargingStateKnown", true);
        set("physicalChargingNow", true);
        set("chargingLiveEnrichmentAllowed", true);
        set("chargingGunState", 2);
        insertSample(0, 7);
        insertSample(12_000, 9);
        insertSample(24_000, 0);
        insertSample(36_000, 501);

        JSONObject first = database.getLatestChargingSessionForLiveDisplay(7);
        assertEquals(9.0, first.getDouble("peakPower"), 0.0);
        assertEquals("unknown", first.getString("powerDataQuality"));
        assertTrue(first.getBoolean("chargingNow"));
        assertEquals(1, count("SELECT MAX(power_kw)"));
        assertEquals(0, count("SELECT AVG(power_kw)"));
        assertEquals(0, count("SELECT start_time, start_odometer_km,"));

        insertSample(48_000, 31);
        prepared.clear();
        JSONObject live = database.getLatestChargingSessionForLiveDisplay(7);
        assertEquals(31.0, live.getDouble("peakPower"), 0.0);
        assertFalse(live.getBoolean("isDc"));
        assertEquals("poisoned", live.getString("powerDataQuality"));
        assertEquals(1, count("SELECT MAX(power_kw)"));
        assertEquals(0, count("SELECT AVG(power_kw)"));
        assertEquals(0, count("SELECT start_time, start_odometer_km,"));

        prepared.clear();
        JSONObject full = database.getChargingSessionsV2Strict(7, 1, 0).getJSONObject(0);
        assertEquals((7.0 + 9.0 + 31.0) / 3.0, full.getDouble("avgPower"), 1e-5);
        assertEquals(130, full.getInt("kmSinceLastCharge"));
        assertEquals(1, count("SELECT MAX(power_kw)"));
        assertEquals(1, count("SELECT AVG(power_kw)"));
        assertEquals(1, count("SELECT start_time, start_odometer_km,"));
        long id = full.getLong("id");
        assertEquals(130, database.getChargingSessionByIdStrict(id).getInt("kmSinceLastCharge"));
        assertEquals(full.getDouble("avgPower"),
                database.getChargingSessionByIdStrict(id).getDouble("avgPower"), 0.0);
        full.remove("avgPower");
        full.remove("kmSinceLastCharge");
        live.remove("avgPower");
        full.remove("durationMinutes");
        live.remove("durationMinutes");
        assertSameFields(full, live);
    }

    private static void assertSameFields(JSONObject full, JSONObject live) throws Exception {
        assertEquals(full.length(), live.length());
        java.util.Iterator<String> keys = full.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (full.get(key) instanceof JSONObject) {
                assertSameFields(full.getJSONObject(key), live.getJSONObject(key));
            } else {
                assertEquals(key, full.get(key), live.get(key));
            }
        }
    }

    @Test
    public void keepsNewestRowSelectionAndExistingEmptyBehavior() throws Exception {
        insertSession(start - 8 * 24 * HOUR, false, 500);
        assertNull(database.getLatestChargingSessionForLiveDisplay(7));

        insertSession(start + 1_000, true, 1_001);
        insertSession(start, false, 1_000);
        set("wasCharging", true);
        set("chargingStartTime", start);
        JSONObject newest = database.getLatestChargingSessionForLiveDisplay(7);
        assertEquals(start + 1_000, newest.getLong("startTime"));
        assertFalse(newest.getBoolean("inProgress"));
        assertFalse(newest.has("kmSinceLastCharge"));
        assertEquals(start + 1_000,
                database.getChargingSessionsV2(7, 1, 0).getJSONObject(0).getLong("startTime"));

        connection.close();
        assertNull(database.getLatestChargingSessionForLiveDisplay(7));
        assertEquals(0, database.getChargingSessionsV2(7, 1, 0).length());
    }

    private void insertSession(long time, boolean closed, int km) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute("INSERT INTO charging_sessions (start_time, end_time, start_soc, start_odometer_km,"
                    + " end_odometer_km) VALUES (" + time + ", " + (closed ? time + 900 : "NULL")
                    + ", 34, " + km + ", " + km + ")");
        }
    }

    private void insertSample(long offset, int kw) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute("INSERT INTO charging_power_samples (session_start_time, t, power_kw)"
                    + " VALUES (" + start + ", " + (start + offset) + ", " + kw + ")");
        }
    }

    private long count(String prefix) {
        return prepared.stream().filter(sql -> sql.startsWith(prefix)).count();
    }

    private void set(String name, Object value) throws Exception {
        Field field = SocHistoryDatabase.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(database, value);
    }

    private Connection counted() {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement")) prepared.add((String) args[0]);
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
