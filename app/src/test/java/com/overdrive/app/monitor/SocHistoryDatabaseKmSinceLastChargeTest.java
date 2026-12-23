package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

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

/** #2198: odometer persistence, migration of pre-existing rows, and the list/detail field. */
public class SocHistoryDatabaseKmSinceLastChargeTest {

    private static final long HOUR = 3_600_000L;

    private Path journal;
    private Connection connection;
    private SocHistoryDatabase database;

    @Before
    public void setUp() throws Exception {
        journal = Files.createTempFile("km-since-last-charge", ".json");
        Files.deleteIfExists(journal);
        Class.forName("org.h2.Driver");
        connection = DriverManager.getConnection(
                "jdbc:h2:mem:km-since-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        database = new SocHistoryDatabase(journal.toFile());
    }

    @After
    public void tearDown() throws Exception {
        if (connection != null) connection.close();
        Files.deleteIfExists(journal);
        Files.deleteIfExists(Paths.get(journal.toString() + ".tmp"));
    }

    /** A pre-v2 database: the v1 shape with real rows, then the normal schema migration. */
    private void migrateLegacyDatabase(long... starts) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE charging_sessions (id IDENTITY PRIMARY KEY,"
                    + " start_time BIGINT NOT NULL, end_time BIGINT, start_soc REAL NOT NULL,"
                    + " end_soc REAL, energy_added_kwh REAL, peak_power_kw REAL)");
            for (long start : starts) {
                st.execute("INSERT INTO charging_sessions (start_time, end_time, start_soc,"
                        + " end_soc, energy_added_kwh, peak_power_kw) VALUES ("
                        + start + ", " + (start + HOUR) + ", 20, 80, 30, 7)");
            }
        }
        setField(database, "connection", connection);
        Method create = SocHistoryDatabase.class.getDeclaredMethod("createTables");
        create.setAccessible(true);
        create.invoke(database);
        setField(database, "isInitialized", true);
    }

    private void setOdometer(long start, int startKm, int endKm) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute("UPDATE charging_sessions SET start_odometer_km = " + startKm
                    + ", end_odometer_km = " + endKm + " WHERE start_time = " + start);
        }
    }

    @Test
    public void migratedLegacyRowsReadAsUnknownNotZero() throws Exception {
        long t = System.currentTimeMillis() - 10 * HOUR;
        migrateLegacyDatabase(t, t + 3 * HOUR);

        JSONArray rows = database.getChargingSessionsV2RangeStrict(0L, Long.MAX_VALUE, 20, 0);
        assertEquals(2, rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            assertTrue(row.has("kmSinceLastCharge"));
            assertTrue(row.isNull("kmSinceLastCharge"));
            assertTrue(row.isNull("startOdometerKm"));
        }
    }

    @Test
    public void listComputesDistanceFromThePreviousSessionAcrossPages() throws Exception {
        long t = System.currentTimeMillis() - 20 * HOUR;
        long a = t, b = t + 4 * HOUR, c = t + 8 * HOUR, d = t + 12 * HOUR;
        migrateLegacyDatabase(a, b, c, d);
        setOdometer(a, 10_000, 10_000);  // first recorded charge
        setOdometer(b, 10_120, -1);      // no end reading: previous start used next
        setOdometer(c, 10_300, 10_300);
        setOdometer(d, -1, -1);          // odometer never captured

        JSONArray all = database.getChargingSessionsV2RangeStrict(0L, Long.MAX_VALUE, 20, 0);
        assertEquals(4, all.length());
        assertTrue(all.getJSONObject(0).isNull("kmSinceLastCharge"));   // d
        assertEquals(180, all.getJSONObject(1).getInt("kmSinceLastCharge")); // c - b
        assertEquals(120, all.getJSONObject(2).getInt("kmSinceLastCharge")); // b - a
        assertTrue(all.getJSONObject(3).isNull("kmSinceLastCharge"));   // a: first

        // The predecessor of a page's oldest row sits on the next page.
        JSONArray page = database.getChargingSessionsV2RangeStrict(0L, Long.MAX_VALUE, 1, 1);
        assertEquals(1, page.length());
        assertEquals(c, page.getJSONObject(0).getLong("startTime"));
        assertEquals(180, page.getJSONObject(0).getInt("kmSinceLastCharge"));

        // ...and outside a date-range filter.
        JSONArray range = database.getChargingSessionsV2RangeStrict(b, b, 20, 0);
        assertEquals(1, range.length());
        assertEquals(120, range.getJSONObject(0).getInt("kmSinceLastCharge"));

        long idC = all.getJSONObject(1).getLong("id");
        assertEquals(180, database.getChargingSessionByIdStrict(idC).getInt("kmSinceLastCharge"));
    }

    @Test
    public void implausibleOrBackwardsGapsAreHidden() throws Exception {
        long t = System.currentTimeMillis() - 20 * HOUR;
        long a = t, b = t + 4 * HOUR, c = t + 8 * HOUR;
        migrateLegacyDatabase(a, b, c);
        setOdometer(a, 10_000, 10_000);
        setOdometer(b, 9_500, 9_500);     // odometer went backwards
        setOdometer(c, 20_000, 20_000);   // 10,500 km gap: missed charges

        JSONArray all = database.getChargingSessionsV2RangeStrict(0L, Long.MAX_VALUE, 20, 0);
        for (int i = 0; i < all.length(); i++) {
            assertTrue(all.getJSONObject(i).isNull("kmSinceLastCharge"));
        }
    }

    @Test
    public void endOdometerColumnIsPartOfTheMigration() throws Exception {
        migrateLegacyDatabase();
        try (Statement st = connection.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE"
                             + " UPPER(TABLE_NAME) = 'CHARGING_SESSIONS'"
                             + " AND UPPER(COLUMN_NAME) = 'END_ODOMETER_KM'")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private int odometer(long start, String column) throws Exception {
        try (Statement st = connection.createStatement();
             java.sql.ResultSet rs = st.executeQuery(
                     "SELECT " + column + " FROM charging_sessions WHERE start_time = " + start)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static com.overdrive.app.trips.TripOdometers trips(double... timeThenKm) {
        java.util.List<double[]> readings = new java.util.ArrayList<>();
        for (int i = 0; i < timeThenKm.length; i += 2) {
            readings.add(new double[] {timeThenKm[i], timeThenKm[i + 1]});
        }
        return new com.overdrive.app.trips.TripOdometers(readings);
    }

    /** #2598: a miles car's older sessions said 930 and 958 "km"; the one after the update says 1574. */
    @Test
    public void sessionsSavedInMilesBecomeKmOnceAndTheDistancesFollow() throws Exception {
        long t = System.currentTimeMillis() - 40 * HOUR;
        long a = t, b = t + 10 * HOUR, c = t + 20 * HOUR, d = t + 30 * HOUR;
        migrateLegacyDatabase(a, b, c, d);
        setOdometer(a, 930, 930);
        setOdometer(b, 958, -1);
        setOdometer(c, 1574, 1574);
        setOdometer(d, -1, -1);
        com.overdrive.app.trips.TripOdometers trips =
                trips(a - HOUR, 1496.7, b - HOUR, 1541.7, c - HOUR, 1573.9);

        assertEquals(2, database.repairMilesChargeOdometers(trips));
        assertEquals(1497, odometer(a, "start_odometer_km"));
        assertEquals(1497, odometer(a, "end_odometer_km"));
        assertEquals(1542, odometer(b, "start_odometer_km"));
        assertEquals(-1, odometer(b, "end_odometer_km"));
        assertEquals(1574, odometer(c, "start_odometer_km"));
        assertEquals(-1, odometer(d, "start_odometer_km"));

        JSONArray rows = database.getChargingSessionsV2RangeStrict(0L, Long.MAX_VALUE, 20, 0);
        assertEquals(32, rows.getJSONObject(1).getInt("kmSinceLastCharge")); // c - b, not 616
        assertEquals(45, rows.getJSONObject(2).getInt("kmSinceLastCharge")); // b - a, not 28

        // Once per database.
        setOdometer(a, 930, 930);
        assertEquals(-1, database.repairMilesChargeOdometers(trips));
        assertEquals(930, odometer(a, "start_odometer_km"));
    }

    @Test
    public void withoutTripsTheRepairWaitsForAStartThatHasThem() throws Exception {
        long a = System.currentTimeMillis() - 10 * HOUR;
        migrateLegacyDatabase(a);
        setOdometer(a, 978, 978);
        assertEquals(-1, database.repairMilesChargeOdometers(trips()));
        assertEquals(978, odometer(a, "start_odometer_km"));
        assertEquals(1, database.repairMilesChargeOdometers(trips(a - HOUR, 1573.9)));
        assertEquals(1574, odometer(a, "start_odometer_km"));
    }

    @Test
    public void tripsThatAreReadyFirstAreKeptUntilTheDatabaseOpens() throws Exception {
        long a = System.currentTimeMillis() - 10 * HOUR;
        assertEquals(-1, database.repairMilesChargeOdometers(trips(a - HOUR, 1573.9)));
        Field waiting = SocHistoryDatabase.class.getDeclaredField("waitingOdometerRepair");
        waiting.setAccessible(true);
        assertTrue(waiting.get(database) != null);
        migrateLegacyDatabase(a);
        setOdometer(a, 978, 978);
        assertEquals(1, database.repairMilesChargeOdometers(
                (com.overdrive.app.trips.TripOdometers) waiting.get(database)));
        assertTrue(waiting.get(database) == null);
        assertEquals(1574, odometer(a, "start_odometer_km"));
    }
}
