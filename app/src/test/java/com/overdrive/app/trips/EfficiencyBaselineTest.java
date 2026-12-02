package com.overdrive.app.trips;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** #1605: the trip widget's efficiency baseline. */
public class EfficiencyBaselineTest {

    private static final long DAY = 86_400_000L;
    private static final long NOW = 1_800_000_000_000L;

    private static EfficiencyBaseline.Trip trip(double daysAgo, double km, double whPerKm) {
        return new EfficiencyBaseline.Trip(NOW - (long) (daysAgo * DAY), km, whPerKm);
    }

    private static List<EfficiencyBaseline.Trip> trips(EfficiencyBaseline.Trip... t) {
        return new ArrayList<>(Arrays.asList(t));
    }

    @Test
    public void medianNotMeanSoOneExtremeTripDoesNotSkewIt() {
        List<EfficiencyBaseline.Trip> t = trips(trip(1, 20, 170), trip(2, 20, 180), trip(3, 20, 190),
                trip(4, 20, 200), trip(5, 20, 580));
        assertEquals(Integer.valueOf(190), EfficiencyBaseline.whPerKm(t, NOW, 0));
    }

    @Test
    public void evenCountTakesTheMiddlePair() {
        List<EfficiencyBaseline.Trip> t = trips(trip(1, 10, 170), trip(2, 10, 180), trip(3, 10, 200),
                trip(4, 10, 210), trip(5, 10, 220), trip(6, 10, 230));
        assertEquals(Integer.valueOf(205), EfficiencyBaseline.whPerKm(t, NOW, 0));
    }

    @Test
    public void the30DayWindowWinsWhenItHasEnoughTrips() {
        List<EfficiencyBaseline.Trip> t = trips(trip(1, 10, 200), trip(2, 10, 200), trip(3, 10, 200),
                trip(4, 10, 200), trip(5, 10, 200),
                trip(60, 10, 150), trip(61, 10, 150), trip(62, 10, 150), trip(63, 10, 150), trip(64, 10, 150));
        assertEquals(Integer.valueOf(200), EfficiencyBaseline.whPerKm(t, NOW, 0));
    }

    @Test
    public void widensTo90ThenTo365Days() {
        List<EfficiencyBaseline.Trip> t = trips(trip(1, 10, 200), trip(40, 10, 160), trip(50, 10, 160),
                trip(60, 10, 160), trip(70, 10, 160));
        assertEquals(Integer.valueOf(160), EfficiencyBaseline.whPerKm(t, NOW, 0));
        List<EfficiencyBaseline.Trip> y = trips(trip(1, 10, 210), trip(100, 10, 210), trip(200, 10, 210),
                trip(300, 10, 210), trip(360, 10, 210), trip(400, 10, 100));
        assertEquals(Integer.valueOf(210), EfficiencyBaseline.whPerKm(y, NOW, 0));
    }

    @Test
    public void tooFewTripsFallsBackToNull() {
        List<EfficiencyBaseline.Trip> t = trips(trip(1, 10, 200), trip(2, 10, 200), trip(3, 10, 200),
                trip(4, 10, 200), trip(400, 10, 200));
        assertNull(EfficiencyBaseline.whPerKm(t, NOW, 0));
        assertNull(EfficiencyBaseline.whPerKm(new ArrayList<>(), NOW, 0));
        assertNull(EfficiencyBaseline.whPerKm(null, NOW, 0));
    }

    @Test
    public void shortTripsDoNotCount() {
        List<EfficiencyBaseline.Trip> t = trips(trip(1, 4.9, 300), trip(2, 4.9, 300), trip(3, 10, 180),
                trip(4, 10, 180), trip(5, 10, 180), trip(6, 10, 180), trip(7, 10, 180));
        assertEquals(Integer.valueOf(180), EfficiencyBaseline.whPerKm(t, NOW, 0));
        assertNull(EfficiencyBaseline.whPerKm(trips(trip(1, 4, 180), trip(2, 4, 180), trip(3, 4, 180),
                trip(4, 4, 180), trip(5, 4, 180)), NOW, 0));
    }

    @Test
    public void theTripOnDisplayIsLeftOut() {
        EfficiencyBaseline.Trip shown = trip(0.5, 10, 300);
        List<EfficiencyBaseline.Trip> t = trips(shown, trip(1, 10, 180), trip(2, 10, 180),
                trip(3, 10, 180), trip(4, 10, 300));
        // without the shown trip only four remain in every window
        assertNull(EfficiencyBaseline.whPerKm(t, NOW, shown.endMs));
        t.add(trip(5, 10, 180));
        assertEquals(Integer.valueOf(180), EfficiencyBaseline.whPerKm(t, NOW, shown.endMs));
    }

    @Test
    public void implausibleTripsAreDroppedAndTheBaselineIsClamped() {
        List<EfficiencyBaseline.Trip> junk = trips(trip(1, 10, 5), trip(2, 10, 900), trip(3, 10, Double.NaN),
                trip(4, 10, 180), trip(5, 10, 180), trip(6, 10, 180), trip(7, 10, 180), trip(8, 10, 180));
        assertEquals(Integer.valueOf(180), EfficiencyBaseline.whPerKm(junk, NOW, 0));
        List<EfficiencyBaseline.Trip> low = trips(trip(1, 10, 60), trip(2, 10, 60), trip(3, 10, 60),
                trip(4, 10, 60), trip(5, 10, 60));
        assertEquals(Integer.valueOf(EfficiencyBaseline.MIN_WH_PER_KM), EfficiencyBaseline.whPerKm(low, NOW, 0));
        List<EfficiencyBaseline.Trip> high = trips(trip(1, 10, 500), trip(2, 10, 500), trip(3, 10, 500),
                trip(4, 10, 500), trip(5, 10, 500));
        assertEquals(Integer.valueOf(EfficiencyBaseline.MAX_WH_PER_KM), EfficiencyBaseline.whPerKm(high, NOW, 0));
    }

    @Test
    public void rateIsTheShownFigureElseTheMeasuredSample() {
        TripRecord t = new TripRecord();
        t.energyPerKm = 0.195;
        RangeModel.Sample s = new RangeModel.Sample(NOW, 20, 4.4, 0.1, Double.NaN, Double.NaN);
        assertEquals(195.0, EfficiencyBaseline.rateOf(t, s), 1e-9);
        t.energyPerKm = 0;
        assertEquals(220.0, EfficiencyBaseline.rateOf(t, s), 1e-9);
        assertEquals(Double.NaN, EfficiencyBaseline.rateOf(t, null), 0);
    }
}
