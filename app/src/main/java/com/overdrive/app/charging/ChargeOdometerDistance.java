package com.overdrive.app.charging;

/**
 * Distance driven between two consecutive charging sessions, from the odometer
 * readings stored on each session row (#2198).
 *
 * <p>The car is parked while it charges, so a session's start and end odometer
 * are normally equal. The previous session's end reading is preferred when it is
 * consistent; otherwise its start reading is used. Any unknown reading (the -1
 * sentinel, 0, negative, absurdly large) makes the result unknown rather than 0.
 */
public final class ChargeOdometerDistance {

    /** Above this the gap almost certainly spans charges that were never recorded. */
    public static final int MAX_PLAUSIBLE_KM = 3000;

    /** No passenger car reaches this; larger values are a garbage HAL read. */
    static final int MAX_ODOMETER_KM = 2_000_000;

    private ChargeOdometerDistance() {}

    /** True when {@code km} is a real odometer reading. */
    public static boolean isValidOdometer(int km) {
        return km > 0 && km < MAX_ODOMETER_KM;
    }

    /**
     * Kilometres driven from the previous session to this one, or {@code null}.
     *
     * @param startKm     this session's start odometer
     * @param endKm       this session's end odometer (used only if the start is unknown)
     * @param prevStartKm the immediately preceding session's start odometer
     * @param prevEndKm   the immediately preceding session's end odometer
     */
    public static Integer kmSinceLastCharge(int startKm, int endKm, int prevStartKm, int prevEndKm) {
        int current = isValidOdometer(startKm) ? startKm
                : (isValidOdometer(endKm) ? endKm : -1);
        if (current < 0) return null;

        int previous = -1;
        if (isValidOdometer(prevEndKm) && prevEndKm <= current
                && (!isValidOdometer(prevStartKm) || prevEndKm >= prevStartKm)) {
            previous = prevEndKm;
        } else if (isValidOdometer(prevStartKm)) {
            previous = prevStartKm;
        }
        if (previous < 0) return null;

        int km = current - previous;
        if (km < 0 || km >= MAX_PLAUSIBLE_KM) return null;
        return km;
    }
}
