package com.overdrive.app.rails.host;

import androidx.annotation.Nullable;

import com.overdrive.app.byd.AcVentControl;
import com.overdrive.rails.VehicleSnapshot;

import static com.overdrive.rails.VehicleSnapshot.NO;
import static com.overdrive.rails.VehicleSnapshot.UNKNOWN;
import static com.overdrive.rails.VehicleSnapshot.YES;

/**
 * climate-vents: BYD's electric front vents between core ({@link AcVentControl}) and the launcher's rails: the snapshot's
 * mode codes for the climate page's names, when the reader reads the vents (only while a launcher's climate panel shows
 * them, WidgetsContract.INTEREST_AIR_VENTS), how a reading lands in the snapshot, and how a vent command reads back.
 * Pure: AirVentRoutesTest.
 */
final class AirVents {
    /** While a panel shows them, the vents are read this often (as the climate's live reads), and after a command. */
    static final long READ_MS = 2_000L;
    /** A direction reads back as sent within this many degrees: a vent's motor may stop a degree or two short. */
    static final int AIM_SLACK = 2;
    /** A car's NO (no electric vents) is believed once it has held this long: its AC may answer 0 before it reports. */
    static final long NO_CONFIRM_MS = 4_000L;
    /** What a reading does to the snapshot's modes and aims ({@link #action}). */
    static final int KEEP = 0, FILL = 1, CLEAR = 2;

    private AirVents() {}

    /** The climate page's mode (AcVentControl.MODE_*) of a snapshot code (VehicleSnapshot.AIR_VENT_*), or null. */
    @Nullable
    static String modeName(int code) {
        switch (code) {
            case VehicleSnapshot.AIR_VENT_OFF: return AcVentControl.MODE_OFF;
            case VehicleSnapshot.AIR_VENT_SWING: return AcVentControl.MODE_SWING;
            case VehicleSnapshot.AIR_VENT_FREE: return AcVentControl.MODE_FREE;
            case VehicleSnapshot.AIR_VENT_FOCUS: return AcVentControl.MODE_FOCUS;
            case VehicleSnapshot.AIR_VENT_AVOID: return AcVentControl.MODE_AVOID;
            default: return null;
        }
    }

    /** The snapshot code of a climate page's mode, UNKNOWN for none. */
    static int modeCode(@Nullable String name) {
        if (name == null) return UNKNOWN;
        switch (name) {
            case AcVentControl.MODE_OFF: return VehicleSnapshot.AIR_VENT_OFF;
            case AcVentControl.MODE_SWING: return VehicleSnapshot.AIR_VENT_SWING;
            case AcVentControl.MODE_FREE: return VehicleSnapshot.AIR_VENT_FREE;
            case AcVentControl.MODE_FOCUS: return VehicleSnapshot.AIR_VENT_FOCUS;
            case AcVentControl.MODE_AVOID: return VehicleSnapshot.AIR_VENT_AVOID;
            default: return UNKNOWN;
        }
    }

    /** AcVentControl's side (SIDE_DRIVER 1, SIDE_PASSENGER 2) of a rails seat (VehicleSnapshot.SEAT_*), or -1. */
    static int side(int seat) {
        if (seat == VehicleSnapshot.SEAT_DRIVER) return AcVentControl.SIDE_DRIVER;
        if (seat == VehicleSnapshot.SEAT_PASSENGER) return AcVentControl.SIDE_PASSENGER;
        return -1;
    }

    /**
     * The snapshot's airVents from one reading ({@code supported}, AcVentControl.supportState's): DiLink 5 has no route
     * for them (NO); else the car's answer, UNKNOWN when it gave none (the last answer then stands).
     */
    static int fitted(@Nullable Boolean supported, boolean di5) {
        if (di5) return NO;
        if (supported == null) return UNKNOWN;
        return supported ? YES : NO;
    }

    /**
     * The snapshot's airVents after a read that answered {@code fitted} (YES, NO, UNKNOWN for no answer), given what it
     * said before ({@code was}) and since when the car has answered NO ({@code noSince}, uptime): a YES at once, a NO
     * once it has held {@link #NO_CONFIRM_MS}, else what it said.
     */
    static int settle(int was, int fitted, long noSince, long now) {
        if (fitted == YES) return YES;
        if (fitted == NO) return now - noSince >= NO_CONFIRM_MS ? NO : was;
        return was;
    }

    /**
     * What a reading does to the snapshot's modes and aims: {@link #FILL} from a car that has the vents ({@code fitted},
     * the snapshot's word after it) and answered ({@code supported} TRUE); {@link #CLEAR} on a car that has none, or with
     * nothing read ({@code read} false); else {@link #KEEP} the last ones (no answer, or a NO not believed yet).
     */
    static int action(boolean read, @Nullable Boolean supported, int fitted) {
        if (!read || fitted == NO) return CLEAR;
        return fitted == YES && Boolean.TRUE.equals(supported) ? FILL : KEEP;
    }

    /** The snapshot's airVents while nothing is read: DiLink 5 none, a car that is off unknown. */
    static int idleFitted(boolean di5) {
        return di5 ? NO : UNKNOWN;
    }

    /**
     * Whether the reader reads the vents now (the car being on, not DiLink 5): only while a panel shows them
     * ({@code shown}); then at once on {@code refresh} (a command ended, the panel just opened) and every
     * {@link #READ_MS}.
     */
    static boolean due(boolean shown, boolean refresh, long now, long at) {
        if (!shown) return false;
        return refresh || at == 0L || now - at >= READ_MS || now < at;
    }

    /**
     * One reading into the snapshot's fields, on a car that has the vents ({@code fitted} YES; else all unknown): each
     * side's mode and each vent's direction (UNKNOWN where none was read), and each vent's reach for its drive side
     * ({@code rhd}), {left, right, down, up} in vent order.
     */
    static void fill(AcVentControl.Reading r, int fitted, boolean rhd, int[] mode, int[] h, int[] v, int[] range) {
        boolean has = fitted == YES;
        for (int s = 0; s < 2; s++) mode[s] = has ? modeCode(r.mode[s]) : UNKNOWN;
        for (int vent = 0; vent < AcVentControl.VENT_COUNT; vent++) {
            h[vent] = has && r.h[vent] != Integer.MIN_VALUE ? r.h[vent] : UNKNOWN;
            v[vent] = has && r.v[vent] != Integer.MIN_VALUE ? r.v[vent] : UNKNOWN;
            int[] reach = has ? AcVentControl.angleRange(vent, rhd) : null;
            for (int i = 0; i < 4; i++) range[vent * 4 + i] = reach != null ? reach[i] : UNKNOWN;
        }
    }

    /** Nothing read: every mode, direction and reach unknown. */
    static void clear(int[] mode, int[] h, int[] v, int[] range) {
        java.util.Arrays.fill(mode, UNKNOWN);
        java.util.Arrays.fill(h, UNKNOWN);
        java.util.Arrays.fill(v, UNKNOWN);
        java.util.Arrays.fill(range, UNKNOWN);
    }

    /** A mode command's read-back: the side's mode now ({@code read}) against the code asked for. */
    static int modeReadback(@Nullable String read, int want) {
        int got = modeCode(read);
        if (got == UNKNOWN || modeName(want) == null) return UNKNOWN;
        return got == want ? YES : NO;
    }

    /**
     * A direction command's read-back: the vent's degrees now ({@code readH}, {@code readV}; Integer.MIN_VALUE where the
     * car gave none) against those sent ({@code h}, {@code v}, as the path clamped them).
     */
    static int directionReadback(int readH, int readV, int h, int v) {
        if (readH == Integer.MIN_VALUE || readV == Integer.MIN_VALUE) return UNKNOWN;
        return Math.abs(readH - h) <= AIM_SLACK && Math.abs(readV - v) <= AIM_SLACK ? YES : NO;
    }
}
