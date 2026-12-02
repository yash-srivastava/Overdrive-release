package com.overdrive.app.trips;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The car's usual consumption, which the trip widget's efficiency word and meter are relative to
 * (#1605): the median Wh/km of its own recent electric trips.
 */
final class EfficiencyBaseline {

    static final int[] WINDOWS_DAYS = {30, 90, 365};
    static final int MIN_TRIPS = 5;
    static final double MIN_TRIP_KM = 5.0;
    static final int MIN_WH_PER_KM = 100;
    static final int MAX_WH_PER_KM = 350;

    private static final long DAY_MS = 86_400_000L;

    /** One completed electric trip: when it ended, its distance and its consumption. */
    static final class Trip {
        final long endMs;
        final double km;
        final double whPerKm;

        Trip(long endMs, double km, double whPerKm) {
            this.endMs = endMs;
            this.km = km;
            this.whPerKm = whPerKm;
        }
    }

    private EfficiencyBaseline() {
    }

    /**
     * The median over the shortest window with enough trips, clamped to the plausible range; null
     * when even the widest window has too few. {@code excludeEndMs} is the trip on display, which
     * isn't compared with itself.
     */
    static Integer whPerKm(List<Trip> trips, long nowMs, long excludeEndMs) {
        if (trips == null || trips.isEmpty()) return null;
        for (int days : WINDOWS_DAYS) {
            long from = nowMs - days * DAY_MS;
            List<Double> rates = new ArrayList<>();
            for (Trip t : trips) {
                if (t == null || t.endMs <= from || t.endMs > nowMs) continue;
                if (excludeEndMs > 0 && t.endMs == excludeEndMs) continue;
                // the range model's plausible span (0.02–0.6 kWh/km) per trip, then the clamp below
                if (!(t.km >= MIN_TRIP_KM) || !(t.whPerKm >= 20) || !(t.whPerKm <= 600)) continue;
                rates.add(t.whPerKm);
            }
            if (rates.size() >= MIN_TRIPS) {
                long median = Math.round(median(rates));
                return (int) Math.max(MIN_WH_PER_KM, Math.min(MAX_WH_PER_KM, median));
            }
        }
        return null;
    }

    /**
     * A trip's Wh/km for the baseline: the figure the trip widget shows ({@code energyPerKm}) when
     * the row has one, else the range model's measured sample. NaN when neither exists.
     */
    static double rateOf(TripRecord t, RangeModel.Sample sample) {
        if (t != null && t.energyPerKm > 0 && Double.isFinite(t.energyPerKm)) return t.energyPerKm * 1000.0;
        if (sample != null && sample.km > 0 && sample.used > 0) return sample.used / sample.km * 1000.0;
        return Double.NaN;
    }

    private static double median(List<Double> values) {
        double[] v = new double[values.size()];
        for (int i = 0; i < v.length; i++) v[i] = values.get(i);
        Arrays.sort(v);
        int mid = v.length / 2;
        return v.length % 2 == 1 ? v[mid] : (v[mid - 1] + v[mid]) / 2.0;
    }
}
