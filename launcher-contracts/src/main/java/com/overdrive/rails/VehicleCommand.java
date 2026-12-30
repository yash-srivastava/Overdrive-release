package com.overdrive.rails;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;

/**
 * One vehicle command for {@link RailsClient#command}. Core runs it through the same paths as the app's vehicle
 * controls (driving gates, the car's own confirmations) and answers REQUESTED, then CONFIRMED or REVERTED.
 *
 * <p>Arguments by type: CLIMATE_ON takes an optional cabin temperature in {@link #floatArg} (°C, 15..33; NaN for the
 * car's default 22). CLIMATE_SET_TEMP takes the zone in {@link #intArg} (0 both, 1 driver, 2 passenger) and °C in
 * {@link #floatArg}. Types 100..199 are the full climate controls; a core without a route for one answers UNSUPPORTED.
 * Their arguments: a switch takes 1 on / 0 off in {@link #intArg}; a seat takes the seat in {@link #intArg} (0 driver,
 * 1 passenger) and the level in {@link #intArg2} (0 off .. 3); a step takes the signed step in {@link #intArg}.
 * climate-vents: {@link #intArg3}, appended to the parcel, carries a third int (a vent's up angle); an older launcher
 * never sends it and reads 0, an older core skips it.
 */
public final class VehicleCommand implements Parcelable {
    public static final int LOCK = 1;
    public static final int UNLOCK = 2;
    public static final int TRUNK_OPEN = 3;
    public static final int TRUNK_CLOSE = 4;
    public static final int WINDOWS_CLOSE = 5;
    /** Opens every window a crack for ventilation. */
    public static final int WINDOWS_VENT = 6;
    public static final int FLASH_LIGHTS = 7;
    /** Flash and horn. */
    public static final int FIND_CAR = 8;
    public static final int CLIMATE_ON = 9;
    public static final int CLIMATE_OFF = 10;
    public static final int CLIMATE_SET_TEMP = 11;
    /**
     * Turns the centre screen between landscape and portrait, as the rotate key of BYD's own bar does (a car with a
     * rotating screen). No arguments. The car reports no orientation, so core turns it from the one it last asked
     * for; the outcome says the car accepted the request, not that the screen turned. A core older than this command
     * answers UNSUPPORTED ({@code BarContract.VERSION} 5 and later run it).
     */
    public static final int ROTATE_SCREEN = 12;
    /**
     * The driver's seat memory, as the car's door buttons and the app's Vehicle screen: {@link #intArg} is the memory
     * position, 1 or 2. RECALL moves the seat to it, SAVE stores where the seat is now (it moves nothing). Core runs
     * them on the Vehicle screen's own seat path, so its driving gate and the car's own rules apply; CONFIRMED means
     * the car took the request (or it was sent), not that the seat has arrived. REVERTED says why: BLOCKED (driving),
     * NEEDS_POWER, MOVING (the seat is moving), BUSY (one was just sent), UNSUPPORTED (no seat memory on this car). A
     * core older than these answers UNSUPPORTED ({@code BarContract.VERSION} 6 and later run them, and say in
     * {@code BarState.seatMemory} whether this car has seat memory).
     */
    public static final int SEAT_MEMORY_RECALL = 13;
    public static final int SEAT_MEMORY_SAVE = 14;
    /**
     * lights: the head unit's own light switches, as BYD's light panel works them. HEADLIGHTS takes the headlight
     * switch's position in {@link #intArg} (VehicleSnapshot.HEADLIGHTS_OFF …; off only while parked, else REVERTED with
     * BLOCKED). REAR_FOG_LAMP and DAYTIME_LIGHTS take 1 on / 0 off. CONFIRMED once the car's own switch reads so. A core
     * older than these answers UNSUPPORTED ({@code BarContract.VERSION} 12 and later run them).
     */
    public static final int HEADLIGHTS = 15;
    public static final int REAR_FOG_LAMP = 16;
    public static final int DAYTIME_LIGHTS = 17;

    // ── Full climate controls (100..199) ──────────────────────────────────────────────────────────────────────────
    /** Fan speed: {@link #intArg} 1..7. */
    public static final int CLIMATE_SET_FAN = 100;
    /** Fan speed up or down by the signed {@link #intArg}. */
    public static final int CLIMATE_STEP_FAN = 101;
    /** Temperature of zone {@link #intArg} (0 both, 1 driver, 2 passenger) by the signed {@link #floatArg} °C. */
    public static final int CLIMATE_STEP_TEMP = 102;
    /** Switches: 1 on, 0 off in {@link #intArg}. */
    public static final int CLIMATE_SET_AUTO = 103;
    public static final int CLIMATE_SET_SYNC = 104;
    /** Fan only, compressor off. */
    public static final int CLIMATE_SET_FAN_ONLY = 105;
    public static final int CLIMATE_SET_RECIRC = 106;
    /** {@link #intArg} 0 front / 1 rear, {@link #intArg2} 1 on / 0 off. */
    public static final int CLIMATE_SET_DEFROST = 107;
    /** Airflow mode in {@link #intArg}: the raw code of {@code VehicleSnapshot.airDirection}. */
    public static final int CLIMATE_SET_AIRFLOW = 108;
    public static final int CLIMATE_SET_MAX_COOL = 109;
    public static final int CLIMATE_SET_PURIFY = 110;
    public static final int CLIMATE_SET_STEERING_HEAT = 111;
    /**
     * Seat {@link #intArg} (0 driver, 1 passenger), level {@link #intArg2}: 0 off, 1 low, 2 high, as the car reports
     * them in {@code VehicleSnapshot.seatHeat}/{@code seatVent}, and 3 on a seat whose top level
     * ({@code VehicleSnapshot.seatHeatTop}/{@code seatVentTop}) is 3. Core answers any other level INVALID.
     */
    public static final int SEAT_SET_HEAT = 112;
    public static final int SEAT_SET_VENT = 113;
    /**
     * climate-vents: a side's front vents (BYD's electric vents): {@link #intArg} the seat (0 driver, 1 passenger),
     * {@link #intArg2} the mode, VehicleSnapshot.AIR_VENT_OFF … AIR_VENT_AVOID. Read back from the car's mode flags.
     */
    public static final int CLIMATE_SET_AIR_VENT_MODE = 114;
    /**
     * climate-vents: points one front vent (the car takes it in Free): {@link #intArg} the vent
     * (VehicleSnapshot.AIR_VENT_DRIVER_LEFT …), {@link #intArg2} degrees right and {@link #intArg3} degrees up of straight
     * ahead, each within ±VehicleSnapshot.AIR_VENT_DEGREES. Core clamps them to the vent's reach and reads them back.
     */
    public static final int CLIMATE_SET_AIR_VENT_DIRECTION = 115;
    /**
     * rear-ac: the rear A/C of a car that has one (VehicleSnapshot.rearAc): on (1) or off (0) in {@link #intArg}. The car
     * takes about five seconds to carry it out; core confirms it once it reads so.
     */
    public static final int CLIMATE_SET_REAR = 116;
    /**
     * rear-ac: the rear fan's level in {@link #intArg}, 1 .. VehicleSnapshot.rearFanTop. Core sends the level alone: a rear
     * A/C that is off is started with {@link #CLIMATE_SET_REAR}.
     */
    public static final int CLIMATE_SET_REAR_FAN = 117;
    /** rear-ac: locks (1) or frees (0) the passengers' own rear panel. */
    public static final int CLIMATE_SET_REAR_LOCK = 118;

    /** Set by {@link RailsClient}; unique per client. */
    public long requestId;
    public int type;
    public int intArg;
    public int intArg2;
    public float floatArg = Float.NaN;
    /** climate-vents: appended on the wire after {@link #floatArg}. */
    public int intArg3;

    public VehicleCommand() {}

    public VehicleCommand(int type) {
        this.type = type;
    }

    @NonNull
    public static VehicleCommand of(int type) {
        return new VehicleCommand(type);
    }

    /** Climate on at {@code tempC} (NaN: the car's default). */
    @NonNull
    public static VehicleCommand climateOn(float tempC) {
        VehicleCommand c = new VehicleCommand(CLIMATE_ON);
        c.floatArg = tempC;
        return c;
    }

    /** Set temperature for {@code zone} (0 both, 1 driver, 2 passenger). */
    @NonNull
    public static VehicleCommand setTemperature(int zone, float tempC) {
        VehicleCommand c = new VehicleCommand(CLIMATE_SET_TEMP);
        c.intArg = zone;
        c.floatArg = tempC;
        return c;
    }

    /** A climate switch (CLIMATE_SET_AUTO, _SYNC, _FAN_ONLY, _RECIRC, _MAX_COOL, _PURIFY, _STEERING_HEAT, _REAR, _REAR_LOCK). */
    @NonNull
    public static VehicleCommand climateSwitch(int type, boolean on) {
        VehicleCommand c = new VehicleCommand(type);
        c.intArg = on ? 1 : 0;
        return c;
    }

    /**
     * Seat heat or vent (SEAT_SET_HEAT, SEAT_SET_VENT) for {@code seat} (0 driver, 1 passenger) at {@code level} (0 off,
     * 1 low, 2 high, 3 a third level where the seat has one).
     */
    @NonNull
    public static VehicleCommand seat(int type, int seat, int level) {
        VehicleCommand c = new VehicleCommand(type);
        c.intArg = seat;
        c.intArg2 = level;
        return c;
    }

    /** climate-vents: {@code seat}'s (0 driver, 1 passenger) front vents to {@code mode} (VehicleSnapshot.AIR_VENT_*). */
    @NonNull
    public static VehicleCommand airVentMode(int seat, int mode) {
        VehicleCommand c = new VehicleCommand(CLIMATE_SET_AIR_VENT_MODE);
        c.intArg = seat;
        c.intArg2 = mode;
        return c;
    }

    /** climate-vents: points front vent {@code vent} {@code right} degrees right and {@code up} degrees up. */
    @NonNull
    public static VehicleCommand airVentDirection(int vent, int right, int up) {
        VehicleCommand c = new VehicleCommand(CLIMATE_SET_AIR_VENT_DIRECTION);
        c.intArg = vent;
        c.intArg2 = right;
        c.intArg3 = up;
        return c;
    }

    /** lights: the headlight switch to {@code position} (VehicleSnapshot.HEADLIGHTS_*). */
    @NonNull
    public static VehicleCommand headlights(int position) {
        VehicleCommand c = new VehicleCommand(HEADLIGHTS);
        c.intArg = position;
        return c;
    }

    /** lights: a lamp of its own switch (REAR_FOG_LAMP, DAYTIME_LIGHTS). */
    @NonNull
    public static VehicleCommand lamp(int type, boolean on) {
        VehicleCommand c = new VehicleCommand(type);
        c.intArg = on ? 1 : 0;
        return c;
    }

    /** Recalls ({@code save} false) or saves the driver's seat memory position {@code position} (1 or 2). */
    @NonNull
    public static VehicleCommand seatMemory(boolean save, int position) {
        VehicleCommand c = new VehicleCommand(save ? SEAT_MEMORY_SAVE : SEAT_MEMORY_RECALL);
        c.intArg = position;
        return c;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = ParcelGroups.begin(p);
        p.writeLong(requestId);
        p.writeInt(type);
        p.writeInt(intArg);
        p.writeInt(intArg2);
        p.writeFloat(floatArg);
        p.writeInt(intArg3); // climate-vents: appended
        ParcelGroups.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = ParcelGroups.open(p);
        requestId = ParcelGroups.readLong(p, end, 0L);
        type = ParcelGroups.readInt(p, end, 0);
        intArg = ParcelGroups.readInt(p, end, 0);
        intArg2 = ParcelGroups.readInt(p, end, 0);
        floatArg = ParcelGroups.readFloat(p, end, Float.NaN);
        intArg3 = ParcelGroups.readInt(p, end, 0); // climate-vents: an older launcher's has none
        ParcelGroups.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<VehicleCommand> CREATOR = new Creator<VehicleCommand>() {
        @Override
        public VehicleCommand createFromParcel(Parcel in) {
            VehicleCommand c = new VehicleCommand();
            c.readFrom(in);
            return c;
        }

        @Override
        public VehicleCommand[] newArray(int size) {
            return new VehicleCommand[size];
        }
    };

    /** A short English name of a type, for logs. */
    @NonNull
    public static String typeName(int type) {
        switch (type) {
            case LOCK: return "lock";
            case UNLOCK: return "unlock";
            case TRUNK_OPEN: return "trunk-open";
            case TRUNK_CLOSE: return "trunk-close";
            case WINDOWS_CLOSE: return "windows-close";
            case WINDOWS_VENT: return "windows-vent";
            case FLASH_LIGHTS: return "flash";
            case FIND_CAR: return "find-car";
            case CLIMATE_ON: return "climate-on";
            case CLIMATE_OFF: return "climate-off";
            case CLIMATE_SET_TEMP: return "climate-set-temp";
            case ROTATE_SCREEN: return "rotate-screen";
            case SEAT_MEMORY_RECALL: return "seat-memory-recall";
            case SEAT_MEMORY_SAVE: return "seat-memory-save";
            case HEADLIGHTS: return "headlights";
            case REAR_FOG_LAMP: return "rear-fog-lamp";
            case DAYTIME_LIGHTS: return "daytime-lights";
            case CLIMATE_SET_FAN: return "climate-set-fan";
            case CLIMATE_STEP_FAN: return "climate-step-fan";
            case CLIMATE_STEP_TEMP: return "climate-step-temp";
            case CLIMATE_SET_AUTO: return "climate-auto";
            case CLIMATE_SET_SYNC: return "climate-sync";
            case CLIMATE_SET_FAN_ONLY: return "climate-fan-only";
            case CLIMATE_SET_RECIRC: return "climate-recirc";
            case CLIMATE_SET_DEFROST: return "climate-defrost";
            case CLIMATE_SET_AIRFLOW: return "climate-airflow";
            case CLIMATE_SET_MAX_COOL: return "climate-max-cool";
            case CLIMATE_SET_PURIFY: return "climate-purify";
            case CLIMATE_SET_STEERING_HEAT: return "steering-heat";
            case SEAT_SET_HEAT: return "seat-heat";
            case SEAT_SET_VENT: return "seat-vent";
            case CLIMATE_SET_AIR_VENT_MODE: return "air-vent-mode";
            case CLIMATE_SET_AIR_VENT_DIRECTION: return "air-vent-direction";
            case CLIMATE_SET_REAR: return "climate-rear";
            case CLIMATE_SET_REAR_FAN: return "climate-rear-fan";
            case CLIMATE_SET_REAR_LOCK: return "climate-rear-lock";
            default: return "type-" + type;
        }
    }

    @NonNull
    @Override
    public String toString() {
        return "VehicleCommand{" + typeName(type) + " #" + requestId + " int=" + intArg + "/" + intArg2
                + (intArg3 != 0 ? "/" + intArg3 : "") + " float=" + floatArg + "}";
    }
}
