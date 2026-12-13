package com.overdrive.app.rails.host;

import com.overdrive.app.byd.BydVehicleData;

import static com.overdrive.rails.VehicleSnapshot.NO;
import static com.overdrive.rails.VehicleSnapshot.UNKNOWN;
import static com.overdrive.rails.VehicleSnapshot.YES;

/**
 * seatcaps: whether each front seat has a heater and ventilation, as the car tells core, for the launcher's seat
 * controls ({@code VehicleSnapshot.seatHeatFitted} and {@code seatVentFitted}): YES, NO or UNKNOWN per seat and
 * function.
 *
 * <ul>
 * <li>YES: the seat reported a level above off (a read or an event), or DiLink 5's seat configuration says it has it.</li>
 * <li>NO: DiLink 5's configuration says it hasn't; or on DiLink 3/4, BYD's getter answers its "not available" value
 * (65535) {@link #MIN_READS} times in a row, over at least {@link #MIN_SPAN_MS}, while the car is on. A seat that ever
 * answered a level, off included, has the register, so it never counts as missing.</li>
 * <li>UNKNOWN otherwise: no answer is not an answer, and neither is a refused command.</li>
 * </ul>
 *
 * A "not available" run counts within one drive: the car going off starts it again ({@link #carOff}). Pure; the rails
 * reader's thread.
 */
final class SeatFitment {
    /** BYD's answer for a setting this car hasn't got. */
    static final int NOT_AVAILABLE = 65535;
    /** A "not available" run needs this many answers in a row... */
    static final int MIN_READS = 5;
    /** ...over at least this long while the car is on. */
    static final long MIN_SPAN_MS = 60_000L;

    // per channel (seat * 2, plus 1 for ventilation)
    private final boolean[] present = new boolean[4];
    private final boolean[] answered = new boolean[4];
    private final boolean[] missing = new boolean[4];
    private final int[] runReads = new int[4];
    private final long[] runSince = new long[4];
    private final int[] config = {UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN};

    static int channel(int seat, boolean heat) {
        return seat * 2 + (heat ? 0 : 1);
    }

    /** A level the car reported for [seat] (0 off .. 3 max): one above off proves the seat has it. */
    void level(int seat, boolean heat, int level) {
        if (level >= 1 && level <= 3) present[channel(seat, heat)] = true;
    }

    /** DiLink 5's seat configuration for [seat]: 1 fitted, 0 not fitted, anything else unknown. */
    void config(int seat, boolean heat, int value) {
        config[channel(seat, heat)] = value == 1 ? YES : value == 0 ? NO : UNKNOWN;
    }

    /**
     * BYD's getter's raw answer for [seat] ([raw]: 1 off, 2 low, 3 high, 4 max cooling, 65535 not available,
     * {@link BydVehicleData#UNAVAILABLE} for none), read at [nowMs] while the car is on.
     */
    void read(int seat, boolean heat, int raw, long nowMs) {
        int c = channel(seat, heat);
        if (raw >= 1 && raw <= (heat ? 3 : 4)) {
            answered[c] = true;
            if (raw > 1) present[c] = true;
            runReads[c] = 0;
            missing[c] = false;
            return;
        }
        if (raw == BydVehicleData.UNAVAILABLE) return; // no answer says nothing either way
        if (raw != NOT_AVAILABLE) {
            runReads[c] = 0; // something else: not the same answer every time
            return;
        }
        if (runReads[c] == 0) runSince[c] = nowMs;
        runReads[c]++;
        if (runReads[c] >= MIN_READS && nowMs - runSince[c] >= MIN_SPAN_MS) missing[c] = true;
    }

    /** The car went off, or a new drive began: "not available" runs start again. */
    void carOff() {
        for (int c = 0; c < 4; c++) {
            runReads[c] = 0;
            missing[c] = false;
        }
    }

    /** YES, NO or UNKNOWN for [seat]'s heating ([heat]) or ventilation. */
    int fitted(int seat, boolean heat) {
        int c = channel(seat, heat);
        if (present[c] || config[c] == YES) return YES;
        if (config[c] == NO) return NO;
        return missing[c] && !answered[c] ? NO : UNKNOWN;
    }

    /** Whether [seat]'s getter can still tell anything this drive (none is read again once it has). */
    boolean wantsRead(int seat, boolean heat) {
        int c = channel(seat, heat);
        return !present[c] && !answered[c] && !missing[c];
    }
}
