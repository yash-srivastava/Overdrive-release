package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * get_location and the saved places: the fix time and its age, speed only from a fresh fix, the
 * nearest saved place within 200 m by name, and saved places listed by name and kind only.
 */
public class ReadToolsLocationTest {

    private static final long NOW = 1791695731000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final double LAT = 12.9715987;
    private static final double LON = 77.5945627;

    private static ReadVehicleMap.Fix fresh() {
        ReadVehicleMap.Fix f = new ReadVehicleMap.Fix();
        f.lat = LAT;
        f.lon = LON;
        f.speedMps = 10.0;
        f.headingDeg = 270.4;
        f.accuracyM = 7.6;
        f.fixTimeUtcMs = NOW - 3000;
        f.fixAgeMs = 3000;
        return f;
    }

    /** About {@code metres} north of the fix. */
    private static double north(double metres) {
        return LAT + metres / 111_195.0;
    }

    @Test
    public void freshFixCarriesTimeAgeSpeedAndHeading() throws Exception {
        JSONObject o = ReadVehicleMap.location(fresh(), NOW, IST, null, 0L, Boolean.TRUE, null);
        assertNotNull(o);
        assertEquals(12.971599, o.getDouble("lat"), 1e-9);
        assertEquals(77.594563, o.getDouble("lon"), 1e-9);
        assertEquals(8, o.getInt("accuracyM"));
        assertEquals(270, o.getInt("headingDeg"));
        assertEquals(36.0, o.getDouble("speedKmh"), 1e-9);
        assertEquals("2026-10-11T10:45:28+05:30", o.getString("fixTime"));
        assertEquals(3, o.getLong("ageSec"));
        assertTrue(o.getBoolean("carOn"));
        assertFalse(o.has("fromCache"));
        assertFalse("not parked while on", o.has("parkedSince"));
        assertFalse(o.has("nearestSavedPlace"));
    }

    @Test
    public void headingIsTheCourseWhileMovingAndNorthIsKept() throws Exception {
        ReadVehicleMap.Fix north = fresh();
        north.headingDeg = 0.0;
        assertEquals("due north is a heading", 0,
                ReadVehicleMap.location(north, NOW, IST, null, 0L, null, null).getInt("headingDeg"));

        ReadVehicleMap.Fix full = fresh();
        full.headingDeg = 360.0;
        assertEquals(0, ReadVehicleMap.location(full, NOW, IST, null, 0L, null, null).getInt("headingDeg"));

        ReadVehicleMap.Fix still = fresh();
        still.headingDeg = 0.0;
        still.speedMps = 0.2;
        JSONObject stopped = ReadVehicleMap.location(still, NOW, IST, null, 0L, null, null);
        assertFalse("no course while stopped (a missing bearing reads 0)", stopped.has("headingDeg"));
        assertEquals(0.7, stopped.getDouble("speedKmh"), 1e-9);

        for (double bad : new double[] {Double.NaN, -5.0, 361.0}) {
            ReadVehicleMap.Fix f = fresh();
            f.headingDeg = bad;
            assertFalse("heading " + bad, ReadVehicleMap.location(f, NOW, IST, null, 0L, null, null)
                    .has("headingDeg"));
        }
    }

    @Test
    public void staleFixHasNoSpeed() throws Exception {
        ReadVehicleMap.Fix f = fresh();
        f.fixAgeMs = 60_000;
        f.fixTimeUtcMs = NOW - 60_000;
        JSONObject o = ReadVehicleMap.location(f, NOW, IST, null, 0L, null, null);
        assertFalse(o.has("speedKmh"));
        assertFalse("a stale course is not a heading", o.has("headingDeg"));
        assertEquals(60, o.getLong("ageSec"));
        assertFalse(o.has("carOn"));
    }

    @Test
    public void cachedFixKeepsItsWallClockTime() throws Exception {
        ReadVehicleMap.Fix f = fresh();
        f.fixAgeMs = -1;
        f.fixTimeUtcMs = NOW - 2 * 3600_000L;
        f.fromCache = true;
        long parked = NOW - 3 * 3600_000L;
        JSONObject o = ReadVehicleMap.location(f, NOW, IST, null, parked, Boolean.FALSE, null);
        assertEquals(7200, o.getLong("ageSec"));
        assertTrue(o.getBoolean("fromCache"));
        assertFalse(o.has("speedKmh"));
        assertFalse(o.has("headingDeg"));
        assertEquals("2026-10-11T08:45:31+05:30", o.getString("fixTime"));
        assertEquals("2026-10-11T07:45:31+05:30", o.getString("parkedSince"));
        assertFalse(o.getBoolean("carOn"));
    }

    @Test
    public void restoredFixFallsBackToWhenItWasSaved() throws Exception {
        // The GPS cache keeps the last update time but not the fix's own time.
        ReadVehicleMap.Fix f = fresh();
        f.fixAgeMs = -1;
        f.fixTimeUtcMs = 0;
        f.lastUpdateMs = NOW - 3 * 3600_000L;
        f.fromCache = true;
        JSONObject o = ReadVehicleMap.location(f, NOW, IST, null, 0L, null, null);
        assertEquals("2026-10-11T07:45:31+05:30", o.getString("fixTime"));
        assertEquals(10800, o.getLong("ageSec"));
        assertTrue(o.getBoolean("fromCache"));
        assertFalse(o.has("headingDeg"));
        assertFalse(o.has("speedKmh"));
    }

    @Test
    public void fixWithoutAnyTimeHasNoAge() throws Exception {
        ReadVehicleMap.Fix f = fresh();
        f.fixAgeMs = -1;
        f.fixTimeUtcMs = 0;
        f.fromCache = true;
        JSONObject o = ReadVehicleMap.location(f, NOW, IST, null, 0L, null, null);
        assertFalse(o.has("ageSec"));
        assertFalse(o.has("fixTime"));
        assertTrue(o.getBoolean("fromCache"));

        // A live fix with no time of its own never borrows the receive time (a keep-alive refreshes it).
        f.fromCache = false;
        f.lastUpdateMs = NOW - 1000;
        JSONObject live = ReadVehicleMap.location(f, NOW, IST, null, 0L, null, null);
        assertFalse(live.has("fixTime"));
        assertFalse(live.has("ageSec"));
    }

    @Test
    public void unsetClockTimesAreLeftOut() throws Exception {
        long y2009 = 1230768000000L; // 2009-01-01: a head unit whose clock wasn't set
        ReadVehicleMap.Fix f = fresh();
        f.fixAgeMs = -1;
        f.fixTimeUtcMs = y2009;
        f.fromCache = true;
        JSONObject o = ReadVehicleMap.location(f, NOW, IST, null, y2009, Boolean.FALSE, null);
        assertFalse(o.has("fixTime"));
        assertFalse(o.has("ageSec"));
        assertFalse("a 2009 park start is no answer", o.has("parkedSince"));

        JSONObject ok = ReadVehicleMap.location(fresh(), NOW, IST, null, NOW - 60_000L, Boolean.FALSE, null);
        assertEquals("2026-10-11T10:44:31+05:30", ok.getString("parkedSince"));
    }

    @Test
    public void noUsableFixIsNull() {
        ReadVehicleMap.Fix zero = new ReadVehicleMap.Fix();
        zero.lat = 0.0;
        zero.lon = 0.0;
        assertNull(ReadVehicleMap.location(zero, NOW, IST, null, 0L, null, null));
        assertNull(ReadVehicleMap.location(new ReadVehicleMap.Fix(), NOW, IST, null, 0L, null, null));
        assertNull(ReadVehicleMap.location(null, NOW, IST, null, 0L, null, null));
    }

    @Test
    public void nearestSavedPlaceWithin200m() throws Exception {
        List<ReadVehicleMap.Place> places = Arrays.asList(
                new ReadVehicleMap.Place("Work", "work", north(5000), LON),
                new ReadVehicleMap.Place("Home", "home", north(50), LON),
                new ReadVehicleMap.Place("Gym", "place", north(120), LON));
        JSONObject o = ReadVehicleMap.location(fresh(), NOW, IST, places, 0L, null, "Indiranagar, Bengaluru");
        JSONObject near = o.getJSONObject("nearestSavedPlace");
        assertEquals("Home", near.getString("name"));
        assertEquals(50, near.getInt("distanceM"));
        assertEquals("Indiranagar, Bengaluru", o.getString("area"));

        List<ReadVehicleMap.Place> far = Collections.singletonList(
                new ReadVehicleMap.Place("Home", "home", north(250), LON));
        assertFalse(ReadVehicleMap.location(fresh(), NOW, IST, far, 0L, null, null)
                .has("nearestSavedPlace"));
        assertNull(ReadVehicleMap.placeNameNear(far, LAT, LON));
        assertEquals("Home", ReadVehicleMap.placeNameNear(places, north(10), LON));
        assertNull(ReadVehicleMap.placeNameNear(places, Double.NaN, LON));
    }

    @Test
    public void savedPlacesListNamesAndKindsOnly() throws Exception {
        List<String> names = new ArrayList<>(Arrays.asList("Home", " home ", "Work", "Gym\n2", "", null, "Office"));
        List<double[]> coords = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) coords.add(new double[] {LAT + i * 0.01, LON});
        List<ReadVehicleMap.Place> places = ReadVehicleMap.places(names, coords);
        JSONArray list = ReadVehicleMap.placesList(places);
        assertEquals(4, list.length());
        assertEquals("Home", list.getJSONObject(0).getString("name"));
        assertEquals("home", list.getJSONObject(0).getString("kind"));
        assertEquals("Work", list.getJSONObject(1).getString("name"));
        assertEquals("work", list.getJSONObject(1).getString("kind"));
        assertEquals("Gym 2", list.getJSONObject(2).getString("name"));
        assertEquals("place", list.getJSONObject(2).getString("kind"));
        assertEquals("work", list.getJSONObject(3).getString("kind"));
        for (int i = 0; i < list.length(); i++) {
            JSONObject p = list.getJSONObject(i);
            assertEquals("name and kind only", 2, p.length());
        }
        assertFalse(list.toString().contains("12.9"));
    }

    @Test
    public void placeNameIsTheOneFormBothSidesUse() {
        // At most 100 UTF-16 units (what set_destination's 'place' accepts), never a split character.
        StringBuilder emoji = new StringBuilder();
        for (int i = 0; i < 60; i++) emoji.appendCodePoint(0x1F3E0); // 2 UTF-16 units each
        String cut = ReadFormat.placeName(emoji.toString());
        assertEquals(100, cut.length());
        assertEquals(50, cut.codePointCount(0, cut.length()));

        String odd = repeat('a', 99) + new String(Character.toChars(0x1F3E0));
        assertEquals("the pair that would end past 100 is dropped whole", repeat('a', 99),
                ReadFormat.placeName(odd));

        String spaced = repeat('b', 100) + " tail";
        assertEquals(repeat('b', 100), ReadFormat.placeName(spaced));
        assertEquals(repeat('c', 99), ReadFormat.placeName(repeat('c', 99) + " d"));

        for (String raw : new String[] {"  Home \n Office\t", emoji.toString(), odd, spaced, "Gym\u200B2"}) {
            String once = ReadFormat.placeName(raw);
            assertEquals("stable when applied again", once, ReadFormat.placeName(once));
            assertTrue(once.length() <= ReadFormat.PLACE_NAME_MAX);
        }
        assertEquals("Home Office", ReadFormat.placeName("  Home \n Office\t"));
        assertEquals("Gym2", ReadFormat.placeName("Gym\u200B2"));
        assertNull(ReadFormat.placeName(" \u200B\t "));
        assertNull(ReadFormat.placeName(null));
        assertEquals(ReadFormat.placeName(odd), ReadVehicleMap.placeName(odd));
    }

    private static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }

    @Test
    public void longNamesRoundTripUpTo100Characters() {
        StringBuilder hundred = new StringBuilder();
        while (hundred.length() < 100) hundred.append("Grandma's place ");
        String name100 = hundred.substring(0, 99) + "x";
        assertEquals(100, name100.length());
        assertEquals(name100, ReadVehicleMap.placeName(name100));
        assertEquals(100, ReadVehicleMap.placeName(name100 + "yyyyyy").length());
        assertEquals("Home", ReadVehicleMap.placeName("\u200BHome\u200B"));
    }

    @Test
    public void distanceIsMetres() {
        assertEquals(1000.0, ReadFormat.distanceM(LAT, LON, north(1000), LON), 1.0);
        assertEquals(0.0, ReadFormat.distanceM(LAT, LON, LAT, LON), 1e-9);
    }
}
