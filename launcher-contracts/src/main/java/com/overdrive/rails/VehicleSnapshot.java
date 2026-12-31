package com.overdrive.rails;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * The car's state as core sees it, in groups ({@code GROUP_*}). Core sends only the groups that changed, at most 20
 * times a second; {@link #changed} names the groups a parcel carries. {@link RailsClient} merges them into one
 * snapshot, which it hands to listeners on the main thread with the groups that changed.
 *
 * <p>Unknown values: ints are {@link #UNKNOWN}, floats NaN, strings null. Yes/no fields hold {@link #YES},
 * {@link #NO} or {@link #UNKNOWN}. A value core cannot read is never guessed. Fields are public for allocation-free
 * reads; a snapshot handed to a listener belongs to the client and must not be changed (use {@link #copy()} to keep
 * one). Not thread-safe.
 *
 * <p>Wire format: a header (seq, atMs, changed), then one size-prefixed section per group in {@code changed}, in bit
 * order. Fields are only ever appended to a section, so newer and older versions read each other.
 */
public final class VehicleSnapshot implements Parcelable {

    /** The unknown value of every int field. */
    public static final int UNKNOWN = Integer.MIN_VALUE;
    public static final int NO = 0;
    public static final int YES = 1;

    // ── Groups ───────────────────────────────────────────────────────────────────────────────────────────────────
    /** gear, speedKmh, ready, acc, powerLevel, packPowerKw. */
    public static final int GROUP_DRIVE = 1;
    /** socPct … aux12V: charge, range, pack and 12 V battery. */
    public static final int GROUP_ENERGY = 1 << 1;
    /** Locks, doors, windows, boot, charge port, mirrors. */
    public static final int GROUP_BODY = 1 << 2;
    /** Pressure, temperature and state per tyre. */
    public static final int GROUP_TYRES = 1 << 3;
    /** Climate, seats, defrost, cabin air. */
    public static final int GROUP_CLIMATE = 1 << 4;
    /** Cruise, lane assist, speed limit, blind spot. */
    public static final int GROUP_ADAS = 1 << 5;
    /** Exterior lamps. */
    public static final int GROUP_LAMPS = 1 << 6;
    /** Sentry state and the latest event. */
    public static final int GROUP_SENTRY = 1 << 7;
    /** Environment: night by the sun, the car's light sensor. */
    public static final int GROUP_ENV = 1 << 8;
    /**
     * The selected car model, its paint and name; the car's ambient light colours (lv2-ambientaccent); OverDrive's app
     * language (applang).
     */
    public static final int GROUP_VEHICLE = 1 << 9;
    /** Core's load: camera recording and SoC thermal level, for the launcher's fidelity gate. */
    public static final int GROUP_FIDELITY = 1 << 10;
    public static final int GROUP_COUNT = 11;
    public static final int GROUPS_ALL = (1 << GROUP_COUNT) - 1;

    // ── Value constants ──────────────────────────────────────────────────────────────────────────────────────────
    public static final int GEAR_P = 1, GEAR_R = 2, GEAR_N = 3, GEAR_D = 4, GEAR_M = 5, GEAR_S = 6;

    /** powerLevel: off, accessory, on, ready to drive. */
    public static final int POWER_OFF = 0, POWER_ACC = 1, POWER_ON = 2, POWER_OK = 3;

    /** chargeState. */
    public static final int CHARGE_UNPLUGGED = 0;
    public static final int CHARGE_PLUGGED = 1;
    public static final int CHARGE_CHARGING = 2;
    /** Supplying power out of the car (vehicle-to-load). */
    public static final int CHARGE_DISCHARGING = 3;

    /** lockScope: what {@link #locked} describes. */
    public static final int LOCK_SCOPE_UNKNOWN = 0;
    public static final int LOCK_SCOPE_VEHICLE = 1;
    /** Only the driver's door is known. */
    public static final int LOCK_SCOPE_DRIVER_DOOR = 2;

    /** doorsOpen and doorsKnown bits, by physical position. */
    public static final int DOOR_FRONT_LEFT = 1, DOOR_FRONT_RIGHT = 1 << 1, DOOR_REAR_LEFT = 1 << 2,
            DOOR_REAR_RIGHT = 1 << 3, DOOR_HOOD = 1 << 4;

    /** Array index of windowPct, tyre and seat arrays. */
    public static final int FRONT_LEFT = 0, FRONT_RIGHT = 1, REAR_LEFT = 2, REAR_RIGHT = 3;
    public static final int SEAT_DRIVER = 0, SEAT_PASSENGER = 1;

    /** tyreState. */
    public static final int TYRE_OK = 0, TYRE_LOW = 1, TYRE_HIGH = 2, TYRE_CRITICAL = 3;

    /** laneWarn bits: a lane-departure warning on that side. */
    public static final int LANE_WARN_LEFT = 1, LANE_WARN_RIGHT = 1 << 1;

    /** lamps and lampsKnown bits. */
    public static final int LAMP_LOW_BEAM = 1, LAMP_HIGH_BEAM = 1 << 1, LAMP_FRONT_FOG = 1 << 2,
            LAMP_REAR_FOG = 1 << 3, LAMP_HAZARD = 1 << 4, LAMP_DRL = 1 << 5, LAMP_TURN_LEFT = 1 << 6,
            LAMP_TURN_RIGHT = 1 << 7;

    /** lights: headlights, the head unit's headlight switch, as the car numbers its positions. */
    public static final int HEADLIGHTS_OFF = 1, HEADLIGHTS_AUTO = 2, HEADLIGHTS_POSITION = 3, HEADLIGHTS_DIPPED = 4;

    /** sentryLastEventKind: the headline of the latest event. */
    public static final int EVENT_NONE = 0, EVENT_MOTION = 1, EVENT_PERSON = 2, EVENT_VEHICLE = 3, EVENT_BIKE = 4,
            EVENT_ANIMAL = 5;

    /** thermalLevel. */
    public static final int THERMAL_NORMAL = 0, THERMAL_WARM = 1, THERMAL_HOT = 2, THERMAL_CRITICAL = 3;

    /** lv2-drive2: energyMode, a plug-in hybrid's EV/HEV choice as the car's cluster shows it. */
    public static final int ENERGY_MODE_EV = 1, ENERGY_MODE_HEV = 2;

    /** applang: {@link #appLanguage} while OverDrive follows the system's language. */
    public static final String LANGUAGE_AUTO = "auto";

    /**
     * climate-vents: {@link #airVentMode}: BYD's front vent modes. Swing sweeps them side to side, Free holds where each
     * was pointed ({@link #airVentH}, {@link #airVentV}), Focus aims them at the side's occupant, Avoid away, Off closes.
     */
    public static final int AIR_VENT_OFF = 0, AIR_VENT_SWING = 1, AIR_VENT_FREE = 2, AIR_VENT_FOCUS = 3,
            AIR_VENT_AVOID = 4;
    /** climate-vents: the front vents' index: each seat's left and right vent, as the car numbers them. */
    public static final int AIR_VENT_DRIVER_LEFT = 0, AIR_VENT_DRIVER_RIGHT = 1, AIR_VENT_PASSENGER_LEFT = 2,
            AIR_VENT_PASSENGER_RIGHT = 3;
    /** climate-vents: a vent's direction runs from -this to this degrees on both axes (a vent's own reach is less). */
    public static final int AIR_VENT_DEGREES = 40;

    // ── Header ───────────────────────────────────────────────────────────────────────────────────────────────────
    /** Core's send sequence; grows by one per parcel. */
    public long seq;
    /** Wall-clock ms when core sampled this state. */
    public long atMs;
    /** On the wire: the groups this parcel carries. */
    public int changed;
    /** Set by the client: true while this state comes from a live core, false when served from the disk cache. */
    public boolean live;

    // ── DRIVE ────────────────────────────────────────────────────────────────────────────────────────────────────
    /** GEAR_* or UNKNOWN. */
    public int gear;
    public float speedKmh;
    /** The car is ready to drive (power level OK). */
    public int ready;
    /** The ignition (ACC) is on. */
    public int acc;
    /** POWER_* or UNKNOWN. */
    public int powerLevel;
    /**
     * Signed high-voltage pack power: positive while drawing, negative while regenerating or charging. DiLink 3/4 have
     * no pack reading: there it is the engine device's, a battery-electric car's bus power or a plug-in hybrid's drive
     * power (its cluster's figure).
     */
    public float packPowerKw;
    /**
     * lv2-drive2: the brakes are on (the pedal is pressed, or the stop lamps are lit), as Custom Layouts reads them;
     * UNKNOWN while the car doesn't say.
     */
    public int brake;

    // ── ENERGY ───────────────────────────────────────────────────────────────────────────────────────────────────
    public float socPct;
    /** Electric plus fuel range. */
    public int rangeKm;
    public int elecRangeKm;
    /** lv2-drive2 (appended last on the wire): ENERGY_MODE_EV or ENERGY_MODE_HEV on a plug-in hybrid, else UNKNOWN. */
    public int energyMode;
    /** Plug-in hybrids only. */
    public int fuelRangeKm;
    public float fuelPct;
    /** CHARGE_* or UNKNOWN. */
    public int chargeState;
    /** Measured charge power; NaN while not charging or not measured (never a nominal figure). */
    public float chargeKw;
    /** Charge limit the car stops at. */
    public int chargeTargetPct;
    /** Minutes to full for the running session. */
    public int chargeEtaMin;
    /** YES on a DC fast charger, NO on AC. */
    public int chargeDc;
    public float cellMinV;
    public float cellMaxV;
    public float packTempC;
    /** Battery health. */
    public float sohPct;
    /** 12 V battery. */
    public float aux12V;

    // ── BODY ─────────────────────────────────────────────────────────────────────────────────────────────────────
    public int locked;
    /** LOCK_SCOPE_*: whether {@link #locked} covers the whole car or only the driver's door. */
    public int lockScope;
    /** DOOR_* bits that are open, among {@link #doorsKnown}. */
    public int doorsOpen;
    /** DOOR_* bits whose state is known. */
    public int doorsKnown;
    /** Opening 0 (closed) .. 100 per window, indexed FRONT_LEFT .. REAR_RIGHT by physical position. */
    public final int[] windowPct = new int[4];
    public int sunroofPct;
    public int bootOpen;
    /** The charge port flap. */
    public int chargePortOpen;
    public int mirrorsFolded;

    // ── TYRES ────────────────────────────────────────────────────────────────────────────────────────────────────
    /** kPa, indexed FRONT_LEFT .. REAR_RIGHT. */
    public final int[] tyreKpa = new int[4];
    public final int[] tyreTempC = new int[4];
    /** TYRE_* per tyre, judged by core against the owner's limits and the car's own tyre warnings. */
    public final int[] tyreState = new int[4];
    /** The owner's advisory band across both axles. */
    public int tyreLowKpa;
    public int tyreHighKpa;

    // ── CLIMATE ──────────────────────────────────────────────────────────────────────────────────────────────────
    public int climateOn;
    public int climateAuto;
    /** Set temperature, °C. */
    public float driverTempC;
    public float passengerTempC;
    /** Passenger follows driver. */
    public int sync;
    public int fanLevel;
    /** The A/C compressor. */
    public int acCompressor;
    public int recirc;
    /** Fan only, no compressor. */
    public int ventOnly;
    /** The car's raw air-direction mode. */
    public int airDirection;
    /** 0 off, 1 low, 2 high, 3 a third level on a seat that has one; indexed SEAT_DRIVER, SEAT_PASSENGER. */
    public final int[] seatHeat = new int[2];
    public final int[] seatVent = new int[2];
    public int steeringHeat;
    public int defrostFront;
    public int defrostRear;
    public float cabinTempC;
    public float outsideTempC;
    /** PM2.5, µg/m³. */
    public int pm25In;
    public int pm25Out;
    /**
     * Temperature zones the front climate has, as the car reports them: 1 (one temperature for the cabin), 2 (driver
     * and passenger), or {@link #UNKNOWN} (not reported, or the car is off).
     */
    public int climateZones;
    /**
     * seatcaps (appended on the wire): whether each front seat has a heater, as the car tells core: YES, NO (the car
     * says it has none, consistently while on), or UNKNOWN (not known yet, or an older core). Indexed SEAT_DRIVER,
     * SEAT_PASSENGER.
     */
    public final int[] seatHeatFitted = new int[2];
    /** seatcaps (appended on the wire): the same for each front seat's ventilation. */
    public final int[] seatVentFitted = new int[2];
    /**
     * climate-parity (appended on the wire): BYD's MAX (max cooling), YES or NO as the car reports it, UNKNOWN where it
     * doesn't (or an older core).
     */
    public int maxCool;
    /**
     * seat-levels (appended on the wire): each front seat's top heating level as core decided it from the car: 2 (off,
     * low, high) or 3 (the seat proved a third level), UNKNOWN from an older core (take 2). Indexed SEAT_DRIVER,
     * SEAT_PASSENGER. Core's seat route refuses a level above it.
     */
    public final int[] seatHeatTop = new int[2];
    /** seat-levels (appended on the wire): the same for each front seat's ventilation. */
    public final int[] seatVentTop = new int[2];
    /**
     * climate-vents (appended on the wire): whether the car's front vents are electric, so core can set their mode and
     * point them: YES, NO (none, or no route for them on this car, as DiLink 5), UNKNOWN (not known yet, an older core).
     * Core reads the vents only while a launcher's climate panel shows them (WidgetsContract.INTEREST_AIR_VENTS) and the
     * car is on; between those reads these fields keep what was read last.
     */
    public int airVents;
    /** climate-vents: each side's vent mode (AIR_VENT_OFF … AIR_VENT_AVOID), UNKNOWN; indexed SEAT_DRIVER, SEAT_PASSENGER. */
    public final int[] airVentMode = new int[2];
    /**
     * climate-vents: each front vent's direction (indexed AIR_VENT_DRIVER_LEFT …): degrees right ({@link #airVentH}) and up
     * ({@link #airVentV}) of straight ahead as the car reads it back, UNKNOWN where it gives no position.
     */
    public final int[] airVentH = new int[4];
    public final int[] airVentV = new int[4];
    /**
     * climate-vents: each vent's reach, four per vent in vent order: the most degrees left (negative), right, down
     * (negative) and up it points, for this car's drive side; UNKNOWN where the car has no electric vents. Core clamps a
     * direction to it.
     */
    public final int[] airVentRange = new int[16];
    /**
     * rear-ac (appended on the wire): whether the car has a rear A/C of its own (the M6), as BYD's climate screen decides
     * it: YES, NO, UNKNOWN (the car doesn't say, or an older core). Known while the car is off too.
     */
    public int rearAc;
    /** rear-ac: the rear fan runs; UNKNOWN while the car is off. */
    public int rearAcOn;
    /** rear-ac: the rear fan's level: 0 while it is off, else 1 .. {@link #rearFanTop}. */
    public int rearFanLevel;
    /** rear-ac: the rear fan's top level, 4 or 7. */
    public int rearFanTop;
    /** rear-ac: the passengers' own rear panel is locked, so only the front screen works it. */
    public int rearAcLocked;

    // ── ADAS ─────────────────────────────────────────────────────────────────────────────────────────────────────
    /** Adaptive cruise engaged. */
    public int accActive;
    public int accSetKmh;
    /** Lane centring engaged. */
    public int laneAssist;
    /** LANE_WARN_* bits, or UNKNOWN. */
    public int laneWarn;
    public int speedLimitKmh;
    /** Blind-spot level per side: 0 clear, 1 or 2 occupied. */
    public int bsdLeft;
    public int bsdRight;

    // ── LAMPS ────────────────────────────────────────────────────────────────────────────────────────────────────
    /** LAMP_* bits that are lit, among {@link #lampsKnown}. */
    public int lamps;
    public int lampsKnown;
    /**
     * lights (appended on the wire): where the head unit's headlight switch stands, HEADLIGHTS_*, which is not what is
     * lit (Auto lights them itself). Core reads the switches only while a launcher's Lights panel shows them
     * (WidgetsContract.INTEREST_LIGHTS) and keeps the last reading otherwise; UNKNOWN before the first.
     */
    public int headlights;
    /** lights: the rear fog lamp's switch is on. */
    public int rearFog;
    /** lights: the daytime running lights are switched on. */
    public int daytimeLights;
    /**
     * lights: whether the screen switches this car's lights, as BYD's own bar decides it: YES; NO where a ring on the
     * stalk does; UNKNOWN (the car doesn't say, or an older core). Known without a panel.
     */
    public int lightsOnScreen;

    // ── SENTRY ───────────────────────────────────────────────────────────────────────────────────────────────────
    public int sentryArmed;
    public int sentryEventsToday;
    /** EVENT_* of the latest event, or UNKNOWN. */
    public int sentryLastEventKind;
    /** Wall-clock ms of the latest event; 0 when there is none. */
    public long sentryLastEventAtMs;
    /** The latest event's headline class as core records it ("person", "vehicle", ...); not for display. */
    @Nullable public String sentryLastEventLabel;
    /**
     * lv2-sentry (appended last on the wire): the latest event's recording id, 32 lowercase hex characters. It names
     * the event's still ({@code IRailsWidgets.sentryStill}) and its clip; null when there is no event.
     */
    @Nullable public String sentryLastEventId;
    /**
     * lv2-sentry (appended last on the wire): YES while core can hand out a still of today's latest event, NO while it
     * cannot (no event today, or the still is not ready yet), UNKNOWN from a core without stills.
     */
    public int sentryLastEventStill;

    // ── ENV ──────────────────────────────────────────────────────────────────────────────────────────────────────
    /** Between sunset and sunrise at the car's position. */
    public int night;
    /**
     * The car's light sensor as BYD reports it (appended on the wire): 1 brightest (over 230 lux) to 5 darkest (under
     * 80 lux), or UNKNOWN (no sensor, or an older core).
     */
    public int lightLevel;

    // ── VEHICLE ──────────────────────────────────────────────────────────────────────────────────────────────────
    /** The selected model id (the car-model manifest's id). */
    @Nullable public String modelId;
    /** The model's display name from the manifest. */
    @Nullable public String modelName;
    /** Paint colour, ARGB; 0 when unknown. */
    public int paintArgb;
    public int phev;
    public int rightHandDrive;
    /** The owner's interior colour for the car pictures, ARGB; 0 for the model's own interior. */
    public int interiorArgb;
    /**
     * lv2-ambientaccent (appended on the wire): the colour the car's interior ambient light shows, opaque ARGB, from its
     * palette; 0 when there is none to show: no ambient light, the light switched off, a palette core doesn't know, or
     * an older core.
     */
    public int ambientArgb;
    /**
     * lv2-ambientaccent (appended on the wire): the colours the car's ambient light can show, opaque ARGB in the car's
     * own order (its colour 1 first); null when core doesn't know them (an older core, or a trim whose palette isn't
     * known). Shared between snapshots: never change it, replace it.
     */
    @Nullable public int[] ambientPalette;
    /**
     * applang (appended on the wire): OverDrive's app language as its language pickers hold it (the app's and the web
     * UI's): a language tag core ships ("de", "zh-TW"), or {@link #LANGUAGE_AUTO} while OverDrive follows the system;
     * null from an older core. The launcher shows its own surfaces in it.
     */
    @Nullable public String appLanguage;

    // ── FIDELITY ─────────────────────────────────────────────────────────────────────────────────────────────────
    /** A camera recording is being written. */
    public int recording;
    /** THERMAL_* or UNKNOWN. */
    public int thermalLevel;
    public float socTempC;

    public VehicleSnapshot() {
        reset();
    }

    /** Every field unknown, header cleared. */
    public void reset() {
        seq = 0L;
        atMs = 0L;
        changed = 0;
        live = false;
        resetGroups(GROUPS_ALL);
    }

    /** Sets the fields of {@code groups} unknown. */
    public void resetGroups(int groups) {
        if ((groups & GROUP_DRIVE) != 0) {
            gear = UNKNOWN; speedKmh = Float.NaN; ready = UNKNOWN; acc = UNKNOWN; powerLevel = UNKNOWN;
            packPowerKw = Float.NaN;
            brake = UNKNOWN; // lv2-drive2
        }
        if ((groups & GROUP_ENERGY) != 0) {
            socPct = Float.NaN; rangeKm = UNKNOWN; elecRangeKm = UNKNOWN; fuelRangeKm = UNKNOWN; fuelPct = Float.NaN;
            chargeState = UNKNOWN; chargeKw = Float.NaN; chargeTargetPct = UNKNOWN; chargeEtaMin = UNKNOWN;
            chargeDc = UNKNOWN; cellMinV = Float.NaN; cellMaxV = Float.NaN; packTempC = Float.NaN; sohPct = Float.NaN;
            aux12V = Float.NaN;
            energyMode = UNKNOWN; // lv2-drive2
        }
        if ((groups & GROUP_BODY) != 0) {
            locked = UNKNOWN; lockScope = LOCK_SCOPE_UNKNOWN; doorsOpen = 0; doorsKnown = 0;
            fill(windowPct, UNKNOWN); sunroofPct = UNKNOWN; bootOpen = UNKNOWN; chargePortOpen = UNKNOWN;
            mirrorsFolded = UNKNOWN;
        }
        if ((groups & GROUP_TYRES) != 0) {
            fill(tyreKpa, UNKNOWN); fill(tyreTempC, UNKNOWN); fill(tyreState, UNKNOWN);
            tyreLowKpa = UNKNOWN; tyreHighKpa = UNKNOWN;
        }
        if ((groups & GROUP_CLIMATE) != 0) {
            climateOn = UNKNOWN; climateAuto = UNKNOWN; driverTempC = Float.NaN; passengerTempC = Float.NaN;
            sync = UNKNOWN; fanLevel = UNKNOWN; acCompressor = UNKNOWN; recirc = UNKNOWN; ventOnly = UNKNOWN;
            airDirection = UNKNOWN; fill(seatHeat, UNKNOWN); fill(seatVent, UNKNOWN); steeringHeat = UNKNOWN;
            defrostFront = UNKNOWN; defrostRear = UNKNOWN; cabinTempC = Float.NaN; outsideTempC = Float.NaN;
            pm25In = UNKNOWN; pm25Out = UNKNOWN; climateZones = UNKNOWN;
            fill(seatHeatFitted, UNKNOWN); fill(seatVentFitted, UNKNOWN); // seatcaps
            maxCool = UNKNOWN; // climate-parity
            fill(seatHeatTop, UNKNOWN); fill(seatVentTop, UNKNOWN); // seat-levels
            airVents = UNKNOWN; fill(airVentMode, UNKNOWN); fill(airVentH, UNKNOWN); fill(airVentV, UNKNOWN); // climate-vents
            fill(airVentRange, UNKNOWN);
            rearAc = UNKNOWN; rearAcOn = UNKNOWN; rearFanLevel = UNKNOWN; rearFanTop = UNKNOWN; rearAcLocked = UNKNOWN; // rear-ac
        }
        if ((groups & GROUP_ADAS) != 0) {
            accActive = UNKNOWN; accSetKmh = UNKNOWN; laneAssist = UNKNOWN; laneWarn = UNKNOWN;
            speedLimitKmh = UNKNOWN; bsdLeft = UNKNOWN; bsdRight = UNKNOWN;
        }
        if ((groups & GROUP_LAMPS) != 0) {
            lamps = 0; lampsKnown = 0;
            headlights = UNKNOWN; rearFog = UNKNOWN; daytimeLights = UNKNOWN; lightsOnScreen = UNKNOWN; // lights
        }
        if ((groups & GROUP_SENTRY) != 0) {
            sentryArmed = UNKNOWN; sentryEventsToday = UNKNOWN; sentryLastEventKind = UNKNOWN;
            sentryLastEventAtMs = 0L; sentryLastEventLabel = null;
            sentryLastEventId = null; sentryLastEventStill = UNKNOWN; // lv2-sentry
        }
        if ((groups & GROUP_ENV) != 0) {
            night = UNKNOWN;
            lightLevel = UNKNOWN;
        }
        if ((groups & GROUP_VEHICLE) != 0) {
            modelId = null; modelName = null; paintArgb = 0; phev = UNKNOWN; rightHandDrive = UNKNOWN;
            interiorArgb = 0;
            ambientArgb = 0; ambientPalette = null; // lv2-ambientaccent
            appLanguage = null; // applang
        }
        if ((groups & GROUP_FIDELITY) != 0) {
            recording = UNKNOWN; thermalLevel = UNKNOWN; socTempC = Float.NaN;
        }
    }

    /** Copies the fields of {@code groups} from {@code o}. The header is left alone. Allocation-free. */
    public void copyFrom(@NonNull VehicleSnapshot o, int groups) {
        if ((groups & GROUP_DRIVE) != 0) {
            gear = o.gear; speedKmh = o.speedKmh; ready = o.ready; acc = o.acc; powerLevel = o.powerLevel;
            packPowerKw = o.packPowerKw;
            brake = o.brake; // lv2-drive2
        }
        if ((groups & GROUP_ENERGY) != 0) {
            socPct = o.socPct; rangeKm = o.rangeKm; elecRangeKm = o.elecRangeKm; fuelRangeKm = o.fuelRangeKm;
            fuelPct = o.fuelPct; chargeState = o.chargeState; chargeKw = o.chargeKw;
            chargeTargetPct = o.chargeTargetPct; chargeEtaMin = o.chargeEtaMin; chargeDc = o.chargeDc;
            cellMinV = o.cellMinV; cellMaxV = o.cellMaxV; packTempC = o.packTempC; sohPct = o.sohPct;
            aux12V = o.aux12V;
            energyMode = o.energyMode; // lv2-drive2
        }
        if ((groups & GROUP_BODY) != 0) {
            locked = o.locked; lockScope = o.lockScope; doorsOpen = o.doorsOpen; doorsKnown = o.doorsKnown;
            System.arraycopy(o.windowPct, 0, windowPct, 0, 4); sunroofPct = o.sunroofPct; bootOpen = o.bootOpen;
            chargePortOpen = o.chargePortOpen; mirrorsFolded = o.mirrorsFolded;
        }
        if ((groups & GROUP_TYRES) != 0) {
            System.arraycopy(o.tyreKpa, 0, tyreKpa, 0, 4);
            System.arraycopy(o.tyreTempC, 0, tyreTempC, 0, 4);
            System.arraycopy(o.tyreState, 0, tyreState, 0, 4);
            tyreLowKpa = o.tyreLowKpa; tyreHighKpa = o.tyreHighKpa;
        }
        if ((groups & GROUP_CLIMATE) != 0) {
            climateOn = o.climateOn; climateAuto = o.climateAuto; driverTempC = o.driverTempC;
            passengerTempC = o.passengerTempC; sync = o.sync; fanLevel = o.fanLevel; acCompressor = o.acCompressor;
            recirc = o.recirc; ventOnly = o.ventOnly; airDirection = o.airDirection;
            System.arraycopy(o.seatHeat, 0, seatHeat, 0, 2); System.arraycopy(o.seatVent, 0, seatVent, 0, 2);
            steeringHeat = o.steeringHeat; defrostFront = o.defrostFront; defrostRear = o.defrostRear;
            cabinTempC = o.cabinTempC; outsideTempC = o.outsideTempC; pm25In = o.pm25In; pm25Out = o.pm25Out;
            climateZones = o.climateZones;
            System.arraycopy(o.seatHeatFitted, 0, seatHeatFitted, 0, 2); // seatcaps
            System.arraycopy(o.seatVentFitted, 0, seatVentFitted, 0, 2);
            maxCool = o.maxCool; // climate-parity
            System.arraycopy(o.seatHeatTop, 0, seatHeatTop, 0, 2); // seat-levels
            System.arraycopy(o.seatVentTop, 0, seatVentTop, 0, 2);
            airVents = o.airVents; System.arraycopy(o.airVentMode, 0, airVentMode, 0, 2); // climate-vents
            System.arraycopy(o.airVentH, 0, airVentH, 0, 4); System.arraycopy(o.airVentV, 0, airVentV, 0, 4);
            System.arraycopy(o.airVentRange, 0, airVentRange, 0, 16);
            rearAc = o.rearAc; rearAcOn = o.rearAcOn; rearFanLevel = o.rearFanLevel; // rear-ac
            rearFanTop = o.rearFanTop; rearAcLocked = o.rearAcLocked;
        }
        if ((groups & GROUP_ADAS) != 0) {
            accActive = o.accActive; accSetKmh = o.accSetKmh; laneAssist = o.laneAssist; laneWarn = o.laneWarn;
            speedLimitKmh = o.speedLimitKmh; bsdLeft = o.bsdLeft; bsdRight = o.bsdRight;
        }
        if ((groups & GROUP_LAMPS) != 0) {
            lamps = o.lamps; lampsKnown = o.lampsKnown;
            headlights = o.headlights; rearFog = o.rearFog; daytimeLights = o.daytimeLights; // lights
            lightsOnScreen = o.lightsOnScreen;
        }
        if ((groups & GROUP_SENTRY) != 0) {
            sentryArmed = o.sentryArmed; sentryEventsToday = o.sentryEventsToday;
            sentryLastEventKind = o.sentryLastEventKind; sentryLastEventAtMs = o.sentryLastEventAtMs;
            sentryLastEventLabel = o.sentryLastEventLabel;
            sentryLastEventId = o.sentryLastEventId; sentryLastEventStill = o.sentryLastEventStill; // lv2-sentry
        }
        if ((groups & GROUP_ENV) != 0) {
            night = o.night;
            lightLevel = o.lightLevel;
        }
        if ((groups & GROUP_VEHICLE) != 0) {
            modelId = o.modelId; modelName = o.modelName; paintArgb = o.paintArgb; phev = o.phev;
            rightHandDrive = o.rightHandDrive; interiorArgb = o.interiorArgb;
            ambientArgb = o.ambientArgb; ambientPalette = o.ambientPalette; // lv2-ambientaccent
            appLanguage = o.appLanguage; // applang
        }
        if ((groups & GROUP_FIDELITY) != 0) {
            recording = o.recording; thermalLevel = o.thermalLevel; socTempC = o.socTempC;
        }
    }

    /** A full, independent copy, header included. */
    @NonNull
    public VehicleSnapshot copy() {
        VehicleSnapshot c = new VehicleSnapshot();
        c.copyFrom(this, GROUPS_ALL);
        c.seq = seq;
        c.atMs = atMs;
        c.changed = changed;
        c.live = live;
        return c;
    }

    /** The groups whose fields differ from {@code o}. Allocation-free. */
    public int differingGroups(@NonNull VehicleSnapshot o) {
        int mask = 0;
        if (gear != o.gear || !same(speedKmh, o.speedKmh) || ready != o.ready || acc != o.acc
                || powerLevel != o.powerLevel || !same(packPowerKw, o.packPowerKw)
                || brake != o.brake) { // lv2-drive2
            mask |= GROUP_DRIVE;
        }
        if (!same(socPct, o.socPct) || rangeKm != o.rangeKm || elecRangeKm != o.elecRangeKm
                || fuelRangeKm != o.fuelRangeKm || !same(fuelPct, o.fuelPct) || chargeState != o.chargeState
                || !same(chargeKw, o.chargeKw) || chargeTargetPct != o.chargeTargetPct
                || chargeEtaMin != o.chargeEtaMin || chargeDc != o.chargeDc || !same(cellMinV, o.cellMinV)
                || !same(cellMaxV, o.cellMaxV) || !same(packTempC, o.packTempC) || !same(sohPct, o.sohPct)
                || !same(aux12V, o.aux12V)
                || energyMode != o.energyMode) { // lv2-drive2
            mask |= GROUP_ENERGY;
        }
        if (locked != o.locked || lockScope != o.lockScope || doorsOpen != o.doorsOpen
                || doorsKnown != o.doorsKnown || !same(windowPct, o.windowPct) || sunroofPct != o.sunroofPct
                || bootOpen != o.bootOpen || chargePortOpen != o.chargePortOpen || mirrorsFolded != o.mirrorsFolded) {
            mask |= GROUP_BODY;
        }
        if (!same(tyreKpa, o.tyreKpa) || !same(tyreTempC, o.tyreTempC) || !same(tyreState, o.tyreState)
                || tyreLowKpa != o.tyreLowKpa || tyreHighKpa != o.tyreHighKpa) {
            mask |= GROUP_TYRES;
        }
        if (climateOn != o.climateOn || climateAuto != o.climateAuto || !same(driverTempC, o.driverTempC)
                || !same(passengerTempC, o.passengerTempC) || sync != o.sync || fanLevel != o.fanLevel
                || acCompressor != o.acCompressor || recirc != o.recirc || ventOnly != o.ventOnly
                || airDirection != o.airDirection || !same(seatHeat, o.seatHeat) || !same(seatVent, o.seatVent)
                || steeringHeat != o.steeringHeat || defrostFront != o.defrostFront || defrostRear != o.defrostRear
                || !same(cabinTempC, o.cabinTempC) || !same(outsideTempC, o.outsideTempC) || pm25In != o.pm25In
                || pm25Out != o.pm25Out || climateZones != o.climateZones
                || !same(seatHeatFitted, o.seatHeatFitted) || !same(seatVentFitted, o.seatVentFitted) // seatcaps
                || maxCool != o.maxCool // climate-parity
                || !same(seatHeatTop, o.seatHeatTop) || !same(seatVentTop, o.seatVentTop) // seat-levels
                || airVents != o.airVents || !same(airVentMode, o.airVentMode) || !same(airVentH, o.airVentH) // climate-vents
                || !same(airVentV, o.airVentV) || !same(airVentRange, o.airVentRange)
                || rearAc != o.rearAc || rearAcOn != o.rearAcOn || rearFanLevel != o.rearFanLevel // rear-ac
                || rearFanTop != o.rearFanTop || rearAcLocked != o.rearAcLocked) {
            mask |= GROUP_CLIMATE;
        }
        if (accActive != o.accActive || accSetKmh != o.accSetKmh || laneAssist != o.laneAssist
                || laneWarn != o.laneWarn || speedLimitKmh != o.speedLimitKmh || bsdLeft != o.bsdLeft
                || bsdRight != o.bsdRight) {
            mask |= GROUP_ADAS;
        }
        if (lamps != o.lamps || lampsKnown != o.lampsKnown || headlights != o.headlights || rearFog != o.rearFog
                || daytimeLights != o.daytimeLights || lightsOnScreen != o.lightsOnScreen) { // lights
            mask |= GROUP_LAMPS;
        }
        if (sentryArmed != o.sentryArmed || sentryEventsToday != o.sentryEventsToday
                || sentryLastEventKind != o.sentryLastEventKind || sentryLastEventAtMs != o.sentryLastEventAtMs
                || !Objects.equals(sentryLastEventLabel, o.sentryLastEventLabel)
                || !Objects.equals(sentryLastEventId, o.sentryLastEventId)
                || sentryLastEventStill != o.sentryLastEventStill) { // lv2-sentry
            mask |= GROUP_SENTRY;
        }
        if (night != o.night || lightLevel != o.lightLevel) {
            mask |= GROUP_ENV;
        }
        if (!Objects.equals(modelId, o.modelId) || !Objects.equals(modelName, o.modelName)
                || paintArgb != o.paintArgb || phev != o.phev || rightHandDrive != o.rightHandDrive
                || interiorArgb != o.interiorArgb
                || ambientArgb != o.ambientArgb || !Arrays.equals(ambientPalette, o.ambientPalette) // lv2-ambientaccent
                || !Objects.equals(appLanguage, o.appLanguage)) { // applang
            mask |= GROUP_VEHICLE;
        }
        if (recording != o.recording || thermalLevel != o.thermalLevel || !same(socTempC, o.socTempC)) {
            mask |= GROUP_FIDELITY;
        }
        return mask;
    }

    // ── Parcel ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** Writes the header with {@code groups} as {@link #changed}, then those groups. Allocation-free. */
    public void writeGroups(@NonNull Parcel p, int groups) {
        groups &= GROUPS_ALL;
        p.writeLong(seq);
        p.writeLong(atMs);
        p.writeInt(groups);
        for (int bit = 0; bit < GROUP_COUNT; bit++) {
            int g = 1 << bit;
            if ((groups & g) == 0) continue;
            int start = ParcelGroups.begin(p);
            writeGroup(p, g);
            ParcelGroups.end(p, start);
        }
    }

    /**
     * Reads a header and the groups it names over this snapshot's fields; other groups keep their values. Sets
     * {@link #changed} to the groups read. Groups from a newer core that this version does not know are skipped.
     */
    public void readGroups(@NonNull Parcel p) {
        seq = p.readLong();
        atMs = p.readLong();
        int groups = p.readInt();
        int known = 0;
        for (int bit = 0; bit < 32; bit++) {
            int g = 1 << bit;
            if ((groups & g) == 0) continue;
            int end = ParcelGroups.open(p);
            if (bit < GROUP_COUNT) {
                readGroup(p, g, end);
                known |= g;
            }
            ParcelGroups.close(p, end);
        }
        changed = known;
    }

    private void writeGroup(Parcel p, int g) {
        switch (g) {
            case GROUP_DRIVE:
                p.writeInt(gear); p.writeFloat(speedKmh); p.writeInt(ready); p.writeInt(acc);
                p.writeInt(powerLevel); p.writeFloat(packPowerKw);
                p.writeInt(brake); // lv2-drive2: appended
                break;
            case GROUP_ENERGY:
                p.writeFloat(socPct); p.writeInt(rangeKm); p.writeInt(elecRangeKm); p.writeInt(fuelRangeKm);
                p.writeFloat(fuelPct); p.writeInt(chargeState); p.writeFloat(chargeKw); p.writeInt(chargeTargetPct);
                p.writeInt(chargeEtaMin); p.writeInt(chargeDc); p.writeFloat(cellMinV); p.writeFloat(cellMaxV);
                p.writeFloat(packTempC); p.writeFloat(sohPct); p.writeFloat(aux12V);
                p.writeInt(energyMode); // lv2-drive2: appended
                break;
            case GROUP_BODY:
                p.writeInt(locked); p.writeInt(lockScope); p.writeInt(doorsOpen); p.writeInt(doorsKnown);
                ParcelGroups.writeInts(p, windowPct); p.writeInt(sunroofPct); p.writeInt(bootOpen);
                p.writeInt(chargePortOpen); p.writeInt(mirrorsFolded);
                break;
            case GROUP_TYRES:
                ParcelGroups.writeInts(p, tyreKpa); ParcelGroups.writeInts(p, tyreTempC);
                ParcelGroups.writeInts(p, tyreState); p.writeInt(tyreLowKpa); p.writeInt(tyreHighKpa);
                break;
            case GROUP_CLIMATE:
                p.writeInt(climateOn); p.writeInt(climateAuto); p.writeFloat(driverTempC);
                p.writeFloat(passengerTempC); p.writeInt(sync); p.writeInt(fanLevel); p.writeInt(acCompressor);
                p.writeInt(recirc); p.writeInt(ventOnly); p.writeInt(airDirection);
                ParcelGroups.writeInts(p, seatHeat); ParcelGroups.writeInts(p, seatVent);
                p.writeInt(steeringHeat); p.writeInt(defrostFront); p.writeInt(defrostRear);
                p.writeFloat(cabinTempC); p.writeFloat(outsideTempC); p.writeInt(pm25In); p.writeInt(pm25Out);
                p.writeInt(climateZones); // appended
                ParcelGroups.writeInts(p, seatHeatFitted); ParcelGroups.writeInts(p, seatVentFitted); // seatcaps: appended
                p.writeInt(maxCool); // climate-parity: appended
                ParcelGroups.writeInts(p, seatHeatTop); ParcelGroups.writeInts(p, seatVentTop); // seat-levels: appended
                p.writeInt(airVents); ParcelGroups.writeInts(p, airVentMode); // climate-vents: appended
                ParcelGroups.writeInts(p, airVentH); ParcelGroups.writeInts(p, airVentV);
                ParcelGroups.writeInts(p, airVentRange);
                p.writeInt(rearAc); p.writeInt(rearAcOn); p.writeInt(rearFanLevel); // rear-ac: appended
                p.writeInt(rearFanTop); p.writeInt(rearAcLocked);
                break;
            case GROUP_ADAS:
                p.writeInt(accActive); p.writeInt(accSetKmh); p.writeInt(laneAssist); p.writeInt(laneWarn);
                p.writeInt(speedLimitKmh); p.writeInt(bsdLeft); p.writeInt(bsdRight);
                break;
            case GROUP_LAMPS:
                p.writeInt(lamps); p.writeInt(lampsKnown);
                p.writeInt(headlights); p.writeInt(rearFog); p.writeInt(daytimeLights); // lights: appended
                p.writeInt(lightsOnScreen);
                break;
            case GROUP_SENTRY:
                p.writeInt(sentryArmed); p.writeInt(sentryEventsToday); p.writeInt(sentryLastEventKind);
                p.writeLong(sentryLastEventAtMs); p.writeString(sentryLastEventLabel);
                p.writeString(sentryLastEventId); p.writeInt(sentryLastEventStill); // lv2-sentry: appended
                break;
            case GROUP_ENV:
                p.writeInt(night);
                p.writeInt(lightLevel); // appended: older readers skip it
                break;
            case GROUP_VEHICLE:
                p.writeString(modelId); p.writeString(modelName); p.writeInt(paintArgb); p.writeInt(phev);
                p.writeInt(rightHandDrive); p.writeInt(interiorArgb); // appended: older readers skip it
                p.writeInt(ambientArgb); writePalette(p, ambientPalette); // lv2-ambientaccent: appended
                p.writeString(appLanguage); // applang: appended
                break;
            case GROUP_FIDELITY:
                p.writeInt(recording); p.writeInt(thermalLevel); p.writeFloat(socTempC);
                break;
            default:
                break;
        }
    }

    private void readGroup(Parcel p, int g, int end) {
        final int u = UNKNOWN;
        final float n = Float.NaN;
        switch (g) {
            case GROUP_DRIVE:
                gear = ParcelGroups.readInt(p, end, u); speedKmh = ParcelGroups.readFloat(p, end, n);
                ready = ParcelGroups.readInt(p, end, u); acc = ParcelGroups.readInt(p, end, u);
                powerLevel = ParcelGroups.readInt(p, end, u); packPowerKw = ParcelGroups.readFloat(p, end, n);
                brake = ParcelGroups.readInt(p, end, u); // lv2-drive2: appended
                break;
            case GROUP_ENERGY:
                socPct = ParcelGroups.readFloat(p, end, n); rangeKm = ParcelGroups.readInt(p, end, u);
                elecRangeKm = ParcelGroups.readInt(p, end, u); fuelRangeKm = ParcelGroups.readInt(p, end, u);
                fuelPct = ParcelGroups.readFloat(p, end, n); chargeState = ParcelGroups.readInt(p, end, u);
                chargeKw = ParcelGroups.readFloat(p, end, n); chargeTargetPct = ParcelGroups.readInt(p, end, u);
                chargeEtaMin = ParcelGroups.readInt(p, end, u); chargeDc = ParcelGroups.readInt(p, end, u);
                cellMinV = ParcelGroups.readFloat(p, end, n); cellMaxV = ParcelGroups.readFloat(p, end, n);
                packTempC = ParcelGroups.readFloat(p, end, n); sohPct = ParcelGroups.readFloat(p, end, n);
                aux12V = ParcelGroups.readFloat(p, end, n);
                energyMode = ParcelGroups.readInt(p, end, u); // lv2-drive2: appended
                break;
            case GROUP_BODY:
                locked = ParcelGroups.readInt(p, end, u);
                lockScope = ParcelGroups.readInt(p, end, LOCK_SCOPE_UNKNOWN);
                doorsOpen = ParcelGroups.readInt(p, end, 0); doorsKnown = ParcelGroups.readInt(p, end, 0);
                ParcelGroups.readInts(p, end, windowPct, u); sunroofPct = ParcelGroups.readInt(p, end, u);
                bootOpen = ParcelGroups.readInt(p, end, u); chargePortOpen = ParcelGroups.readInt(p, end, u);
                mirrorsFolded = ParcelGroups.readInt(p, end, u);
                break;
            case GROUP_TYRES:
                ParcelGroups.readInts(p, end, tyreKpa, u); ParcelGroups.readInts(p, end, tyreTempC, u);
                ParcelGroups.readInts(p, end, tyreState, u); tyreLowKpa = ParcelGroups.readInt(p, end, u);
                tyreHighKpa = ParcelGroups.readInt(p, end, u);
                break;
            case GROUP_CLIMATE:
                climateOn = ParcelGroups.readInt(p, end, u); climateAuto = ParcelGroups.readInt(p, end, u);
                driverTempC = ParcelGroups.readFloat(p, end, n); passengerTempC = ParcelGroups.readFloat(p, end, n);
                sync = ParcelGroups.readInt(p, end, u); fanLevel = ParcelGroups.readInt(p, end, u);
                acCompressor = ParcelGroups.readInt(p, end, u); recirc = ParcelGroups.readInt(p, end, u);
                ventOnly = ParcelGroups.readInt(p, end, u); airDirection = ParcelGroups.readInt(p, end, u);
                ParcelGroups.readInts(p, end, seatHeat, u); ParcelGroups.readInts(p, end, seatVent, u);
                steeringHeat = ParcelGroups.readInt(p, end, u); defrostFront = ParcelGroups.readInt(p, end, u);
                defrostRear = ParcelGroups.readInt(p, end, u); cabinTempC = ParcelGroups.readFloat(p, end, n);
                outsideTempC = ParcelGroups.readFloat(p, end, n); pm25In = ParcelGroups.readInt(p, end, u);
                pm25Out = ParcelGroups.readInt(p, end, u);
                climateZones = ParcelGroups.readInt(p, end, u);
                // seatcaps: appended; an older writer leaves them unknown
                ParcelGroups.readInts(p, end, seatHeatFitted, u); ParcelGroups.readInts(p, end, seatVentFitted, u);
                maxCool = ParcelGroups.readInt(p, end, u); // climate-parity: appended; an older writer leaves it unknown
                // seat-levels: appended; an older writer leaves them unknown
                ParcelGroups.readInts(p, end, seatHeatTop, u); ParcelGroups.readInts(p, end, seatVentTop, u);
                // climate-vents: appended; an older writer leaves them unknown
                airVents = ParcelGroups.readInt(p, end, u); ParcelGroups.readInts(p, end, airVentMode, u);
                ParcelGroups.readInts(p, end, airVentH, u); ParcelGroups.readInts(p, end, airVentV, u);
                ParcelGroups.readInts(p, end, airVentRange, u);
                rearAc = ParcelGroups.readInt(p, end, u); rearAcOn = ParcelGroups.readInt(p, end, u); // rear-ac
                rearFanLevel = ParcelGroups.readInt(p, end, u); rearFanTop = ParcelGroups.readInt(p, end, u);
                rearAcLocked = ParcelGroups.readInt(p, end, u);
                break;
            case GROUP_ADAS:
                accActive = ParcelGroups.readInt(p, end, u); accSetKmh = ParcelGroups.readInt(p, end, u);
                laneAssist = ParcelGroups.readInt(p, end, u); laneWarn = ParcelGroups.readInt(p, end, u);
                speedLimitKmh = ParcelGroups.readInt(p, end, u); bsdLeft = ParcelGroups.readInt(p, end, u);
                bsdRight = ParcelGroups.readInt(p, end, u);
                break;
            case GROUP_LAMPS:
                lamps = ParcelGroups.readInt(p, end, 0); lampsKnown = ParcelGroups.readInt(p, end, 0);
                headlights = ParcelGroups.readInt(p, end, u); rearFog = ParcelGroups.readInt(p, end, u); // lights
                daytimeLights = ParcelGroups.readInt(p, end, u); lightsOnScreen = ParcelGroups.readInt(p, end, u);
                break;
            case GROUP_SENTRY:
                sentryArmed = ParcelGroups.readInt(p, end, u); sentryEventsToday = ParcelGroups.readInt(p, end, u);
                sentryLastEventKind = ParcelGroups.readInt(p, end, u);
                sentryLastEventAtMs = ParcelGroups.readLong(p, end, 0L);
                sentryLastEventLabel = ParcelGroups.readString(p, end);
                sentryLastEventId = ParcelGroups.readString(p, end); // lv2-sentry: appended
                sentryLastEventStill = ParcelGroups.readInt(p, end, u);
                break;
            case GROUP_ENV:
                night = ParcelGroups.readInt(p, end, u);
                lightLevel = ParcelGroups.readInt(p, end, u); // appended: an older writer leaves it unknown
                break;
            case GROUP_VEHICLE:
                modelId = ParcelGroups.readString(p, end); modelName = ParcelGroups.readString(p, end);
                paintArgb = ParcelGroups.readInt(p, end, 0); phev = ParcelGroups.readInt(p, end, u);
                rightHandDrive = ParcelGroups.readInt(p, end, u);
                interiorArgb = ParcelGroups.readInt(p, end, 0); // appended: an older writer leaves it 0
                ambientArgb = ParcelGroups.readInt(p, end, 0); // lv2-ambientaccent: an older writer leaves it 0
                ambientPalette = readPalette(p, end); // and this null
                appLanguage = ParcelGroups.readString(p, end); // applang: an older writer leaves it null
                break;
            case GROUP_FIDELITY:
                recording = ParcelGroups.readInt(p, end, u); thermalLevel = ParcelGroups.readInt(p, end, u);
                socTempC = ParcelGroups.readFloat(p, end, n);
                break;
            default:
                break;
        }
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        writeGroups(dest, changed);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    // Incoming deltas come from a small pool that RailsClient recycles, so a steady feed allocates nothing.
    private static final VehicleSnapshot[] POOL = new VehicleSnapshot[4];
    private static int pooled;

    static VehicleSnapshot obtain() {
        synchronized (POOL) {
            if (pooled > 0) {
                VehicleSnapshot s = POOL[--pooled];
                POOL[pooled] = null;
                return s;
            }
        }
        return new VehicleSnapshot();
    }

    /** Returns an instance from {@link #CREATOR} that nothing else references. */
    void recycle() {
        synchronized (POOL) {
            if (pooled < POOL.length) POOL[pooled++] = this;
        }
    }

    public static final Creator<VehicleSnapshot> CREATOR = new Creator<VehicleSnapshot>() {
        @Override
        public VehicleSnapshot createFromParcel(Parcel in) {
            VehicleSnapshot s = obtain();
            s.readGroups(in);
            return s;
        }

        @Override
        public VehicleSnapshot[] newArray(int size) {
            return new VehicleSnapshot[size];
        }
    };

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether an int field holds a value. */
    public static boolean known(int value) {
        return value != UNKNOWN;
    }

    public static boolean isYes(int value) {
        return value == YES;
    }

    public static boolean isNo(int value) {
        return value == NO;
    }

    /** YES, NO or UNKNOWN from a nullable answer. */
    public static int yesNo(@Nullable Boolean value) {
        return value == null ? UNKNOWN : value ? YES : NO;
    }

    public static int yesNo(boolean value) {
        return value ? YES : NO;
    }

    private static boolean same(float a, float b) {
        return Float.floatToIntBits(a) == Float.floatToIntBits(b);
    }

    private static boolean same(int[] a, int[] b) {
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** lv2-ambientaccent: the most colours an ambient palette has (BYD's largest trims have 127). */
    public static final int AMBIENT_PALETTE_MAX = 128;

    // lv2-ambientaccent: a palette is its length (-1 for none), then its colours
    private static void writePalette(Parcel p, @Nullable int[] palette) {
        if (palette == null || palette.length > AMBIENT_PALETTE_MAX) {
            p.writeInt(-1);
            return;
        }
        p.writeInt(palette.length);
        ParcelGroups.writeInts(p, palette);
    }

    // A new array every time: the one read before may be shared with the merged snapshot.
    @Nullable
    private static int[] readPalette(Parcel p, int end) {
        int n = ParcelGroups.readInt(p, end, -1);
        if (n < 0 || n > AMBIENT_PALETTE_MAX || p.dataPosition() + 4L * n > end) return null;
        int[] palette = new int[n];
        ParcelGroups.readInts(p, end, palette, 0);
        return palette;
    }

    private static void fill(int[] a, int v) {
        for (int i = 0; i < a.length; i++) a[i] = v;
    }

    /** A short debug summary. Allocates. */
    @NonNull
    @Override
    public String toString() {
        return "VehicleSnapshot{seq=" + seq + " changed=0x" + Integer.toHexString(changed) + " live=" + live
                + " gear=" + gear + " speed=" + speedKmh + " soc=" + socPct + " charge=" + chargeState
                + " locked=" + locked + " climate=" + climateOn + " model=" + modelId + "}";
    }
}
