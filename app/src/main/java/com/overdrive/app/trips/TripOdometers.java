package com.overdrive.app.trips;

import java.util.ArrayList;
import java.util.List;

/**
 * What the car's trips say about its odometer, in km (#2598). On DiLink 5 the raw odometer counts in the car's
 * own unit, and OverDrive 73.3 and older could store a miles count under a km name ("978 km" at 1574 km).
 *
 * <p>Trips store km, so the trip before a reading says what it has to be. A reading is taken as miles only when
 * it is far too low as km and right as miles; without such proof it stays as it is. Pure.
 */
public final class TripOdometers {
    static final double KM_PER_MILE = 1.60934;
    /** Both odometers are whole units, and the car may move a little around a trip. */
    static final int TOLERANCE_KM = 3;
    /** Driving that no trip recorded since the last trip. */
    static final int MAX_UNRECORDED_KM = 200;
    /** Miles read as km are 0.62 of the real figure; anything from here up is taken as km. */
    private static final double ALREADY_KM = 0.8;

    private final long[] times;
    private final double[] km;

    /** @param tripReadings {time in ms, odometer in km} from the trips, in any order. */
    public TripOdometers(List<double[]> tripReadings) {
        List<double[]> usable = new ArrayList<>();
        if (tripReadings != null) {
            for (double[] r : tripReadings) {
                if (r != null && r.length == 2 && r[0] > 0
                        && com.overdrive.app.charging.ChargeOdometerDistance.isValidOdometer((int) r[1])) {
                    usable.add(r);
                }
            }
        }
        usable.sort((a, b) -> Double.compare(a[0], b[0]));
        times = new long[usable.size()];
        km = new double[usable.size()];
        for (int i = 0; i < times.length; i++) {
            times[i] = (long) usable.get(i)[0];
            km[i] = usable.get(i)[1];
        }
    }

    /** False when there is no trip to compare with. */
    public boolean hasReadings() {
        return times.length > 0;
    }

    /** {@code stored} in km: converted when the trips around {@code atMs} prove it is miles, else unchanged. */
    public int inKm(int stored, long atMs) {
        if (!com.overdrive.app.charging.ChargeOdometerDistance.isValidOdometer(stored)) return stored;
        int before = -1;
        for (int lo = 0, hi = times.length - 1; lo <= hi; ) {
            int mid = (lo + hi) >>> 1;
            if (times[mid] <= atMs) {
                before = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (before < 0) return stored;
        double earlier = km[before];
        if (stored >= earlier * ALREADY_KM) return stored;
        long converted = Math.round(stored * KM_PER_MILE);
        double atMost = before + 1 < times.length
                ? km[before + 1] + TOLERANCE_KM : earlier + MAX_UNRECORDED_KM;
        return converted >= earlier - TOLERANCE_KM && converted <= atMost ? (int) converted : stored;
    }
}
