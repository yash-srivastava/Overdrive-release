package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class NavigationToolsCandidatesTest {

    // The car in central Auckland.
    private static final double CAR_LAT = -36.8485;
    private static final double CAR_LNG = 174.7633;

    private static NavigationTools.Hit near(String label, double lat, double lng) {
        return NavigationTools.hit(label, null, lat, lng, CAR_LAT, CAR_LNG);
    }

    private static NavigationTools.Hit noFix(String label, double lat, double lng) {
        return NavigationTools.hit(label, null, lat, lng, Double.NaN, Double.NaN);
    }

    @Test
    public void oneClearMatchIsUsed() throws Exception {
        NavigationTools.Hit h = near("12 High St, Auckland", -36.8490, 174.7660);
        NavigationTools.Verdict v = NavigationTools.classify(Collections.singletonList(h));
        assertNotNull(v);
        assertSame(h, v.chosen);
        assertFalse(v.far);
    }

    @Test
    public void hitsWithinAKilometreAreOnePlace() throws Exception {
        NavigationTools.Hit address = near("12 High St", -36.8490, 174.7660);
        NavigationTools.Hit street = near("High Street", -36.8475, 174.7655); // ~170 m away
        NavigationTools.Verdict v = NavigationTools.classify(Arrays.asList(address, street));
        assertSame(address, v.chosen);
    }

    @Test
    public void twoNearbyPlacesAreAskedAbout() throws Exception {
        NavigationTools.Hit a = near("Starbucks, Queen St", -36.8480, 174.7650);
        NavigationTools.Hit b = near("Starbucks, Ponsonby", -36.8560, 174.7420); // ~2 km away
        NavigationTools.Verdict v = NavigationTools.classify(Arrays.asList(a, b));
        assertNull(v.chosen);
        assertFalse(v.far);
        assertEquals(2, v.candidates.size());
        assertSame(a, v.candidates.get(0));
    }

    @Test
    public void aFarOtherPlaceDoesNotMakeANearMatchAmbiguous() throws Exception {
        NavigationTools.Hit local = near("High St, Auckland", -36.8490, 174.7660);
        NavigationTools.Hit wellington = near("High St, Wellington", -41.2865, 174.7762); // ~490 km
        NavigationTools.Verdict v = NavigationTools.classify(Arrays.asList(local, wellington));
        assertSame(local, v.chosen);
    }

    @Test
    public void aFarBestMatchIsNeverUsedAsIs() throws Exception {
        NavigationTools.Hit far = near("The Lodge, Queenstown", -45.0312, 168.6626);
        NavigationTools.Verdict v = NavigationTools.classify(Collections.singletonList(far));
        assertNull(v.chosen);
        assertTrue(v.far);
        assertEquals(1, v.candidates.size());
        assertTrue(NavigationTools.farMessage(far.km).contains("km from the car"));
    }

    @Test
    public void withoutAFixEveryOtherPlaceCounts() throws Exception {
        NavigationTools.Hit a = noFix("Main St 5, Hamilton", -37.7870, 175.2793);
        NavigationTools.Hit b = noFix("Main St 5, Tauranga", -37.6878, 176.1651);
        NavigationTools.Verdict v = NavigationTools.classify(Arrays.asList(a, b));
        assertNull(v.chosen);
        assertFalse(v.far);
        assertEquals(2, v.candidates.size());
        assertSame(a, NavigationTools.classify(Collections.singletonList(a)).chosen);
    }

    @Test
    public void atMostThreeCandidatesBestFirst() throws Exception {
        List<NavigationTools.Hit> hits = new ArrayList<NavigationTools.Hit>();
        for (int i = 0; i < 5; i++) hits.add(near("Branch " + i, -36.80 - i * 0.03, 174.70 + i * 0.03));
        NavigationTools.Verdict v = NavigationTools.classify(hits);
        assertNull(v.chosen);
        assertEquals(3, v.candidates.size());
        assertEquals("Branch 0", v.candidates.get(0).label);
    }

    @Test
    public void unusableHitsAreSkippedAndNoneIsNotFound() throws Exception {
        assertNull(NavigationTools.classify(Collections.<NavigationTools.Hit>emptyList()));
        assertNull(NavigationTools.classify(null));
        assertNull(NavigationTools.classify(Arrays.asList(
                near("", -36.85, 174.76), near("Null Island", 0.0, 0.0), near("Bad", Double.NaN, 1.0))));
        NavigationTools.Hit good = near("Good", -36.8490, 174.7660);
        assertSame(good, NavigationTools.classify(Arrays.asList(near("Bad", 95.0, 1.0), good)).chosen);
    }

    @Test
    public void theQualifierFollowsTheNameAndTextIsCleaned() throws Exception {
        NavigationTools.Hit h = NavigationTools.hit(" Smile Dental\n", " 12 High St ", -36.849, 174.766, CAR_LAT, CAR_LNG);
        assertEquals("Smile Dental, 12 High St", h.label);
        assertTrue(h.km > 0 && h.km < 1);
        assertTrue(Double.isNaN(noFix("x", 1, 2).km));
    }

    @Test
    public void candidatesCarryLabelPointAndDistance() throws Exception {
        List<NavigationTools.Hit> hits = Arrays.asList(
                near("A", -36.84851234567, 174.76331234567),
                noFix("B", -37.1, 175.2),
                near("C", -36.9, 174.8),
                near("D", -36.95, 174.85));
        JSONArray c = NavigationTools.candidatesJson(hits);
        assertEquals(3, c.length());
        JSONObject a = c.getJSONObject(0);
        assertEquals("A", a.getString("label"));
        assertEquals(-36.848512, a.getDouble("lat"), 1e-9);
        assertEquals(174.763312, a.getDouble("lon"), 1e-9);
        assertEquals(0.0, a.getDouble("distanceKm"), 0.05);
        assertEquals(4, a.length());
        JSONObject b = c.getJSONObject(1);
        assertTrue(b.has("distanceKm"));
        assertTrue(b.isNull("distanceKm"));
        JSONObject third = c.getJSONObject(2);
        double km = third.getDouble("distanceKm");
        assertEquals(Math.round(km * 10) / 10.0, km, 1e-9);
    }

    @Test
    public void savedPlacesMatchByNameIgnoringCaseAndSpacing() throws Exception {
        List<String> names = Arrays.asList("Home", "Work", "Mum's  place");
        assertEquals(0, NavigationTools.findPlace(names, "home"));
        assertEquals(1, NavigationTools.findPlace(names, " WORK "));
        assertEquals(2, NavigationTools.findPlace(names, "mum's place"));
        assertEquals(-1, NavigationTools.findPlace(names, "Gym"));
        assertEquals(-1, NavigationTools.findPlace(names, ""));
        // The first of two equal names wins (the car's saved places come first).
        assertEquals(0, NavigationTools.findPlace(Arrays.asList("Home", "home"), "HOME"));
    }

    @Test
    public void notFoundListsEachSavedNameOnce() throws Exception {
        List<String> names = new ArrayList<String>(Arrays.asList("Home", "home", "Work"));
        for (int i = 0; i < 30; i++) names.add("Place " + i);
        JSONArray out = NavigationTools.namesJson(names);
        assertEquals(NavigationTools.MAX_PLACE_NAMES, out.length());
        assertEquals("Home", out.getString(0));
        assertEquals("Work", out.getString(1));
    }

    @Test
    public void aSavedPlaceNamesOnlyAPointRightBesideIt() throws Exception {
        List<String> names = Arrays.asList("Home", "Work");
        List<double[]> points = Arrays.asList(new double[] {-36.8485, 174.7633}, new double[] {-36.9, 174.8});
        assertEquals("Home", NavigationTools.nearestName(names, points, -36.8490, 174.7635, 0.2));
        assertNull(NavigationTools.nearestName(names, points, -36.8600, 174.7633, 0.2)); // ~1.3 km
        assertNull(NavigationTools.nearestName(Collections.<String>emptyList(),
                Collections.<double[]>emptyList(), 1, 2, 0.2));
    }

    @Test
    public void theActivityLogNeverGetsCoordinates() throws Exception {
        assertEquals("Dentist", NavigationTools.auditLabel("Dentist", "Home"));
        assertEquals("Home", NavigationTools.auditLabel("", "Home"));
        assertEquals("Destination", NavigationTools.auditLabel("", ""));
        assertEquals("Destination", NavigationTools.auditLabel(null, null));
    }
}
