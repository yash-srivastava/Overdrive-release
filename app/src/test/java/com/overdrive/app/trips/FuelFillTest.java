package com.overdrive.app.trips;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;

/** Fuel fills: parsing, the price they give a trip, and repricing the trips they cover. */
public class FuelFillTest {
    private static final double EPS = 0.0001;
    private static final long HOUR = 3_600_000L;
    private DaemonLogger.Config previousLogging;
    private Connection connection;
    private TripDatabase database;
    private long start;

    @Before
    public void openInMemoryStore() throws Exception {
        previousLogging = DaemonLogger.getConfig();
        DaemonLogger.configure(DaemonLogger.Config.defaults()
                .withConsoleLog(false).withFileLog(false).withStdoutLog(false));
        connection = DriverManager.getConnection("jdbc:h2:mem:", "sa", "");
        database = new TripDatabase();
        Field field = TripDatabase.class.getDeclaredField("connection");
        field.setAccessible(true);
        field.set(database, connection);
        Method createTables = TripDatabase.class.getDeclaredMethod("createTables");
        createTables.setAccessible(true);
        createTables.invoke(database);
        Calendar date = Calendar.getInstance(Locale.US);
        date.clear();
        date.set(2026, Calendar.MARCH, 11, 9, 0);
        start = date.getTimeInMillis();
    }

    @After
    public void closeInMemoryStore() throws Exception {
        try {
            if (connection != null) connection.close();
        } finally {
            if (previousLogging != null) DaemonLogger.configure(previousLogging);
        }
    }

    @Test
    public void parseChecksEachFieldAndDefaultsTheTimeToNow() throws Exception {
        long now = start;
        FuelFill fill = new FuelFill();
        assertNull(FuelFill.parse(new JSONObject().put("litres", 40).put("totalCost", 120), now, "NZ$", fill));
        assertEquals(now, fill.filledAt);
        assertEquals(3.0, fill.pricePerL(), EPS);
        assertEquals("NZ$", fill.currency);
        assertFalse(fill.fullTank);
        assertTrue(fill.toJson().isNull("odometerKm"));

        JSONObject[] bad = {
                new JSONObject().put("totalCost", 120),
                new JSONObject().put("litres", 0).put("totalCost", 120),
                new JSONObject().put("litres", 501).put("totalCost", 120),
                new JSONObject().put("litres", 40),
                new JSONObject().put("litres", 40).put("totalCost", -1),
                new JSONObject().put("litres", 40).put("totalCost", 120).put("filledAt", now + HOUR),
                new JSONObject().put("litres", 40).put("totalCost", 120).put("filledAt", 1_700_000_000L),
                new JSONObject().put("litres", 40).put("totalCost", 120).put("odometerKm", -5),
                // 0.01 L for 99,999 is millions a litre: over the fuel price setting's own ceiling
                new JSONObject().put("litres", 0.01).put("totalCost", 99_999),
        };
        for (JSONObject body : bad) assertNotNull(body.toString(), FuelFill.parse(body, now, "", new FuelFill()));

        FuelFill full = new FuelFill();
        assertNull(FuelFill.parse(new JSONObject().put("litres", 50).put("totalCost", 140)
                .put("filledAt", now - HOUR).put("odometerKm", 12345).put("fullTank", true), now, "", full));
        assertEquals(now - HOUR, full.filledAt);
        assertEquals(12345, full.toJson().getDouble("odometerKm"), EPS);
        assertTrue(full.fullTank);
    }

    @Test
    public void tripsAreCostedAtTheFillTheyStartedOnInTheSameCurrency() {
        TripConfig config = new TripConfig();
        config.setCurrency("NZ$");
        config.setFuelPricePerL(2.5);
        assertEquals(2.5, TripPricing.fuelPricePerL(config, null), EPS);
        FuelFill fill = fill(start, 40, 120, "NZ$");
        assertEquals(3.0, TripPricing.fuelPricePerL(config, fill), EPS);
        fill.currency = "A$";
        assertEquals(2.5, TripPricing.fuelPricePerL(config, fill), EPS);

        TripRecord trip = phevTrip(start + HOUR, 10, 2.5);
        // pricing works litres out from the car's fuel counter
        trip.fuelConStart = 100;
        trip.fuelConEnd = 110;
        fill.currency = "NZ$";
        TripPricing.apply(trip, 0, config, null, fill);
        assertEquals(3.0, trip.fuelPricePerL, EPS);
        assertEquals(30.0, trip.fuelCost, EPS);
    }

    @Test
    public void addingAFillRepricesTheTripsUntilTheNextFillAndTheirTotals() throws Exception {
        TripRecord before = phevTrip(start - HOUR, 10, 2.5);
        TripRecord covered = phevTrip(start + HOUR, 10, 2.5);
        TripRecord later = phevTrip(start + 5 * HOUR, 10, 2.5);
        TripRecord otherCurrency = phevTrip(start + 2 * HOUR, 10, 2.5);
        otherCurrency.currency = "A$";
        for (TripRecord t : new TripRecord[]{before, covered, later, otherCurrency}) {
            t.id = database.insertTrip(t);
            database.updateWeeklyRollup(t);
            database.updateMonthlyRollup(t);
        }
        double weekBefore = database.getRecentWeeklyRollups(1).get(0).totalCost;

        assertNotNull(database.addFuelFill(fill(start + 4 * HOUR, 40, 140, "NZ$")));
        FuelFill first = database.addFuelFill(fill(start, 40, 120, "NZ$"));
        assertNotNull(first);
        assertTrue(first.id > 0);

        assertEquals(25.0, database.getTrip(before.id).fuelCost, EPS);
        assertEquals(30.0, database.getTrip(covered.id).fuelCost, EPS);
        assertEquals(3.0, database.getTrip(covered.id).fuelPricePerL, EPS);
        assertEquals(35.0, database.getTrip(covered.id).tripCost, EPS);
        assertEquals(35.0, database.getTrip(later.id).fuelCost, EPS);
        assertEquals(25.0, database.getTrip(otherCurrency.id).fuelCost, EPS);
        // covered +5, later +10
        assertEquals(weekBefore + 15, database.getRecentWeeklyRollups(1).get(0).totalCost, EPS);
        assertEquals(3.0, database.getFuelFillAt(start + HOUR).pricePerL(), EPS);
        assertNull(database.getFuelFillAt(start - 1));

        List<FuelFill> fills = database.getFuelFills(10);
        assertEquals(2, fills.size());
        assertEquals(start + 4 * HOUR, fills.get(0).filledAt);

        // deleting the first fill puts its trips back on the configured price
        assertNotNull(database.deleteFuelFill(first.id, 2.0, "NZ$"));
        assertEquals(20.0, database.getTrip(covered.id).fuelCost, EPS);
        assertEquals(35.0, database.getTrip(later.id).fuelCost, EPS);
        assertNull(database.deleteFuelFill(first.id, 2.0, "NZ$"));
        assertEquals(1, database.getFuelFills(10).size());
    }

    @Test
    public void resetDataDropsTheFillACurrentTripWasPricedAt() {
        assertNotNull(database.addFuelFill(fill(start, 40, 120, "NZ$")));
        long generation = database.getFuelFillsGen();

        assertTrue(database.resetAll() >= 1);

        assertTrue("a cached fill must be looked up again after Reset Data",
                database.getFuelFillsGen() > generation);
        assertNull(database.getFuelFillAt(start + HOUR));
    }

    @Test
    public void aStoredFillIsReportedSavedWhenRepricingItsTripsFails() throws Exception {
        // with no trips table the repricing step throws after the fill row is written
        try (Statement drop = connection.createStatement()) {
            drop.execute("DROP TABLE trips");
        }

        FuelFill saved = database.addFuelFill(fill(start, 40, 120, "NZ$"));

        assertNotNull("a stored fill reported as failed gets added a second time", saved);
        assertTrue(saved.id > 0);
        assertEquals(1, database.getFuelFills(10).size());

        FuelFill deleted = database.deleteFuelFill(saved.id, 2.0, "NZ$");

        assertNotNull(deleted);
        assertEquals(0, database.getFuelFills(10).size());
    }

    private static FuelFill fill(long at, double litres, double total, String currency) {
        FuelFill f = new FuelFill();
        f.filledAt = at;
        f.litres = litres;
        f.totalCost = total;
        f.currency = currency;
        return f;
    }

    private static TripRecord phevTrip(long at, double litres, double pricePerL) {
        TripRecord t = new TripRecord();
        t.startTime = at;
        t.endTime = at + 600_000;
        t.durationSeconds = 600;
        t.distanceKm = 12;
        t.isPhev = true;
        t.litresUsed = litres;
        t.fuelPricePerL = pricePerL;
        t.fuelCost = litres * pricePerL;
        t.electricCost = 5;
        t.tripCost = t.fuelCost + t.electricCost;
        t.currency = "NZ$";
        t.microMomentsJson = "[]";
        return t;
    }
}
