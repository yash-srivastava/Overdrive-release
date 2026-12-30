package com.overdrive.app.trips;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TripApiHandlerTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void idRoutesShareLookupAndPreserveMissingRecordStatus() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        String[][] routes = {
                {"GET", ""}, {"DELETE", ""}, {"GET", "/telemetry"},
                {"GET", "/gps"}, {"GET", "/similar"}, {"POST", "/rescore"}
        };
        for (String[] route : routes) {
            manager.database = null;
            manager.databaseReads = 0;
            String uri = "/api/trips/0042" + route[1] + "?days=7";
            assertStatus(handler, uri, route[0], 500);
            assertEquals(1, manager.databaseReads);

            manager.database = new TrackingDatabase();
            manager.databaseReads = 0;
            assertStatus(handler, uri, route[0], 404);
            assertEquals(1, manager.databaseReads);
            assertEquals(1, manager.database.tripReads);
            assertEquals(42L, manager.database.lastId);
        }
    }

    @Test
    public void unsupportedRoutesKeepTheirStatusAndSkipDatabaseLookup() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        String[][] routes = {
                {"POST", "/42"}, {"DELETE", "/42/telemetry"}, {"POST", "/42/gps"},
                {"GET", "/42/rescore"}, {"POST", "/42/similar"}, {"GET", "/42/other"},
                {"GET", "/42/"}, {"GET", "/-42"}, {"GET", "/abc"},
                {"POST", "/bootstrap"}, {"DELETE", "/config"}, {"GET", "/recover"},
                {"POST", "/recover/status"}, {"POST", "/"}, {"get", "/42"}
        };
        for (String[] route : routes) {
            assertStatus(handler, "/api/trips" + route[1], route[0], 404);
        }
        assertStatus(handler, "/api/trips/range/calibration", "GET", 405);
        assertStatus(handler, "/api/trips/42", null, 404);
        String overflow = "/api/trips/9223372036854775808";
        assertStatus(handler, overflow, "GET", 500);
        assertStatus(handler, overflow, "POST", 500);
        assertStatus(handler, overflow + "/gps", "GET", 500);
        assertStatus(handler, overflow + "/gps", "POST", 404);
        assertEquals(0, manager.databaseReads);
    }

    @Test
    public void queryParametersStillMergeBeforeDispatch() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        Map<String, String> params = new HashMap<>();
        params.put("days", "30");
        params.put("offset", "5");
        JSONObject response = handler.handleRequest("/api/trips/?days=7&limit=20", "GET", params, null);
        assertEquals(500, response.getInt("_status"));
        assertEquals("7", params.get("days"));
        assertEquals("20", params.get("limit"));
        assertEquals("5", params.get("offset"));
    }

    @Test
    public void telemetryAndGpsKeepDistinctPayloadsAndMissingFileStatus() throws Exception {
        TrackingManager manager = new TrackingManager();
        manager.database = new TrackingDatabase();
        TripRecord trip = new TripRecord();
        manager.database.trip = trip;
        TripApiHandler handler = new TripApiHandler(manager);
        String path = "/api/trips/42";
        for (String suffix : new String[]{"/telemetry", "/gps"}) {
            assertStatus(handler, path + suffix, "GET", 410);
        }
        trip.telemetryFilePath = new File(temp.getRoot(), "missing.jsonl.gz").getPath();
        for (String suffix : new String[]{"/telemetry", "/gps"}) {
            assertStatus(handler, path + suffix, "GET", 410);
        }
        File file = temp.newFile("42.jsonl.gz");
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(file.toPath()))) {
            gzip.write(("{\"t\":1000,\"s\":25,\"la\":47.5,\"lo\":8.5}\n"
                    + "{\"t\":2000,\"s\":30,\"la\":0,\"lo\":0}\n").getBytes(StandardCharsets.UTF_8));
        }
        trip.telemetryFilePath = file.getPath();
        JSONObject full = handler.handleRequest(path + "/telemetry", "GET", null, null);
        assertTrue(full.getBoolean("success"));
        assertFalse(full.has("gps"));
        JSONArray samples = full.getJSONArray("telemetry");
        assertEquals(2, samples.length());
        assertEquals(25, samples.getJSONObject(0).getInt("s"));
        assertEquals(30, samples.getJSONObject(1).getInt("s"));

        JSONObject trace = handler.handleRequest(path + "/gps", "GET", null, null);
        assertTrue(trace.getBoolean("success"));
        assertFalse(trace.has("telemetry"));
        JSONArray points = trace.getJSONArray("gps");
        assertEquals(1, points.length());
        assertEquals(47.5, points.getJSONArray(0).getDouble(0), 0);
        assertEquals(8.5, points.getJSONArray(0).getDouble(1), 0);

        StringBuilder drive = new StringBuilder();
        for (int i = 0; i < 1000; i++) drive.append("{\"t\":").append(i).append(",\"la\":").append(47 + i / 1000.0).append(",\"lo\":8.5}\n");
        File longer = temp.newFile("43.jsonl.gz");
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(longer.toPath()))) {
            gzip.write(drive.toString().getBytes(StandardCharsets.UTF_8));
        }
        trip.telemetryFilePath = longer.getPath();
        assertEquals(1000, handler.handleRequest(path + "/gps", "GET", null, null).getJSONArray("gps").length());
        JSONArray thinned = handler.handleRequest(path + "/gps?points=300", "GET", null, null).getJSONArray("gps");
        assertEquals("every 4th fix and the last one", 251, thinned.length());
        assertEquals(47, thinned.getJSONArray(0).getDouble(0), 0);
        assertEquals(47.999, thinned.getJSONArray(250).getDouble(0), 1e-9);
    }

    @Test
    public void fuelFillRoutesCheckTheVerbTheDatabaseAndTheBody() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        assertStatus(handler, "/api/trips/fuel-fills", "GET", 500);
        assertStatus(handler, "/api/trips/fuel-fills/7", "DELETE", 500);
        assertStatus(handler, "/api/trips/fuel-fills", "PUT", 405);
        assertStatus(handler, "/api/trips/fuel-fills/7", "GET", 405);
        assertStatus(handler, "/api/trips/fuel-fills/abc", "DELETE", 404);

        // a database with no store open: reads are empty, a missing fill is a 404, bad input a 400
        manager.database = new TrackingDatabase();
        JSONObject list = handler.handleRequest("/api/trips/fuel-fills", "GET", null, null);
        assertTrue(list.getBoolean("success"));
        assertEquals(0, list.getJSONArray("fills").length());
        assertEquals(1.75, list.getDouble("currentPricePerL"), 0);
        assertEquals("USD", list.getString("currency"));
        assertStatus(handler, "/api/trips/fuel-fills/7", "DELETE", 404);
        for (String body : new String[]{"not json", "{}", "{\"litres\":40}", "{\"litres\":-1,\"totalCost\":9}"}) {
            JSONObject response = handler.handleRequest("/api/trips/fuel-fills", "POST", null, body);
            assertEquals(body, 400, response.getInt("_status"));
        }
        JSONObject unsaved = handler.handleRequest("/api/trips/fuel-fills", "POST", null,
                "{\"litres\":40,\"totalCost\":120}");
        assertEquals(500, unsaved.getInt("_status"));
    }

    @Test
    public void currentTripIsInactiveWhenParkedAndCarriesTheCostSoFarWhenDriving() throws Exception {
        TripApiHandler handler = new TripApiHandler(new TrackingManager());
        JSONObject parked = handler.handleRequest("/api/trips/current", "GET", null, null);
        assertTrue(parked.getBoolean("success"));
        assertFalse(parked.getBoolean("active"));
        assertFalse(parked.has("trip"));
        assertStatus(handler, "/api/trips/current", "POST", 404);

        TripRecord trip = new TripRecord();
        trip.startTime = 1_773_000_000_000L;
        trip.durationSeconds = 1500;
        trip.distanceKm = 20;
        trip.energyPerKm = 0.15;
        trip.isPhev = true;
        trip.litresUsed = 1.25;
        trip.electricityRate = 0.3;
        trip.electricCost = 0.9;
        trip.fuelPricePerL = 3;
        trip.fuelCost = 3.75;
        trip.tripCost = 4.65;
        trip.currency = "NZ$";
        trip.socStart = 80;
        trip.socEnd = 71.5;
        JSONObject live = TripApiHandler.currentTripJson(trip);
        assertTrue(live.getBoolean("active"));
        JSONObject figures = live.getJSONObject("trip");
        assertEquals(3.0, figures.getDouble("energyKwh"), 0.001);
        assertEquals(150, figures.getLong("whPerKm"));
        assertEquals(4.65, figures.getDouble("cost"), 0.001);
        assertEquals(0.233, figures.getDouble("costPerKm"), 0.0001);
        assertEquals("NZ$", figures.getString("currency"));
        assertEquals(71.5, figures.getDouble("socNow"), 0.001);
        assertFalse(figures.getBoolean("parked"));
        // stopped in P while the trip waits to end
        assertTrue(TripApiHandler.currentTripJson(trip, true).getJSONObject("trip").getBoolean("parked"));

        // the first 100 m: no rate per km yet
        trip.distanceKm = 0.05;
        assertEquals(0, TripApiHandler.currentTripJson(trip).getJSONObject("trip").getDouble("costPerKm"), 0);
    }

    @Test
    public void periodAveragesCoverOnlyDistanceWhoseEnergyIsKnown() throws Exception {
        TripRecord normal = tripOf(20, 50, 47);
        TripRecord recovered = tripOf(15, 0, 0);
        TripRecord downhill = tripOf(10, 30, 31);
        TripRecord engine = tripOf(30, 10, 9.5);
        engine.isPhev = true;
        engine.fuelPctStart = 60;
        engine.fuelPctEnd = 55;
        TripRecord metered = tripOf(10, 0, 0);   // no kWh pair, only the car's consumption counter
        metered.elecConStart = 0;
        metered.elecConEnd = 1.5;
        TrackingManager manager = new TrackingManager();
        manager.database = new TrackingDatabase();
        manager.database.period = Arrays.asList(normal, recovered, downhill, engine, metered);

        JSONObject period = new TripApiHandler(manager)
                .handleRequest("/api/trips/summary", "GET", new HashMap<>(), null).getJSONObject("period");

        assertEquals(85, period.getDouble("totalDistanceKm"), 0.001);
        assertEquals(5, period.getDouble("totalEnergyKwh"), 0.001);
        assertEquals(40, period.getDouble("consumptionKm"), 0.001);
        assertEquals(3.5, period.getDouble("consumptionKwh"), 0.001);   // 4.5 drawn, 1 regained
        assertEquals(70, period.getDouble("fuelKm"), 0.001);          // all but the recovered trip
        assertFalse(normal.toSummaryJson().getBoolean("engineRan"));
        assertTrue(engine.toSummaryJson().getBoolean("engineRan"));
        assertFalse(TripApiHandler.currentTripJson(normal).getJSONObject("trip").getBoolean("engineRan"));

        // a hybrid whose engine use was never read: no flag at all
        engine.fuelPctStart = engine.fuelPctEnd = -1;
        engine.litresUsed = 0;
        assertFalse(engine.toJson().has("engineRan"));
        assertFalse(TripApiHandler.currentTripJson(engine).getJSONObject("trip").has("engineRan"));
    }

    @Test
    public void periodSaysWhichTripsItsCostCovers() throws Exception {
        TripRecord krone = tripOf(20, 50, 47);
        krone.electricityRate = 2;
        krone.electricCost = krone.tripCost = 6;
        krone.currency = "kr";
        TripRecord downhill = tripOf(10, 30, 31);   // drew nothing: priced, at zero
        downhill.electricityRate = 2;
        TripRecord unpriced = tripOf(15, 0, 0);
        TrackingManager manager = new TrackingManager();
        manager.database = new TrackingDatabase();
        manager.database.period = Arrays.asList(krone, downhill, unpriced);
        TripApiHandler handler = new TripApiHandler(manager);

        JSONObject period = handler.handleRequest("/api/trips/summary", "GET", new HashMap<>(), null).getJSONObject("period");
        assertEquals(2, period.getInt("pricedTrips"));
        assertFalse(period.getBoolean("mixedCurrencies"));
        assertEquals("kr", period.getString("costCurrency"));
        assertEquals(0, period.getInt("partlyPricedTrips"));

        TripRecord engine = tripOf(20, 50, 47);   // the engine ran, its litres were not measured
        engine.isPhev = true;
        engine.iceSecondsAtomic.set(600);
        engine.electricityRate = 2;
        engine.electricCost = engine.tripCost = 6;
        engine.currency = "kr";
        manager.database.period = Arrays.asList(krone, engine);
        period = handler.handleRequest("/api/trips/summary", "GET", new HashMap<>(), null).getJSONObject("period");
        assertEquals(1, period.getInt("partlyPricedTrips"));
        assertEquals(2, period.getInt("pricedTrips"));

        TripRecord dollars = tripOf(20, 50, 47);   // no currency stored: the one in the settings
        dollars.electricityRate = 2;
        dollars.electricCost = dollars.tripCost = 6;
        manager.database.period = Arrays.asList(krone, dollars);
        period = handler.handleRequest("/api/trips/summary", "GET", new HashMap<>(), null).getJSONObject("period");
        assertTrue(period.getBoolean("mixedCurrencies"));
        assertFalse(period.has("costCurrency"));
        manager.database.period = Arrays.asList(dollars);
        period = handler.handleRequest("/api/trips/summary", "GET", new HashMap<>(), null).getJSONObject("period");
        assertEquals("USD", period.getString("costCurrency"));
    }

    @Test
    public void tripsRecordedBeforeARateWasSetCountInThePeriodsCost() throws Exception {
        TripRecord early = tripOf(20, 50, 46);   // no rate yet, saved with the default currency
        early.currency = "$";
        TripRecord later = tripOf(20, 50, 47);
        later.electricityRate = 2.5;
        later.electricCost = later.tripCost = 7.5;
        later.currency = "USD";
        TripRecord restored = tripOf(20, 50, 47);   // only its cost is known: it stays
        restored.tripCost = 4;
        restored.currency = "USD";
        TripRecord petrol = tripOf(20, 50, 47);   // petrol paid in another currency: no electricity added
        petrol.isPhev = true;
        petrol.litresUsed = 1;
        petrol.fuelPricePerL = petrol.fuelCost = petrol.tripCost = 2;
        petrol.currency = "CHF";
        TrackingManager manager = new TrackingManager();
        manager.database = new TrackingDatabase();
        manager.database.period = Arrays.asList(later, early);
        JSONObject period = new TripApiHandler(manager)
                .handleRequest("/api/trips/summary", "GET", new HashMap<>(), null).getJSONObject("period");
        assertEquals(17.5, period.getDouble("totalCost"), 1e-9);
        assertEquals(2, period.getInt("pricedTrips"));
        assertEquals("USD", period.getString("costCurrency"));
        TripApiHandler.enrichTripEnergy(restored, manager.config);
        assertEquals(4, restored.tripCost, 0);
        TripApiHandler.enrichTripEnergy(petrol, manager.config);
        assertEquals(2, petrol.tripCost, 0);
        assertEquals("CHF", petrol.currency);
    }

    private static TripRecord tripOf(double km, double kwhStart, double kwhEnd) {
        TripRecord trip = new TripRecord();
        trip.distanceKm = km;
        trip.kwhStart = kwhStart;
        trip.kwhEnd = kwhEnd;
        return trip;
    }

    private static void assertStatus(TripApiHandler handler, String uri, String method, int status)
            throws Exception {
        JSONObject response = handler.handleRequest(uri, method, null, null);
        assertFalse(uri, response.getBoolean("success"));
        assertEquals(uri, status, response.getInt("_status"));
    }

    @Test
    public void invalidElectricityRatesRejectEntireUpdateBeforeMutation() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        String[] invalidRates = {"-1", "100000", "100001", "1e100", "\"NaN\"",
                "\"Infinity\"", "\"-Infinity\"", "\"not a rate\"", "null", "true", "{}", "[]"};

        for (String rate : invalidRates) {
            JSONObject response = post(handler, "{\"electricityRate\":" + rate
                    + ",\"enabled\":false,\"currency\":\"EUR\",\"fuelPricePerL\":9}");

            assertFalse(rate, response.getBoolean("success"));
            assertEquals(rate, 400, response.getInt("_status"));
            assertTrue(rate, response.getString("error").contains("electricityRate"));
            assertEquals(rate, 2.5, manager.config.getElectricityRate(), 0);
            assertEquals(rate, "USD", manager.config.getCurrency());
            assertEquals(rate, 1.75, manager.config.getFuelPricePerL(), 0);
            assertTrue(rate, manager.config.isEnabled());
            assertEquals(rate, 0, manager.enabledUpdates);
            assertEquals(rate, 0, manager.config.saves);
        }
    }

    @Test
    public void validElectricityRatesAndExplicitZeroAreSaved() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);

        for (double rate : new double[]{0.001, 0.30, 99999.99, 0}) {
            JSONObject response = post(handler, new JSONObject().put("electricityRate", rate)
                    .put("currency", "EUR").toString());
            assertTrue(response.getBoolean("success"));
            assertEquals(rate, manager.config.getElectricityRate(), 0);
            assertEquals("EUR", manager.config.getCurrency());
        }
        assertEquals(4, manager.config.saves);
    }

    @Test
    public void omittedElectricityRateDoesNotPreventOtherSettingsUpdates() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);

        JSONObject response = post(handler, "{\"currency\":\"EUR\"}");

        assertTrue(response.getBoolean("success"));
        assertEquals(2.5, manager.config.getElectricityRate(), 0);
        assertEquals("EUR", manager.config.getCurrency());
        assertEquals(1, manager.config.saves);
    }

    @Test
    public void invalidFuelSettingsRejectEntireUpdateBeforeMutation() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        String[] invalidValues = {"-1", "1e100", "\"NaN\"", "\"Infinity\"", "\"-Infinity\"",
                "\"not a number\"", "null", "true", "{}", "[]"};

        for (String field : new String[]{"tankCapacityL", "fuelPricePerL"}) {
            for (String value : invalidValues) {
                assertInvalidFuelSetting(handler, manager, field, value);
            }
            assertInvalidFuelSetting(handler, manager, field,
                    "tankCapacityL".equals(field) ? "200" : "100000");
        }
    }

    private static void assertInvalidFuelSetting(TripApiHandler handler, TrackingManager manager,
                                                String field, String value) throws Exception {
        String otherField = "tankCapacityL".equals(field) ? "fuelPricePerL" : "tankCapacityL";
        JSONObject response = post(handler, "{\"" + field + "\":" + value
                + ",\"" + otherField + "\":10,\"enabled\":false,\"currency\":\"EUR\",\"electricityRate\":3}");
        String label = field + "=" + value;
        assertFalse(label, response.getBoolean("success"));
        assertEquals(label, 400, response.getInt("_status"));
        assertTrue(label, response.getString("error").contains(field));
        assertEquals(label, 40, manager.config.getTankCapacityL(), 0);
        assertEquals(label, 1.75, manager.config.getFuelPricePerL(), 0);
        assertEquals(label, 2.5, manager.config.getElectricityRate(), 0);
        assertEquals(label, "USD", manager.config.getCurrency());
        assertTrue(label, manager.config.isEnabled());
        assertEquals(label, 0, manager.enabledUpdates);
        assertEquals(label, 0, manager.config.saves);
    }

    @Test
    public void validFuelSettingsAndExplicitZeroAreSaved() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);

        for (double[] values : new double[][]{{0.001, 0.001}, {60, 1.75}, {199.99, 99999.99}, {0, 0}}) {
            JSONObject response = post(handler, new JSONObject().put("tankCapacityL", values[0])
                    .put("fuelPricePerL", values[1]).toString());
            assertTrue(response.getBoolean("success"));
            assertEquals(values[0], manager.config.getTankCapacityL(), 0);
            assertEquals(values[1], manager.config.getFuelPricePerL(), 0);
        }
        assertEquals(4, manager.config.saves);
    }

    @Test
    public void omittedFuelSettingsRemainUnchangedAndNumericStringsAreAccepted() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);

        assertTrue(post(handler, "{\"tankCapacityL\":\"50.5\"}").getBoolean("success"));
        assertEquals(50.5, manager.config.getTankCapacityL(), 0);
        assertEquals(1.75, manager.config.getFuelPricePerL(), 0);
        assertTrue(post(handler, "{\"fuelPricePerL\":\"2.25\"}").getBoolean("success"));
        assertEquals(50.5, manager.config.getTankCapacityL(), 0);
        assertEquals(2.25, manager.config.getFuelPricePerL(), 0);
        assertEquals(2, manager.config.saves);
    }

    @Test
    public void savesStartFromTheStoredSectionNotTheCachedOne() throws Exception {
        for (String body : new String[]{"{\"enabled\":true}", "{\"distanceUnit\":\"mi\"}"}) {
            TrackingManager manager = new TrackingManager();
            // the Charging page changed the rate after the daemon cached the section
            manager.config.stored = manager.config.toJson().put("electricityRate", 0.4).put("currency", "EUR");

            assertTrue(body, post(new TripApiHandler(manager), body).getBoolean("success"));

            assertEquals(body, 0.4, manager.config.stored.getDouble("electricityRate"), 0);
            assertEquals(body, "EUR", manager.config.stored.getString("currency"));
        }
    }

    @Test
    public void aFirstPriceStoresTheCurrencyTheDriverSaw() throws Exception {
        TrackingManager manager = new TrackingManager();
        TripApiHandler handler = new TripApiHandler(manager);
        manager.config.setCurrency("");
        manager.config.stored = manager.config.toJson();

        assertTrue(post(handler, "{\"distanceUnit\":\"mi\"}").getBoolean("success"));
        assertEquals("no price, no currency", "", manager.config.stored.getString("currency"));
        assertTrue(post(handler, "{\"electricityRate\":0.2}").getBoolean("success"));
        assertEquals("$", manager.config.stored.getString("currency"));

        manager.config.stored.put("currency", "EUR");   // picked on Charging meanwhile
        assertTrue(post(handler, "{\"electricityRate\":0.3}").getBoolean("success"));
        assertEquals("EUR", manager.config.stored.getString("currency"));
    }

    @Test
    public void unreadableStoreOrFailedSaveChangesNothing() throws Exception {
        for (boolean readFails : new boolean[]{true, false}) {
            TrackingManager manager = new TrackingManager();
            manager.config.readFails = readFails;
            manager.config.saveFails = !readFails;

            JSONObject response = post(new TripApiHandler(manager),
                    "{\"enabled\":false,\"electricityRate\":3,\"distanceUnit\":\"mi\"}");

            String label = readFails ? "read" : "save";
            assertFalse(label, response.getBoolean("success"));
            assertEquals(label, 500, response.getInt("_status"));
            assertTrue(label, manager.config.isEnabled());
            assertEquals(label, 2.5, manager.config.getElectricityRate(), 0);
            assertEquals(label, "km", manager.config.getDistanceUnit());
            assertEquals(label, 0, manager.enabledUpdates);
            assertEquals(label, readFails ? 0 : 1, manager.config.saves);
        }
    }

    @Test
    public void aSecondSaveWaitsForTheFirst() throws Exception {
        TrackingManager manager = new TrackingManager();
        Thread second = new Thread(() -> post(new TripApiHandler(manager), "{\"currency\":\"EUR\"}"));
        boolean[] waited = {false};
        manager.config.duringSave = () -> {
            manager.config.duringSave = null;
            second.start();
            try {
                second.join(500);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            waited[0] = second.isAlive();
        };

        assertTrue(post(new TripApiHandler(manager), "{\"distanceUnit\":\"mi\"}").getBoolean("success"));
        second.join(5000);

        assertTrue(waited[0]);
        assertEquals("mi", manager.config.stored.getString("distanceUnit"));
        assertEquals("EUR", manager.config.stored.getString("currency"));
    }

    @Test
    public void realReloadReportsAnUnreadableStoreAndKeepsTheValues() {
        TripConfig config = new TripConfig();
        // there is no readable store on a plain JVM
        assertFalse(config.reload());
        assertTrue(config.isEnabled());
    }

    private static JSONObject post(TripApiHandler handler, String body) {
        return handler.handleRequest("/api/trips/config", "POST", null, body);
    }

    private static final class TrackingManager extends TripAnalyticsManager {
        final TrackingConfig config = new TrackingConfig();
        int enabledUpdates;
        int databaseReads;
        TrackingDatabase database;

        TrackingManager() {
            config.setEnabled(true);
            config.setElectricityRate(2.5);
            config.setCurrency("USD");
            config.setFuelPricePerL(1.75);
            config.setTankCapacityL(40);
        }

        @Override
        public TripDatabase getDatabase() {
            databaseReads++;
            return database;
        }

        @Override
        public TripConfig getConfig() {
            return config;
        }

        @Override
        public void onConfigChanged(boolean enabled) {
            enabledUpdates++;
            config.setEnabled(enabled);
            config.save(); // as the real manager does
        }
    }

    private static final class TrackingDatabase extends TripDatabase {
        TripRecord trip;
        List<TripRecord> period;
        int tripReads;
        long lastId;

        @Override
        public synchronized List<WeeklyRollup> getRecentWeeklyRollups(int weeks) {
            return new ArrayList<>();
        }

        @Override
        public synchronized List<TripRecord> getTripsBetweenWithoutMoments(long from, long to, int limit) {
            return period;
        }

        @Override
        public synchronized TripRecord getTrip(long id) {
            tripReads++;
            lastId = id;
            return trip;
        }
    }

    private static final class TrackingConfig extends TripConfig {
        int saves;
        JSONObject stored; // the shared store; null = no section yet
        boolean readFails;
        boolean saveFails;
        Runnable duringSave;

        @Override
        public boolean reload() {
            if (readFails) return false;
            if (stored != null) apply(stored);
            return true;
        }

        @Override
        public boolean save() {
            saves++;
            if (duringSave != null) duringSave.run();
            if (saveFails) return false;
            stored = toJson();
            return true;
        }
    }
}
