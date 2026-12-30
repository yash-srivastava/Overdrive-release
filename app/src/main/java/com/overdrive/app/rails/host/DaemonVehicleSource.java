package com.overdrive.app.rails.host;

import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.can.AccState;
import com.overdrive.app.byd.can.AdasCanGroup;
import com.overdrive.app.byd.can.AdasCanMonitor;
import com.overdrive.app.byd.can.AdasCanSnapshot;
import com.overdrive.app.byd.can.BlindSpotLevels;
import com.overdrive.app.byd.can.Fresh;
import com.overdrive.app.byd.can.LaneDeparture;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.TrafficFrame;
import com.overdrive.rails.VehicleSnapshot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.EnumSet;
import java.util.Set;

import static com.overdrive.rails.VehicleSnapshot.NO;
import static com.overdrive.rails.VehicleSnapshot.UNKNOWN;
import static com.overdrive.rails.VehicleSnapshot.YES;

/**
 * The snapshot's sources in the daemon: the same getters the launcher HTTP summary and the vehicle-control state use
 * (BydDataCollector's vehicle data, the gear and ACC monitors, the charging detector, the SOH estimator, the
 * recordings index), the ADAS CAN monitor for cruise, lanes, limits and the radar, and the blind-spot events.
 *
 * <p>{@link #sample} runs on the feed thread and reads memory only. {@link #readSlow} runs on the reader thread and does
 * everything that can block or allocate: SDK getters, databases, config and sysfs, each on its own period. A hung SDK
 * call there stalls those fields, never the feed. Nothing is guessed: a value without a source stays unknown.
 *
 * <p>The speed, brake pedal, stop lamp and turn lamps come from the collector's signal hub when it holds them fresh:
 * read by another feed within the reader's own period, or pushed or read within the last second while the hub trusts
 * the car to push their changes (VehicleSignalHub). A getter is called only when it does not.
 */
final class DaemonVehicleSource implements RailsHost.Source {
    static final String ADAS_OWNER = "launcherRails";
    private static final Set<AdasCanGroup> SNAPSHOT_GROUPS =
            EnumSet.of(AdasCanGroup.SIGN, AdasCanGroup.ACC, AdasCanGroup.LANES);
    private static final Set<AdasCanGroup> TRAFFIC_GROUPS =
            EnumSet.of(AdasCanGroup.SIGN, AdasCanGroup.ACC, AdasCanGroup.LANES, AdasCanGroup.TARGETS);

    // Reader periods.
    private static final long SPEED_DRIVING_MS = 100L;
    private static final long SPEED_PARKED_MS = 1_000L;
    private static final long TURN_MS = 200L;
    private static final long TURN_HOLD_MS = 700L;
    private static final long CHARGING_MS = 1_000L;
    private static final long BODY_MS = 2_000L;
    private static final long BODY_BOOST_MS = 500L;
    private static final long CLIMATE_LIVE_MS = 2_000L;
    private static final long SENTRY_MS = 1_000L;
    private static final long EVENTS_MS = 5_000L;
    private static final long THERMAL_MS = 5_000L;
    private static final long ENERGY_SLOW_MS = 10_000L;
    private static final long CHARGE_CAP_MS = 30_000L;
    /** RailsHost.dark (ACC off, panel dark): the parked SDK reads (turn lamps, doors and locks) this often. */
    private static final long DARK_READ_MS = 5_000L;
    /**
     * The vehicle settings (model, paint, interior colour, drive side), the tyre limits and OverDrive's app language
     * (applang), read again this often: the fallback for a write in another process. A write in the daemon (the vehicle
     * page's POST /api/models/selected; a language picked in the app, which reaches the daemon's config over its IPC, or
     * in the web UI) reads them on the next pass ({@link #onConfigChanged}), so the launcher re-bakes the car, or shows
     * the new language, within a second or two.
     */
    static final long CONFIG_MS = 5_000L;
    private static final long ENV_MS = 60_000L;
    /**
     * lv2-ambientaccent: the car's ambient palette is a fact of its trim. A DiLink 3/4 car's is one SDK getter: read again
     * this often once known, and every minute until then. A DiLink 5 car's comes over the app bridge, read in the
     * background by the vehicle page's handler, which keeps it: looked at every couple of seconds (a memory read) until
     * that read lands, and never read again once it has.
     */
    static final long AMBIENT_PALETTE_MS = 10 * 60_000L;
    static final long AMBIENT_PALETTE_RETRY_MS = 60_000L;
    static final long AMBIENT_PALETTE_DI5_WAIT_MS = 2_000L;

    /** lv2-ambientaccent: how often the reader looks at the ambient palette (Long.MAX_VALUE: not again). */
    static long ambientPalettePeriod(boolean known, boolean di5) {
        if (known) return di5 ? Long.MAX_VALUE : AMBIENT_PALETTE_MS;
        return di5 ? AMBIENT_PALETTE_DI5_WAIT_MS : AMBIENT_PALETTE_RETRY_MS;
    }
    /**
     * The car's light sensor, for the launcher's Auto day/night: a new reading must hold 20 s there before it counts,
     * so this is fresh enough and cheap (one SDK getter).
     */
    private static final long LIGHT_MS = 5_000L;
    /** BYD's own display day/night (CarSettings), only logged on change: a provider query, so less often. */
    private static final long DISPLAY_DAY_NIGHT_MS = 15_000L;
    /** A speed reading older than this is unknown. */
    private static final long SPEED_MAX_AGE_MS = 1_500L;
    /** The feed reads the ADAS monitor at most this often (each read builds an immutable snapshot). */
    private static final long ADAS_MS = 100L;
    /** lv2-drive2: a plug-in hybrid's EV/HEV choice, read as Custom Layouts reads it (every second). */
    private static final long ENERGY_MODE_MS = 1_000L;
    /**
     * lv2-power: while a launcher shows the car's power (RailsHost.powerShown) and the car is on, the drive power is
     * read this often, as the cluster feed and core's live widgets read it (a reading of theirs at most this old is
     * reused). Otherwise the snapshot keeps the collector's 5 s poll's.
     */
    static final long POWER_LIVE_MS = 500L;
    /** A live power reading older than this gives way to the poll's. */
    static final long POWER_LIVE_MAX_AGE_MS = 1_500L;
    /**
     * seatcaps: while the car is on, the seats' heating and ventilation getters this often, for the seats not decided
     * yet ([SeatFitment]); once each has answered, none is read again.
     */
    static final long SEAT_FIT_MS = 15_000L;
    /** lights: the light switches while a panel shows them, and how often a car is asked whether its screen has any. */
    static final long LIGHTS_MS = 1_000L;
    static final long LIGHTS_ASK_MS = 15_000L;

    private final DaemonLogger log;
    private final RailsTrafficSource traffic = new RailsTrafficSource();

    // ── Shared between the reader (writer) and the feed (reader), guarded by itself ──────────────────────────────
    private final Slow shared = new Slow();
    // Reader-thread working copy.
    private final Slow next = new Slow();

    // Reader-thread schedule.
    private long speedAt, turnAt, chargingAt, bodyAt, climateAt, sentryAt, eventsAt, thermalAt, energyAt, capAt,
            configAt, envAt;
    private long energyModeAt; // lv2-drive2
    private long powerAt; // lv2-power
    private long lightAt, displayDayNightAt;
    private long ambientAt; // lv2-ambientaccent
    // seatcaps: what the car says its front seats have, and the drive (ACC on) it is reading for
    private long seatFitAt;
    private long seatFitDrive = -1L;
    private final SeatFitment seatFit = new SeatFitment();
    // climate-vents: the vents' last read (uptime), whether a panel showed them at the last pass, the reading reused, and
    // what the log last said the car has
    private long airVentsAt;
    private boolean airVentsWereShown;
    private final com.overdrive.app.byd.AcVentControl.Reading airVentReading = new com.overdrive.app.byd.AcVentControl.Reading();
    private int airVentsLogged = UNKNOWN;
    private long airVentsNoSince; // when the car began answering NO (uptime), 0 while it doesn't
    private long lightsAt; // lights: the switches' last read (uptime), and whether a panel showed them at the last pass
    private boolean lightsWereShown;
    private String lightsLogged = "";
    private final int[] seatFitLogged = {UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN};
    private final boolean[] seatFitRawLogged = new boolean[4];
    /** What the last "car day/night" line said: the light level's band, BYD's display day/night, the GPS sunset. */
    private int loggedLightBand = Integer.MAX_VALUE, loggedDisplayDayNight = Integer.MAX_VALUE,
            loggedSun = Integer.MAX_VALUE;
    private int displayDayNight = Integer.MIN_VALUE;
    private long loggedLightAt;
    private final StopLamp stopLamp = new StopLamp(); // lv2-drive2
    private long turnLeftOnAt = -1L, turnRightOnAt = -1L;
    private long eventsTotal = -1L;
    // lv2-sentry: the latest event as last read, and when it was first seen (uptime)
    private SentryEvent latestEvent;
    private long latestSeenAt;
    private volatile boolean refreshSoon;
    /** The vehicle section changed in this process: read the settings on the reader's next pass. */
    private volatile boolean configSoon;
    /** Runs inside the config's file lock, so it only raises the flag (no I/O). */
    private final com.overdrive.app.config.UnifiedConfigManager.ConfigChangeListener configListener =
            (section, config) -> onConfigChanged(section);

    // Feed-thread state.
    private com.overdrive.app.monitor.GearMonitor gearMonitor;
    private long adasAt = Long.MIN_VALUE;
    private AdasCanSnapshot adas = AdasCanSnapshot.EMPTY;
    private boolean demandedSnapshots;
    private boolean demandedTraffic;
    private boolean adasMissingLogged;
    private AdasCanMonitor demandMonitor;
    private int demandLevel;

    DaemonVehicleSource(DaemonLogger log) {
        this.log = log;
        com.overdrive.app.config.UnifiedConfigManager.addListener(configListener);
    }

    /** Any thread: a config section was written in this process; the vehicle's (or a whole-file save) reads again. */
    void onConfigChanged(String section) {
        if (configWatches(section)) configSoon = true;
    }

    /** Whether a write of {@code section} can change what {@link #readConfig} reads. */
    static boolean configWatches(String section) {
        return "vehicle".equals(section) || "all".equals(section) || "tyres".equals(section)
                || "nativeShell".equals(section); // applang: the app's language
    }

    /**
     * applang: the snapshot's appLanguage for the language OverDrive keeps (LocaleManager.getRaw: a tag it ships,
     * "auto", or null before any pick): the tag, else VehicleSnapshot.LANGUAGE_AUTO, as core then follows the system.
     */
    static String appLanguage(String raw) {
        String tag = raw == null || com.overdrive.app.server.LocaleManager.AUTO_TAG.equalsIgnoreCase(raw.trim())
                ? null : com.overdrive.app.server.LocaleManager.resolveOrNull(raw.trim());
        return tag != null ? tag : VehicleSnapshot.LANGUAGE_AUTO;
    }

    /** Whether the reader reads the settings now: a write here asked for it, or the fallback period has passed. */
    static boolean configDue(boolean asked, long now, long at) {
        return asked || due(now, at, CONFIG_MS);
    }

    /** The fields only the reader thread can produce. */
    private static final class Slow {
        float speedKmh = Float.NaN;
        long speedAtMs;
        int turnMask;
        boolean turnKnown;
        int chargeState = UNKNOWN;
        float chargeKw = Float.NaN;
        int chargeDc = UNKNOWN;
        int chargeEtaMin = UNKNOWN;
        int chargeTargetPct = UNKNOWN;
        float sohPct = Float.NaN;
        int locked = UNKNOWN;
        int lockScope = VehicleSnapshot.LOCK_SCOPE_UNKNOWN;
        int doorsOpen;
        int doorsKnown;
        int bootOpen = UNKNOWN;
        int chargePortOpen = UNKNOWN;
        int climateAuto = UNKNOWN;
        int sync = UNKNOWN;
        int climateZones = UNKNOWN;
        int defrostFront = UNKNOWN;
        int defrostRear = UNKNOWN;
        int sentryArmed = UNKNOWN;
        int recording = UNKNOWN;
        int sentryEventsToday = UNKNOWN;
        int sentryLastEventKind = UNKNOWN;
        long sentryLastEventAtMs;
        String sentryLastEventLabel;
        String sentryLastEventId; // lv2-sentry
        int sentryLastEventStill = UNKNOWN;
        int night = UNKNOWN;
        int lightLevel = UNKNOWN;
        String modelId;
        String modelName;
        int paintArgb;
        int interiorArgb;
        int[] ambientPalette; // lv2-ambientaccent: ARGB, shared, never changed; null unknown
        String appLanguage; // applang: null until the config is read
        int phev = UNKNOWN;
        int rightHandDrive = UNKNOWN;
        int thermalLevel = UNKNOWN;
        float socTempC = Float.NaN;
        int frontLow = UNKNOWN, frontHigh = UNKNOWN, rearLow = UNKNOWN, rearHigh = UNKNOWN, critical = UNKNOWN;
        // lv2-drive2: the brakes (read with the speed, and as old) and a plug-in hybrid's EV/HEV choice
        int brake = UNKNOWN;
        long brakeAtMs;
        int energyMode = UNKNOWN;
        // lv2-power: the drive power read live while a launcher shows it (uptime; 0 while not read)
        float livePowerKw = Float.NaN;
        long livePowerAtMs;
        // seatcaps: YES, NO or UNKNOWN per front seat (SeatFitment)
        final int[] seatHeatFitted = {UNKNOWN, UNKNOWN};
        final int[] seatVentFitted = {UNKNOWN, UNKNOWN};
        // seat-levels: each front seat's top heating and ventilation level as core decided it (2, or 3 once proven)
        final int[] seatHeatTop = {UNKNOWN, UNKNOWN};
        final int[] seatVentTop = {UNKNOWN, UNKNOWN};
        // climate-vents: the front electric vents, read only while a climate panel shows them (AirVents)
        int airVents = UNKNOWN;
        final int[] airVentMode = {UNKNOWN, UNKNOWN};
        final int[] airVentH = {UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN};
        final int[] airVentV = {UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN};
        final int[] airVentRange = unknowns(16);
        // rear-ac: whether the car has a rear A/C, and its state while the car is on
        int rearAc = UNKNOWN;
        int rearAcOn = UNKNOWN;
        int rearFanLevel = UNKNOWN;
        int rearFanTop = UNKNOWN;
        int rearAcLocked = UNKNOWN;
        // lights: the head unit's light switches, read only while a Lights panel shows them
        int headlights = UNKNOWN;
        int rearFog = UNKNOWN;
        int daytimeLights = UNKNOWN;
        int lightsOnScreen = UNKNOWN;

        void copyFrom(Slow o) {
            speedKmh = o.speedKmh; speedAtMs = o.speedAtMs; turnMask = o.turnMask; turnKnown = o.turnKnown;
            chargeState = o.chargeState; chargeKw = o.chargeKw; chargeDc = o.chargeDc; chargeEtaMin = o.chargeEtaMin;
            chargeTargetPct = o.chargeTargetPct; sohPct = o.sohPct; locked = o.locked; lockScope = o.lockScope;
            doorsOpen = o.doorsOpen; doorsKnown = o.doorsKnown; bootOpen = o.bootOpen;
            chargePortOpen = o.chargePortOpen; climateAuto = o.climateAuto; sync = o.sync;
            climateZones = o.climateZones;
            defrostFront = o.defrostFront; defrostRear = o.defrostRear; sentryArmed = o.sentryArmed;
            recording = o.recording; sentryEventsToday = o.sentryEventsToday;
            sentryLastEventKind = o.sentryLastEventKind; sentryLastEventAtMs = o.sentryLastEventAtMs;
            sentryLastEventLabel = o.sentryLastEventLabel; night = o.night; lightLevel = o.lightLevel; modelId = o.modelId;
            sentryLastEventId = o.sentryLastEventId; sentryLastEventStill = o.sentryLastEventStill; // lv2-sentry
            modelName = o.modelName; paintArgb = o.paintArgb; phev = o.phev; rightHandDrive = o.rightHandDrive;
            interiorArgb = o.interiorArgb;
            ambientPalette = o.ambientPalette; // lv2-ambientaccent
            appLanguage = o.appLanguage; // applang
            thermalLevel = o.thermalLevel; socTempC = o.socTempC; frontLow = o.frontLow; frontHigh = o.frontHigh;
            rearLow = o.rearLow; rearHigh = o.rearHigh; critical = o.critical;
            brake = o.brake; brakeAtMs = o.brakeAtMs; energyMode = o.energyMode; // lv2-drive2
            livePowerKw = o.livePowerKw; livePowerAtMs = o.livePowerAtMs; // lv2-power
            System.arraycopy(o.seatHeatFitted, 0, seatHeatFitted, 0, 2); // seatcaps
            System.arraycopy(o.seatVentFitted, 0, seatVentFitted, 0, 2);
            System.arraycopy(o.seatHeatTop, 0, seatHeatTop, 0, 2); // seat-levels
            System.arraycopy(o.seatVentTop, 0, seatVentTop, 0, 2);
            airVents = o.airVents; System.arraycopy(o.airVentMode, 0, airVentMode, 0, 2); // climate-vents
            System.arraycopy(o.airVentH, 0, airVentH, 0, 4); System.arraycopy(o.airVentV, 0, airVentV, 0, 4);
            System.arraycopy(o.airVentRange, 0, airVentRange, 0, 16);
            rearAc = o.rearAc; rearAcOn = o.rearAcOn; rearFanLevel = o.rearFanLevel; // rear-ac
            rearFanTop = o.rearFanTop; rearAcLocked = o.rearAcLocked;
            headlights = o.headlights; rearFog = o.rearFog; daytimeLights = o.daytimeLights; // lights
            lightsOnScreen = o.lightsOnScreen;
        }
    }

    private static int[] unknowns(int n) {
        int[] a = new int[n];
        java.util.Arrays.fill(a, UNKNOWN);
        return a;
    }

    // ── Feed thread ──────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void sample(VehicleSnapshot out, long now) {
        BydDataCollector collector = collector();
        BydVehicleData vd = data(collector);
        // lv2-widgets: an emulator's scripted car (debug builds, while its scene file exists); inert otherwise
        com.overdrive.app.rails.widgets.DebugCarHooks debug = com.overdrive.app.rails.widgets.DebugCarHooks.get();
        boolean scripted = debug != null && debug.active();
        if (scripted) vd = debug.vehicleData(vd, now); // lv2-power: a scene's collector readings, worked out as a car's
        boolean di5 = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        synchronized (shared) {
            applySlow(out, shared, now);
        }
        sampleDrive(out, collector, vd, di5);
        sampleEnergy(out, vd);
        sampleBody(out, vd);
        sampleTyres(out, vd);
        sampleClimate(out, vd, di5);
        sampleLamps(out, vd, di5);
        sampleAmbient(out, vd);
        sampleAdas(out, collector, now);
        if (scripted) debug.sample(out, now);
    }

    private void applySlow(VehicleSnapshot out, Slow s, long now) {
        out.speedKmh = s.speedAtMs > 0 && now - s.speedAtMs <= SPEED_MAX_AGE_MS ? s.speedKmh : Float.NaN;
        out.chargeState = s.chargeState;
        out.chargeKw = s.chargeKw;
        out.chargeDc = s.chargeDc;
        out.chargeEtaMin = s.chargeEtaMin;
        out.chargeTargetPct = s.chargeTargetPct;
        out.sohPct = s.sohPct;
        out.locked = s.locked;
        out.lockScope = s.lockScope;
        out.doorsOpen = s.doorsOpen;
        out.doorsKnown = s.doorsKnown;
        out.bootOpen = s.bootOpen;
        out.chargePortOpen = s.chargePortOpen;
        // no verified fold-state read on these cars yet: find one on a debug build with GET /api/debug/seat/read?group=mirror
        out.mirrorsFolded = UNKNOWN;
        out.climateAuto = s.climateAuto;
        out.sync = s.sync;
        out.climateZones = s.climateZones;
        out.defrostFront = s.defrostFront;
        out.defrostRear = s.defrostRear;
        out.sentryArmed = s.sentryArmed;
        out.sentryEventsToday = s.sentryEventsToday;
        out.sentryLastEventKind = s.sentryLastEventKind;
        out.sentryLastEventAtMs = s.sentryLastEventAtMs;
        out.sentryLastEventLabel = s.sentryLastEventLabel;
        out.sentryLastEventId = s.sentryLastEventId; // lv2-sentry
        out.sentryLastEventStill = s.sentryLastEventStill;
        out.night = s.night;
        out.lightLevel = s.lightLevel;
        out.modelId = s.modelId;
        out.modelName = s.modelName;
        out.paintArgb = s.paintArgb;
        out.interiorArgb = s.interiorArgb;
        out.ambientPalette = s.ambientPalette; // lv2-ambientaccent
        out.appLanguage = s.appLanguage; // applang
        out.phev = s.phev;
        out.rightHandDrive = s.rightHandDrive;
        out.recording = s.recording;
        out.thermalLevel = s.thermalLevel;
        out.socTempC = s.socTempC;
        // lv2-drive2: the brakes only as fresh as the speed; the EV/HEV choice as last read
        out.brake = s.brakeAtMs > 0 && now - s.brakeAtMs <= SPEED_MAX_AGE_MS ? s.brake : UNKNOWN;
        out.energyMode = s.energyMode;
        livePowerKw = liveOrNaN(s.livePowerKw, s.livePowerAtMs, now); // lv2-power
        System.arraycopy(s.seatHeatFitted, 0, out.seatHeatFitted, 0, 2); // seatcaps
        System.arraycopy(s.seatVentFitted, 0, out.seatVentFitted, 0, 2);
        System.arraycopy(s.seatHeatTop, 0, out.seatHeatTop, 0, 2); // seat-levels
        System.arraycopy(s.seatVentTop, 0, out.seatVentTop, 0, 2);
        out.airVents = s.airVents; System.arraycopy(s.airVentMode, 0, out.airVentMode, 0, 2); // climate-vents
        System.arraycopy(s.airVentH, 0, out.airVentH, 0, 4); System.arraycopy(s.airVentV, 0, out.airVentV, 0, 4);
        System.arraycopy(s.airVentRange, 0, out.airVentRange, 0, 16);
        out.rearAc = s.rearAc; out.rearAcOn = s.rearAcOn; out.rearFanLevel = s.rearFanLevel; // rear-ac
        out.rearFanTop = s.rearFanTop; out.rearAcLocked = s.rearAcLocked;
        out.headlights = s.headlights; out.rearFog = s.rearFog; out.daytimeLights = s.daytimeLights; // lights
        out.lightsOnScreen = s.lightsOnScreen;
        int lamps = out.lamps & ~(VehicleSnapshot.LAMP_TURN_LEFT | VehicleSnapshot.LAMP_TURN_RIGHT);
        int known = out.lampsKnown & ~(VehicleSnapshot.LAMP_TURN_LEFT | VehicleSnapshot.LAMP_TURN_RIGHT);
        if (s.turnKnown) {
            known |= VehicleSnapshot.LAMP_TURN_LEFT | VehicleSnapshot.LAMP_TURN_RIGHT;
            if ((s.turnMask & 1) != 0) lamps |= VehicleSnapshot.LAMP_TURN_LEFT;
            if ((s.turnMask & 2) != 0) lamps |= VehicleSnapshot.LAMP_TURN_RIGHT;
        }
        out.lamps = lamps;
        out.lampsKnown = known;
        // Tyre limits feed the per-tyre states below.
        out.tyreLowKpa = known(s.frontLow) && known(s.rearLow) ? Math.min(s.frontLow, s.rearLow) : UNKNOWN;
        out.tyreHighKpa = known(s.frontHigh) && known(s.rearHigh) ? Math.max(s.frontHigh, s.rearHigh) : UNKNOWN;
        frontLow = s.frontLow;
        frontHigh = s.frontHigh;
        rearLow = s.rearLow;
        rearHigh = s.rearHigh;
        critical = s.critical;
    }

    // Feed-thread copy of the tyre limits.
    private int frontLow = UNKNOWN, frontHigh = UNKNOWN, rearLow = UNKNOWN, rearHigh = UNKNOWN, critical = UNKNOWN;
    // Feed-thread copy of the live power reading while it is fresh, else NaN (lv2-power).
    private float livePowerKw = Float.NaN;

    private void sampleDrive(VehicleSnapshot out, BydDataCollector collector, BydVehicleData vd, boolean di5) {
        out.gear = gear(vd);
        int power = vd != null && vd.powerLevel >= 0 && vd.powerLevel <= 3 ? vd.powerLevel : UNKNOWN;
        out.powerLevel = power;
        out.ready = power == UNKNOWN ? UNKNOWN : power == VehicleSnapshot.POWER_OK ? YES : NO;
        boolean acc;
        try {
            acc = com.overdrive.app.monitor.AccMonitor.isAccOn();
        } catch (Throwable unavailable) {
            acc = false;
        }
        out.acc = acc ? YES : NO;
        float pack = livePowerKw; // lv2-power: read live while a launcher shows it, else the poll's below
        boolean live = !Float.isNaN(pack);
        if (!live && vd != null && collector != null) {
            try {
                double kw = packOrBusKw(vd.hvBatteryPowerKw, vd.enginePowerKw, vd.enginePowerAtMs,
                        System.currentTimeMillis(), out.phev, di5);
                kw = collector.displayPackPowerKw(kw);
                pack = finite(kw) && Math.abs(kw) < 1_000 ? round(kw, 10f) : Float.NaN;
            } catch (Throwable unavailable) {
                pack = Float.NaN;
            }
        }
        out.packPowerKw = pack;
        notePower(pack, live, vd, out.phev, di5);
    }

    /** lv2-power: the live power reading while it is under {@link #POWER_LIVE_MAX_AGE_MS} old (uptime), else NaN. */
    static float liveOrNaN(float kw, long atMs, long now) {
        return atMs > 0 && now - atMs >= 0 && now - atMs <= POWER_LIVE_MAX_AGE_MS ? kw : Float.NaN;
    }

    /**
     * lv2-power: whether the reader reads the drive power live: a launcher shows it and the car is on. Not on DiLink 5,
     * whose pack reading the feed already takes from memory. A DiLink 3/4 plug-in hybrid's is read as its cluster reads
     * it ({@link #drivePowerNowKw}).
     */
    static boolean livePowerWanted(boolean shown, boolean acc, boolean di5) {
        return shown && acc && !di5;
    }

    /** The engine device's bus power counts as power now this long after its read, as in the HTTP summary. */
    private static final long ENGINE_FRESH_MS = 15_000L;

    /**
     * The pack power before the display fallbacks, kW, or NaN: the pack reading (DiLink 5's voltage × current), else the
     * engine device's reading while it is under 15 s old: a battery-electric car's net bus power, as the HTTP summary
     * takes it, or a DiLink 3/4 plug-in hybrid's signed drive power, the figure its cluster shows. DiLink 3/4 have no
     * pack reading, and the collector's poll reads the engine device every 5 s with the car on. A DiLink 5 plug-in hybrid
     * keeps to its pack reading and the display fallback.
     */
    static double packOrBusKw(double packKw, double engineKw, long engineAtMs, long nowMs, int phev, boolean di5) {
        if (!Double.isNaN(packKw)) return packKw;
        boolean fresh = engineAtMs > 0 && nowMs - engineAtMs < ENGINE_FRESH_MS;
        return fresh && (phev != YES || !di5) ? engineKw : Double.NaN;
    }

    // Feed thread: whether the last snapshot had a power reading (YES/NO), for the line that says when that changes.
    private int powerKnown = UNKNOWN;

    /**
     * One line when the snapshot's power comes or goes, which is when the launcher's Power and Drive cards turn from
     * "–" to a figure or back: at ACC on and off, or when the engine device stops answering.
     */
    private void notePower(float pack, boolean live, BydVehicleData vd, int phev, boolean di5) {
        int known = Float.isNaN(pack) ? NO : YES;
        if (known == powerKnown) return;
        powerKnown = known;
        boolean packRead = vd != null && !Double.isNaN(vd.hvBatteryPowerKw);
        long age = vd != null && vd.enginePowerAtMs > 0 ? System.currentTimeMillis() - vd.enginePowerAtMs : -1L;
        boolean di5Hybrid = phev == YES && di5;
        if (known == YES) {
            log.info("Launcher power: " + pack + " kW, from " + (live ? "the live read (a power card is in sight)"
                    : packRead ? "the pack reading"
                    : age >= 0 && age < ENGINE_FRESH_MS && !di5Hybrid
                    ? "the engine device's " + (phev == YES ? "drive" : "bus") + " power (5 s poll)"
                    : "the DiLink 5 power fallback"));
            return;
        }
        log.info("Launcher power: none (" + (vd == null ? "no vehicle data" : packRead ? "pack reading out of range"
                : di5Hybrid ? "a DiLink 5 plug-in hybrid without a pack reading"
                : age < 0 ? "no engine power reading" : "engine power read " + (age / 1000) + " s ago") + ")");
    }

    private int gear(BydVehicleData vd) {
        try {
            com.overdrive.app.monitor.GearMonitor gm = gearMonitor;
            if (gm == null) gearMonitor = gm = com.overdrive.app.monitor.GearMonitor.getInstance();
            if (gm != null && gm.isRunning()) {
                int g = gm.getCurrentGear();
                if (g >= VehicleSnapshot.GEAR_P && g <= VehicleSnapshot.GEAR_S) return g;
            }
        } catch (Throwable unavailable) {
            // Fall back to the vehicle data's gear.
        }
        if (vd != null && vd.gearMode >= VehicleSnapshot.GEAR_P && vd.gearMode <= VehicleSnapshot.GEAR_S) {
            return vd.gearMode;
        }
        return UNKNOWN;
    }

    private static void sampleEnergy(VehicleSnapshot out, BydVehicleData vd) {
        if (vd == null) {
            out.socPct = Float.NaN; out.rangeKm = UNKNOWN; out.elecRangeKm = UNKNOWN; out.fuelRangeKm = UNKNOWN;
            out.fuelPct = Float.NaN; out.cellMinV = Float.NaN; out.cellMaxV = Float.NaN; out.packTempC = Float.NaN;
            out.aux12V = Float.NaN;
            return;
        }
        out.socPct = finite(vd.socPercent) && vd.socPercent >= 0 && vd.socPercent <= 100
                ? round(vd.socPercent, 10f) : Float.NaN;
        int elec = vd.elecRangeKm != BydVehicleData.UNAVAILABLE && vd.elecRangeKm >= 0 ? vd.elecRangeKm : UNKNOWN;
        int fuel = vd.fuelRangeKm != BydVehicleData.UNAVAILABLE && vd.fuelRangeKm > 0 ? vd.fuelRangeKm : UNKNOWN;
        out.elecRangeKm = elec;
        out.fuelRangeKm = fuel;
        out.rangeKm = elec == UNKNOWN ? UNKNOWN : fuel == UNKNOWN ? elec : elec + fuel;
        out.fuelPct = finite(vd.fuelPercent) && vd.fuelPercent >= 0 && vd.fuelPercent <= 100
                ? round(vd.fuelPercent, 10f) : Float.NaN;
        out.cellMinV = finite(vd.lowCellVoltage) && vd.lowCellVoltage > 0 ? round(vd.lowCellVoltage, 1000f) : Float.NaN;
        out.cellMaxV = finite(vd.highCellVoltage) && vd.highCellVoltage > 0 ? round(vd.highCellVoltage, 1000f) : Float.NaN;
        double t = vd.getBestBatteryTemp();
        out.packTempC = finite(t) && t > -60 && t < 120 ? round(t, 2f) : Float.NaN;
        out.aux12V = finite(vd.voltage12v) && vd.voltage12v > 3 && vd.voltage12v < 20 ? round(vd.voltage12v, 10f)
                : Float.NaN;
    }

    private static void sampleBody(VehicleSnapshot out, BydVehicleData vd) {
        int[] w = vd != null ? vd.windowOpenPercent : null;
        for (int i = 0; i < 4; i++) {
            int p = w != null && w.length > i ? w[i] : BydVehicleData.UNAVAILABLE;
            out.windowPct[i] = p >= 0 && p <= 100 ? p : UNKNOWN;
        }
        int roof = w != null && w.length > 4 ? w[4] : BydVehicleData.UNAVAILABLE;
        out.sunroofPct = roof >= 0 && roof <= 100 ? roof : UNKNOWN;
    }

    private void sampleTyres(VehicleSnapshot out, BydVehicleData vd) {
        int[] p = vd != null ? vd.tyrePressure : null;
        int[] t = vd != null ? vd.tyreTemperature : null;
        int[] ps = vd != null ? vd.tyrePressureState : null;
        int[] leak = vd != null ? vd.tyreAirLeakState : null;
        for (int i = 0; i < 4; i++) {
            int kPa = p != null && p.length > i ? p[i] : BydVehicleData.UNAVAILABLE;
            boolean valid = kPa > 0 && kPa != BydVehicleData.UNAVAILABLE && kPa < 1_000;
            out.tyreKpa[i] = valid ? kPa : UNKNOWN;
            int temp = t != null && t.length > i ? t[i] : BydVehicleData.UNAVAILABLE;
            out.tyreTempC[i] = temp != BydVehicleData.UNAVAILABLE && temp > -60 && temp < 200 ? temp : UNKNOWN;
            out.tyreState[i] = tyreState(i, valid ? kPa : -1, ps != null && ps.length > i ? ps[i] : -1,
                    leak != null && leak.length > i ? leak[i] : -1);
        }
    }

    // The worse of the kPa reading against its axle's limits and the car's own pressure and leak flags, as the
    // HTTP summary and vehicle control judge it.
    private int tyreState(int i, int kPa, int pressureState, int leakState) {
        boolean front = i < 2;
        int low = known(front ? frontLow : rearLow) ? (front ? frontLow : rearLow) : 234;
        int high = known(front ? frontHigh : rearHigh) ? (front ? frontHigh : rearHigh) : 310;
        int crit = known(critical) ? critical : 152;
        boolean valid = kPa > 0;
        if (leakState == 2 || (valid && kPa <= crit)) return VehicleSnapshot.TYRE_CRITICAL;
        if (valid && kPa < low) return VehicleSnapshot.TYRE_LOW;
        if (valid && kPa > high) return VehicleSnapshot.TYRE_HIGH;
        if (leakState == 1 || BydVehicleData.isTyreUnderpressureState(pressureState)) return VehicleSnapshot.TYRE_LOW;
        if (BydVehicleData.isTyreOverpressureState(pressureState)) return VehicleSnapshot.TYRE_HIGH;
        if (valid || pressureState == BydVehicleData.TYRE_PRESSURE_STATE_NORMAL) return VehicleSnapshot.TYRE_OK;
        return UNKNOWN;
    }

    private static void sampleClimate(VehicleSnapshot out, BydVehicleData vd, boolean di5) {
        if (vd == null) {
            out.climateOn = UNKNOWN; out.driverTempC = Float.NaN; out.passengerTempC = Float.NaN;
            out.fanLevel = UNKNOWN; out.recirc = UNKNOWN; out.airDirection = UNKNOWN;
            fill(out.seatHeat); fill(out.seatVent); out.steeringHeat = UNKNOWN;
            out.cabinTempC = Float.NaN; out.outsideTempC = Float.NaN; out.pm25In = UNKNOWN; out.pm25Out = UNKNOWN;
            out.acCompressor = UNKNOWN; out.ventOnly = UNKNOWN; out.maxCool = UNKNOWN;
            return;
        }
        // Legacy snapshots hold stale AC values while the car is off; DiLink 5 refreshes them directly.
        boolean powered = vd.powerLevel != BydVehicleData.UNAVAILABLE && vd.powerLevel >= 2;
        boolean current = di5 || powered;
        out.climateOn = vd.acStartState == BydVehicleData.UNAVAILABLE ? UNKNOWN
                : current && vd.acStartState == 1 ? YES : NO;
        out.fanLevel = current && vd.acFanLevel != BydVehicleData.UNAVAILABLE && vd.acFanLevel >= 0
                && vd.acFanLevel <= 10 ? vd.acFanLevel : UNKNOWN;
        out.driverTempC = current ? setpointC(vd.acSetpointDriver) : Float.NaN;
        out.passengerTempC = current ? setpointC(vd.acSetpointPassenger) : Float.NaN;
        out.recirc = !di5 && powered && (vd.acCycleMode == 0 || vd.acCycleMode == 1)
                ? (vd.acCycleMode == 1 ? YES : NO) : UNKNOWN;
        out.airDirection = vd.acWindMode != BydVehicleData.UNAVAILABLE ? vd.acWindMode : UNKNOWN;
        seat(out.seatHeat, vd.seatHeat);
        seatVent(out.seatVent, vd.seatCool, di5, vd.seatClimateAtMs);
        // seat-levels: a seat reading its third level has one now, before the next decided top comes
        for (int i = 0; i < 2; i++) {
            out.seatHeatTop[i] = seatTop(out.seatHeatTop[i], out.seatHeat[i]);
            out.seatVentTop[i] = seatTop(out.seatVentTop[i], out.seatVent[i]);
        }
        out.steeringHeat = vd.steeringWheelHeat == 2 ? YES : vd.steeringWheelHeat == 1 ? NO : UNKNOWN;
        out.cabinTempC = vd.hasFreshCabinTemperature() && finite(vd.insideTempC) ? round(vd.insideTempC, 2f)
                : Float.NaN;
        out.outsideTempC = finite(vd.outsideTempC) && vd.outsideTempC > -60 && vd.outsideTempC < 80
                ? round(vd.outsideTempC, 2f) : Float.NaN;
        out.pm25In = vd.pm25Inside != BydVehicleData.UNAVAILABLE && vd.pm25Inside >= 0 ? vd.pm25Inside : UNKNOWN;
        out.pm25Out = vd.pm25Outside != BydVehicleData.UNAVAILABLE && vd.pm25Outside >= 0 ? vd.pm25Outside : UNKNOWN;
        // No verified read-back for the compressor or fan-only mode on these cars.
        out.acCompressor = UNKNOWN;
        out.ventOnly = UNKNOWN;
        out.maxCool = maxCool(vd.acMaxCooling, current); // climate-parity
    }

    /** climate-parity: BYD's MAX for the rails: 1 on, 0 off while the reading is current, else unknown. */
    static int maxCool(int raw, boolean current) {
        if (!current || (raw != 0 && raw != 1)) return UNKNOWN;
        return raw == 1 ? YES : NO;
    }

    private static float setpointC(int raw) {
        if (raw == BydVehicleData.UNAVAILABLE) return Float.NaN;
        if (raw >= BydDataCollector.AC_SETPOINT_MIN_F && raw <= BydDataCollector.AC_SETPOINT_MAX_F) {
            return round((raw - 32) * 5.0 / 9.0, 2f);
        }
        if (raw >= BydDataCollector.AC_SETPOINT_MIN_C && raw <= BydDataCollector.AC_SETPOINT_MAX_C) return raw;
        return Float.NaN;
    }

    private static void seat(int[] out, int[] in) {
        for (int i = 0; i < 2; i++) {
            int v = in != null && in.length > i ? in[i] : BydVehicleData.UNAVAILABLE;
            out[i] = v >= 0 && v <= 3 ? v : UNKNOWN;
        }
    }

    /**
     * seat-levels: a front seat's top level for the rails: core's decision ({@code decided}: 2, 3, or UNKNOWN before the
     * first), and 3 while the seat reads its third level ({@code level} 3), which is itself the car's proof.
     */
    static int seatTop(int decided, int level) {
        return level == 3 ? 3 : decided;
    }

    /**
     * The seats' ventilation levels ({@code cool}) for the rails. A DiLink 3/4 collector writes 0 for a level it couldn't
     * read (its zero fallback: a car without ventilated seats answers 65535), so such a car said "off" and the
     * launcher's bar took its seats for ventilated ones. There a 0 counts only from a complete seat read
     * ({@code seatClimateAtMs}, set when all four levels answered). A level above off is always a reading, and DiLink 5
     * leaves a level it couldn't read unavailable.
     */
    static void seatVent(int[] out, int[] cool, boolean di5, long seatClimateAtMs) {
        seat(out, cool);
        if (di5 || seatClimateAtMs > 0L) return;
        for (int i = 0; i < 2; i++) {
            if (out[i] == 0) out[i] = UNKNOWN;
        }
    }

    private static void sampleLamps(VehicleSnapshot out, BydVehicleData vd, boolean di5) {
        int turnBits = VehicleSnapshot.LAMP_TURN_LEFT | VehicleSnapshot.LAMP_TURN_RIGHT;
        int lamps = out.lamps & turnBits;
        int known = out.lampsKnown & turnBits;
        if (vd != null) {
            if (!di5 || vd.isLightKnown(BydVehicleData.LIGHT_KNOWN_LOW_BEAM)) {
                known |= VehicleSnapshot.LAMP_LOW_BEAM;
                if (vd.lowBeam) lamps |= VehicleSnapshot.LAMP_LOW_BEAM;
            }
            if (!di5 || vd.isLightKnown(BydVehicleData.LIGHT_KNOWN_HIGH_BEAM)) {
                known |= VehicleSnapshot.LAMP_HIGH_BEAM;
                if (vd.highBeam) lamps |= VehicleSnapshot.LAMP_HIGH_BEAM;
            }
            if (!di5 || vd.isLightKnown(BydVehicleData.LIGHT_KNOWN_FRONT_FOG)) {
                known |= VehicleSnapshot.LAMP_FRONT_FOG;
                if (vd.frontFog) lamps |= VehicleSnapshot.LAMP_FRONT_FOG;
            }
            if (!di5 || vd.isLightKnown(BydVehicleData.LIGHT_KNOWN_REAR_FOG)) {
                known |= VehicleSnapshot.LAMP_REAR_FOG;
                if (vd.rearFog) lamps |= VehicleSnapshot.LAMP_REAR_FOG;
            }
            if (!di5 || vd.isLightKnown(BydVehicleData.LIGHT_KNOWN_TURN_HAZARD)) {
                known |= VehicleSnapshot.LAMP_HAZARD;
                if (vd.hazard) lamps |= VehicleSnapshot.LAMP_HAZARD;
            }
            if (!di5 || vd.isLightKnown(BydVehicleData.LIGHT_KNOWN_DRL)) {
                known |= VehicleSnapshot.LAMP_DRL;
                if (vd.dayTimeLight) lamps |= VehicleSnapshot.LAMP_DRL;
            }
        }
        out.lamps = lamps;
        out.lampsKnown = known;
    }

    /**
     * lv2-ambientaccent: the colour the ambient light shows, for the launcher's accent: the colour index the collector
     * holds (its poll and the car's colour events) in the palette the reader found; 0 while either is unknown or the
     * light is switched off.
     */
    private static void sampleAmbient(VehicleSnapshot out, BydVehicleData vd) {
        out.ambientArgb = vd == null ? 0 : com.overdrive.app.byd.light.AmbientPalette.shownArgb(
                vd.ambientColourKnown, vd.ambientColour, vd.ambientEnabled, out.ambientPalette);
    }

    private void sampleAdas(VehicleSnapshot out, BydDataCollector collector, long now) {
        AdasCanSnapshot s = adasSnapshot(collector, now);
        Fresh<AccState> acc = s.getAcc();
        out.accActive = acc != null ? (acc.getValue().getActive() ? YES : NO) : UNKNOWN;
        Float set = acc != null && acc.getValue().getActive() ? acc.getValue().getSetKmh() : null;
        out.accSetKmh = set != null && set > 0 && set < 250 ? Math.round(set) : UNKNOWN;
        Fresh<Boolean> icc = s.getIccEngaged();
        out.laneAssist = icc != null ? (icc.getValue() ? YES : NO) : UNKNOWN;
        Fresh<LaneDeparture> ldw = s.getLdw();
        out.laneWarn = ldw != null ? (ldw.getValue().getLeft() ? VehicleSnapshot.LANE_WARN_LEFT : 0)
                | (ldw.getValue().getRight() ? VehicleSnapshot.LANE_WARN_RIGHT : 0) : UNKNOWN;
        Fresh<Integer> sign = s.getSign();
        out.speedLimitKmh = sign != null && sign.getValue() > 0 && sign.getValue() < 200 ? sign.getValue() : UNKNOWN;
        // Blind spot: the CAN report while fresh, else the car's blind-spot events (every platform).
        Fresh<BlindSpotLevels> bsd = s.getBsd();
        int left = bsd != null ? bsd.getValue().getLeft() : -1;
        int right = bsd != null ? bsd.getValue().getRight() : -1;
        // The events say nothing while the car is off (the radar sleeps): unknown then, as the HTTP summary is not.
        if ((left < 0 || right < 0) && out.acc == YES) {
            try {
                if (left < 0) left = com.overdrive.app.automation.condition.BlindSpotEvent.widgetLevel(true);
                if (right < 0) right = com.overdrive.app.automation.condition.BlindSpotEvent.widgetLevel(false);
            } catch (Throwable unavailable) {
                // Stays unknown.
            }
        }
        out.bsdLeft = left >= 0 ? left : UNKNOWN;
        out.bsdRight = right >= 0 ? right : UNKNOWN;
    }

    private AdasCanSnapshot adasSnapshot(BydDataCollector collector, long now) {
        if (now - adasAt < ADAS_MS && adasAt != Long.MIN_VALUE) return adas;
        adasAt = now;
        AdasCanSnapshot s = AdasCanSnapshot.EMPTY;
        AdasCanMonitor m = monitor(collector);
        if (m != demandMonitor) applyDemand(m);
        try {
            if (m != null) s = m.snapshot();
        } catch (Throwable unavailable) {
            s = AdasCanSnapshot.EMPTY;
        }
        adas = s;
        return s;
    }

    @Override
    public boolean sampleTraffic(TrafficFrame out, long now) {
        BydDataCollector collector = collector();
        AdasCanSnapshot s = adasSnapshot(collector, now);
        float ego;
        synchronized (shared) {
            ego = shared.speedAtMs > 0 && now - shared.speedAtMs <= SPEED_MAX_AGE_MS ? shared.speedKmh : Float.NaN;
        }
        return traffic.fill(out, s, ego, now);
    }

    @Override
    public void setDemand(boolean snapshots, boolean trafficOn) {
        demandedSnapshots = snapshots;
        demandedTraffic = trafficOn;
        applyDemand(monitor(collector()));
        if (!trafficOn) traffic.reset();
    }

    // The monitor may appear after a client attached (the collector opens it during init): demand on it then.
    private void applyDemand(AdasCanMonitor m) {
        int want = demandedTraffic ? 2 : demandedSnapshots ? 1 : 0;
        if (m == demandMonitor && want == demandLevel) return;
        try {
            if (demandMonitor != null && demandMonitor != m) demandMonitor.release(ADAS_OWNER);
            if (m == null) {
                if (want > 0 && !adasMissingLogged) {
                    adasMissingLogged = true;
                    log.info("No ADAS CAN reports yet: cruise, lanes and radar objects stay unknown until there are");
                }
            } else if (want == 2) {
                m.demand(ADAS_OWNER, TRAFFIC_GROUPS);
                log.info("ADAS reports demanded for snapshots and traffic");
            } else if (want == 1) {
                m.demand(ADAS_OWNER, SNAPSHOT_GROUPS);
                log.info("ADAS reports demanded for snapshots");
            } else if (demandLevel > 0) {
                m.release(ADAS_OWNER);
                log.info("ADAS reports released");
            }
        } catch (Throwable unavailable) {
            // No ADAS reports on this car.
        }
        demandMonitor = m;
        demandLevel = want;
    }

    private static AdasCanMonitor monitor(BydDataCollector collector) {
        try {
            return collector != null ? collector.adasCan() : null;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    // ── Reader thread ────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void refreshSoon() {
        refreshSoon = true;
    }

    @Override
    public long readSlow(long now, boolean boosted) {
        BydDataCollector collector = collector();
        BydVehicleData vd = data(collector);
        boolean acc = com.overdrive.app.monitor.AccMonitor.isAccOn();
        boolean dark = !acc && RailsHost.dark(); // the rails back off; speed keeps its 1 s
        boolean di5 = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
        boolean refresh = refreshSoon;
        refreshSoon = false;
        boolean changed = false;

        if (due(now, speedAt, acc ? SPEED_DRIVING_MS : SPEED_PARKED_MS)) {
            speedAt = now;
            double kmh = Double.NaN;
            try {
                kmh = acc && collector != null ? collector.readSpeedNowKmh(SPEED_DRIVING_MS) : Double.NaN;
            } catch (Throwable unavailable) {
                kmh = Double.NaN;
            }
            if (!finite(kmh) && vd != null) kmh = vd.speedKmh;
            if (!acc && !finite(kmh)) kmh = 0;
            next.speedKmh = finite(kmh) && kmh >= 0 && kmh < 400 ? round(kmh, 10f) : Float.NaN;
            next.speedAtMs = SystemClock.uptimeMillis();
            readBrake(collector, acc, next.speedKmh, next.speedAtMs); // lv2-drive2
            changed = true;
        }
        if (due(now, energyModeAt, ENERGY_MODE_MS)) { // lv2-drive2
            energyModeAt = now;
            readEnergyMode(collector, acc);
            changed = true;
        }
        if (livePowerWanted(RailsHost.powerShown(), acc, di5)) { // lv2-power
            if (due(now, powerAt, POWER_LIVE_MS)) {
                powerAt = now;
                readPowerLive(collector);
                changed = true;
            }
        } else if (next.livePowerAtMs != 0L) {
            // out of sight, or the car went off: the poll's reading again at once
            next.livePowerAtMs = 0L;
            next.livePowerKw = Float.NaN;
            powerAt = 0L;
            changed = true;
        }
        if (due(now, turnAt, acc ? TURN_MS : dark ? DARK_READ_MS : SPEED_PARKED_MS)) {
            turnAt = now;
            readTurn(collector, now);
            changed = true;
        }
        if (due(now, chargingAt, CHARGING_MS)) {
            chargingAt = now;
            readCharging(vd);
            changed = true;
        }
        if (refresh || due(now, bodyAt, boosted ? BODY_BOOST_MS : dark ? DARK_READ_MS : BODY_MS)) {
            bodyAt = now;
            readBody(collector, vd, di5);
            changed = true;
        }
        if (refresh || due(now, climateAt, CLIMATE_LIVE_MS)) {
            climateAt = now;
            readClimateLive(collector, vd, di5);
            changed = true;
        }
        if (due(now, seatFitAt, SEAT_FIT_MS)) { // seatcaps
            seatFitAt = now;
            readSeatFit(collector, vd, di5, now);
            changed = true;
        }
        if (due(now, sentryAt, SENTRY_MS)) {
            sentryAt = now;
            readSentryState();
            changed = true;
        }
        if (due(now, eventsAt, EVENTS_MS)) {
            eventsAt = now;
            readEvents();
            changed = true;
        }
        if (due(now, thermalAt, THERMAL_MS)) {
            thermalAt = now;
            readThermal();
            changed = true;
        }
        if (due(now, energyAt, ENERGY_SLOW_MS)) {
            energyAt = now;
            readEnergySlow();
            changed = true;
        }
        if (due(now, capAt, CHARGE_CAP_MS)) {
            capAt = now;
            readChargeTarget(collector);
            changed = true;
        }
        boolean configAsked = configSoon;
        configSoon = false;
        if (configDue(configAsked, now, configAt)) {
            configAt = now;
            readConfig(collector);
            changed = true;
        }
        if (readAirVentsIfDue(collector, vd, di5, refresh, now)) changed = true; // climate-vents
        if (readLightsIfDue(collector, acc, refresh, now)) changed = true; // lights
        if (due(now, envAt, ENV_MS)) {
            envAt = now;
            readEnv();
            changed = true;
        }
        if (due(now, displayDayNightAt, DISPLAY_DAY_NIGHT_MS)) {
            displayDayNightAt = now;
            displayDayNight = com.overdrive.app.byd.BydCarSettings.getInstance().readDisplayDayNight();
        }
        if (due(now, lightAt, LIGHT_MS)) {
            lightAt = now;
            readLight(collector);
            changed = true;
        }
        if (due(now, ambientAt, ambientPalettePeriod(next.ambientPalette != null, di5))) {
            ambientAt = now;
            readAmbientPalette(collector, di5);
            changed = true;
        }
        if (changed) {
            synchronized (shared) {
                shared.copyFrom(next);
            }
        }
        // Sleep until the soonest item is due: 100 ms while driving (speed), about a second while parked.
        long wait = Math.min(acc ? SPEED_DRIVING_MS : SPEED_PARKED_MS, acc ? TURN_MS : SPEED_PARKED_MS);
        wait = Math.min(wait, Math.min(CHARGING_MS, SENTRY_MS));
        if (boosted) wait = Math.min(wait, BODY_BOOST_MS);
        return wait;
    }

    /** Forgets the reader's schedule so the next read covers every field (a feed that starts again). */
    @Override
    public void restart() {
        speedAt = turnAt = chargingAt = bodyAt = climateAt = sentryAt = eventsAt = thermalAt = energyAt = capAt =
                configAt = envAt = 0L;
        energyModeAt = 0L; // lv2-drive2
        powerAt = 0L; // lv2-power
        seatFitAt = 0L; // seatcaps
        airVentsAt = 0L; // climate-vents
        lightsAt = 0L; // lights
        lightAt = displayDayNightAt = 0L;
        if (next.ambientPalette == null) ambientAt = 0L; // lv2-ambientaccent: a known palette is the trim's, kept
        eventsTotal = -1L;
        latestEvent = null; // lv2-sentry
    }

    private static boolean due(long now, long at, long period) {
        return at == 0L || now - at >= period || now < at;
    }

    /**
     * lv2-ambientaccent: the palette the car's ambient colour index means (AmbientPalette.carPalette), kept when it is
     * the same, so the feed's snapshots share one array; logged when it changes.
     */
    private void readAmbientPalette(BydDataCollector collector, boolean di5) {
        int[] palette;
        try {
            palette = di5 ? com.overdrive.app.server.VehicleControlApiHandler.diLink5AmbientArgb()
                    : collector == null ? null
                    : com.overdrive.app.byd.light.AmbientPalette.carPalette(collector.ambientColourCount(), false, null);
        } catch (Throwable unavailable) {
            palette = null;
        }
        if (java.util.Arrays.equals(palette, next.ambientPalette)) return;
        next.ambientPalette = palette;
        LauncherAccent.carPalette(palette);
        log.info("Launcher ambient palette: " + (palette == null ? "unknown" : palette.length + " colours"));
    }

    // ── lv2-drive2: the brakes and the EV/HEV choice ───────────────────────────────────────────────────────────────

    /**
     * The brakes as Custom Layouts reads them: on while the pedal is pressed or the stop lamps are lit (regeneration
     * can light them with the pedal up). The stop-lamp register's lit value is learned ({@link StopLamp}). Unknown with
     * the car off or neither read answering.
     */
    private void readBrake(BydDataCollector collector, boolean acc, float kmh, long at) {
        next.brakeAtMs = at;
        if (!acc || collector == null) {
            next.brake = UNKNOWN;
            return;
        }
        int pct;
        try {
            pct = collector.readBrakeNow(SPEED_DRIVING_MS);
        } catch (Throwable unavailable) {
            pct = BydVehicleData.UNAVAILABLE;
        }
        int raw;
        try {
            raw = collector.readStopLightRawNow(SPEED_DRIVING_MS);
        } catch (Throwable unavailable) {
            raw = BydVehicleData.UNAVAILABLE;
        }
        boolean pedalKnown = pct >= 0 && pct <= 100;
        int lamp = stopLamp.decode(at, raw, pedalKnown ? pct : -1, kmh);
        if ((pedalKnown && pct > 0) || lamp == YES) next.brake = YES;
        else if (pedalKnown || lamp == NO) next.brake = NO;
        else next.brake = UNKNOWN;
    }

    /**
     * lv2-power: the drive power now, kW (+ drawing, − regen), as {@link #drivePowerNowKw} reads it, a reading the
     * cluster feed or core's live widgets made at most {@link #POWER_LIVE_MS} ago reused. NaN without an answer, and
     * then the feed takes the poll's.
     */
    private void readPowerLive(BydDataCollector collector) {
        double kw;
        try {
            kw = collector != null ? drivePowerNowKw(collector, POWER_LIVE_MS) : Double.NaN;
        } catch (Throwable unavailable) {
            kw = Double.NaN;
        }
        next.livePowerKw = finite(kw) && Math.abs(kw) < 1_000 ? round(kw, 10f) : Float.NaN;
        next.livePowerAtMs = SystemClock.uptimeMillis();
    }

    /**
     * lv2-power: the DiLink 3/4 drive power now, kW (+ drawing, − regen), as the cluster's fast sampler reads it: a
     * battery-electric car's bus power, else a plug-in hybrid's ENGINE_POWER (its drive power); the collector's own
     * drivetrain verdict decides which answers. Either reuses another reader's reading at most maxAgeMs old.
     */
    static double drivePowerNowKw(BydDataCollector c, long maxAgeMs) {
        double kw = c.readDrivePowerNowKw(maxAgeMs);
        return finite(kw) ? kw : c.readHybridDrivePowerNowKw(maxAgeMs);
    }

    /** A plug-in hybrid's EV/HEV choice as its cluster shows it; never on a car without an engine. */
    private void readEnergyMode(BydDataCollector collector, boolean acc) {
        if (!acc || collector == null || next.phev != YES) {
            next.energyMode = UNKNOWN;
            return;
        }
        try {
            com.overdrive.app.byd.SelectedEnergyMode m = collector.readSelectedEnergyNow(true);
            next.energyMode = m.isHev() ? VehicleSnapshot.ENERGY_MODE_HEV : m.isEv() ? VehicleSnapshot.ENERGY_MODE_EV : UNKNOWN;
        } catch (Throwable unavailable) {
            next.energyMode = UNKNOWN;
        }
    }

    /**
     * The stop-lamp register's values, learned as Custom Layouts learns them: the off value is the one that holds with
     * the pedal up and the car not slowing hard (DiLink 3 reads 3), the lit one is what it reads under a firm press. A
     * register that never follows a firm press is dropped. YES lit, NO off, UNKNOWN otherwise. Reader thread.
     */
    static final class StopLamp {
        private static final int FIRM_PCT = 5;
        private static final long PRESSED_MS = 1_500L;
        private static final long CALM_MS = 1_500L;
        private int offRaw = 3;
        private int onRaw = BydVehicleData.UNAVAILABLE;
        private int calmRaw = BydVehicleData.UNAVAILABLE;
        private long calmSince = -1L;
        private long pressedSince = -1L;
        private boolean dead;
        private float lastKmh = Float.NaN;
        private long lastAt;
        private float decel;

        int decode(long now, int raw, int pedalPct, float kmh) {
            // m/s² of slowing, smoothed over the speed reads
            if (!Float.isNaN(kmh) && !Float.isNaN(lastKmh) && now > lastAt && now - lastAt < 1_000L) {
                float a = (lastKmh - kmh) / 3.6f / ((now - lastAt) / 1000f);
                decel += 0.3f * (a - decel);
            }
            lastKmh = kmh;
            lastAt = now;
            if (dead || raw == BydVehicleData.UNAVAILABLE) return UNKNOWN;
            if (pedalPct > FIRM_PCT) {
                if (pressedSince < 0) pressedSince = now;
                if (raw != offRaw && raw != onRaw) {
                    onRaw = raw;
                } else if (raw == offRaw && onRaw == BydVehicleData.UNAVAILABLE && now - pressedSince > PRESSED_MS) {
                    dead = true;
                    return UNKNOWN;
                }
            } else {
                pressedSince = -1L;
            }
            if (pedalPct == 0 && decel < 0.5f) {
                if (raw != calmRaw) { calmRaw = raw; calmSince = now; }
                else if (now - calmSince > CALM_MS && raw != offRaw && raw != onRaw) offRaw = raw;
            } else {
                calmRaw = BydVehicleData.UNAVAILABLE;
            }
            return raw == onRaw ? YES : raw == offRaw ? NO : UNKNOWN;
        }
    }

    // Turn lamps blink at about 1.5 Hz: any lit phase within TURN_HOLD_MS reads as on.
    private void readTurn(BydDataCollector collector, long now) {
        int packed = -1;
        try {
            packed = collector != null ? collector.readTurnNow(TURN_MS) : -1;
        } catch (Throwable unavailable) {
            packed = -1;
        }
        if (packed < 0) {
            next.turnKnown = false;
            next.turnMask = 0;
            return;
        }
        if ((packed & 1) != 0) turnLeftOnAt = now;
        if ((packed & 2) != 0) turnRightOnAt = now;
        int mask = 0;
        if (turnLeftOnAt >= 0 && now - turnLeftOnAt <= TURN_HOLD_MS) mask |= 1;
        if (turnRightOnAt >= 0 && now - turnRightOnAt <= TURN_HOLD_MS) mask |= 2;
        next.turnKnown = true;
        next.turnMask = mask;
    }

    private void readCharging(BydVehicleData vd) {
        int gun = vd != null ? vd.chargingGunState : BydVehicleData.UNAVAILABLE;
        boolean vtol = vd != null && vd.vtolCharging;
        boolean charging = false;
        float kw = Float.NaN;
        try {
            com.overdrive.app.monitor.ChargingDetector detector =
                    com.overdrive.app.monitor.ChargingDetector.getInstance();
            charging = detector != null && detector.isCharging();
            boolean plugged = gun == 2 || gun == 3 || gun == 4;
            if (charging || plugged) {
                com.overdrive.app.monitor.ChargingStateData cs =
                        com.overdrive.app.monitor.VehicleDataMonitor.getInstance().getChargingState();
                if (cs != null) {
                    // A constant-voltage taper is charging even though the BMS calls the session finished.
                    if (cs.isTaperCharging) charging = true;
                    // Measured only: a nominal placeholder is never published.
                    if (!cs.isEstimated && finite(cs.chargingPowerKW) && cs.chargingPowerKW >= 0
                            && cs.chargingPowerKW <= 500) {
                        kw = round(cs.chargingPowerKW, 10f);
                    }
                }
            }
        } catch (Throwable unavailable) {
            // Keeps what the gun state says.
        }
        int state;
        if (vtol || gun == 5) state = VehicleSnapshot.CHARGE_DISCHARGING;
        else if (charging) state = VehicleSnapshot.CHARGE_CHARGING;
        else if (gun == 2 || gun == 3 || gun == 4) state = VehicleSnapshot.CHARGE_PLUGGED;
        else if (gun == 1) state = VehicleSnapshot.CHARGE_UNPLUGGED;
        else state = UNKNOWN;
        next.chargeState = state;
        next.chargeKw = state == VehicleSnapshot.CHARGE_CHARGING ? kw : Float.NaN;
        int sessionVerdict = com.overdrive.app.monitor.ChargingTypeClassifier.UNKNOWN;
        if (state == VehicleSnapshot.CHARGE_CHARGING) {
            try {
                com.overdrive.app.monitor.SocHistoryDatabase db =
                        com.overdrive.app.monitor.SocHistoryDatabase.getInstance();
                if (db != null) sessionVerdict = db.getOpenChargingSessionTypeVerdict();
            } catch (Throwable unavailable) {
                sessionVerdict = com.overdrive.app.monitor.ChargingTypeClassifier.UNKNOWN;
            }
        }
        next.chargeDc = chargeDcOf(gun, next.chargeKw, state == VehicleSnapshot.CHARGE_CHARGING, sessionVerdict);
        int eta = UNKNOWN;
        if (state == VehicleSnapshot.CHARGE_CHARGING) {
            try {
                com.overdrive.app.monitor.SocHistoryDatabase db =
                        com.overdrive.app.monitor.SocHistoryDatabase.getInstance();
                if (db != null && db.getOpenChargingSessionStart() > 0) {
                    int ttf = db.getOpenChargingSessionTimeToFullMin();
                    if (ttf > 0 && ttf < 100 * 60) eta = ttf;
                }
            } catch (Throwable unavailable) {
                eta = UNKNOWN;
            }
        }
        next.chargeEtaMin = eta;
    }

    /**
     * The charger's kind for the snapshot: {@code YES} DC, {@code NO} AC, {@code UNKNOWN} until it is proved, by the
     * guarded verdict ABRP, MQTT and session pricing use (ChargingTypeClassifier). A DC gun report counts once a DC-sized
     * measured power stands behind it, so a misread gun no longer shows an AC charge as DC; a combo or unread gun is DC
     * from a power no AC charger reaches; the open session's proved verdict ({@code sessionVerdict}) carries a DC
     * charge through its taper. While not charging only the gun speaks, and only an AC gun is proof.
     */
    static int chargeDcOf(int gun, float measuredKw, boolean charging, int sessionVerdict) {
        int v = charging
                ? com.overdrive.app.monitor.ChargingTypeClassifier.classifyLive(
                        gun, Float.isNaN(measuredKw) || Float.isInfinite(measuredKw) ? 0 : measuredKw, sessionVerdict)
                : com.overdrive.app.monitor.ChargingTypeClassifier.classify(gun, 0);
        return v == com.overdrive.app.monitor.ChargingTypeClassifier.DC ? YES
                : v == com.overdrive.app.monitor.ChargingTypeClassifier.AC ? NO : UNKNOWN;
    }

    private void readBody(BydDataCollector collector, BydVehicleData vd, boolean di5) {
        if (collector == null) {
            next.locked = UNKNOWN;
            next.lockScope = VehicleSnapshot.LOCK_SCOPE_UNKNOWN;
            next.doorsKnown = 0;
            next.doorsOpen = 0;
            next.bootOpen = UNKNOWN;
            next.chargePortOpen = UNKNOWN;
            return;
        }
        // Whole-car lock from the SDK array's derived overall cell, else the driver's door from the local rail.
        int overall = -1;
        if (vd != null && vd.doorLockStatus != null && vd.doorLockStatus.length >= 7) {
            // The vehicle-control state's encoding: 1 locked, 2 unlocked. DiLink 5 reports the cloud's (2 locked).
            int raw = vd.doorLockStatus[6];
            overall = di5 ? (raw == 2 ? 1 : raw == 1 ? 2 : -1) : raw;
        }
        if (overall == 1 || overall == 2) {
            next.locked = overall == 1 ? YES : NO;
            next.lockScope = VehicleSnapshot.LOCK_SCOPE_VEHICLE;
        } else {
            int driver;
            try {
                driver = collector.readDoorLockState();
            } catch (Throwable unavailable) {
                driver = 0;
            }
            if (driver == BydDataCollector.DOOR_STATE_LOCK || driver == BydDataCollector.DOOR_STATE_UNLOCK) {
                next.locked = driver == BydDataCollector.DOOR_STATE_LOCK ? YES : NO;
                next.lockScope = VehicleSnapshot.LOCK_SCOPE_DRIVER_DOOR;
            } else {
                next.locked = UNKNOWN;
                next.lockScope = VehicleSnapshot.LOCK_SCOPE_UNKNOWN;
            }
        }
        int[] d = null;
        try {
            d = collector.readAllDoorOpenStates();
        } catch (Throwable unavailable) {
            d = null;
        }
        int open = 0;
        int known = 0;
        int[] bits = {VehicleSnapshot.DOOR_FRONT_LEFT, VehicleSnapshot.DOOR_FRONT_RIGHT,
                VehicleSnapshot.DOOR_REAR_LEFT, VehicleSnapshot.DOOR_REAR_RIGHT, VehicleSnapshot.DOOR_HOOD};
        for (int i = 0; i < bits.length; i++) {
            int v = d != null && d.length > i ? d[i] : -1;
            if (v == 0 || v == 1) {
                known |= bits[i];
                if (v == 1) open |= bits[i];
            }
        }
        next.doorsOpen = open;
        next.doorsKnown = known;
        int boot = d != null && d.length > 5 ? d[5] : -1;
        next.bootOpen = boot == 1 ? YES : boot == 0 ? NO : UNKNOWN;
        int port = d != null && d.length > 6 ? d[6] : -1;
        next.chargePortOpen = port == 1 ? YES : port == 0 ? NO : UNKNOWN;
    }

    /**
     * climate-vents: the front electric vents, only while a launcher's climate panel shows them (RailsHost.airVentsShown)
     * and the car is on: at once when the panel opens or a command ends, then every couple of seconds ({@link AirVents}).
     * DiLink 5 has no route for them and reads none; a car that is off says nothing of them. True when the fields
     * changed.
     */
    private boolean readAirVentsIfDue(BydDataCollector collector, BydVehicleData vd, boolean di5, boolean refresh,
                                      long now) {
        boolean shown = RailsHost.airVentsShown();
        boolean opened = shown && !airVentsWereShown;
        airVentsWereShown = shown;
        boolean powered = vd != null && vd.powerLevel != BydVehicleData.UNAVAILABLE && vd.powerLevel >= 2;
        if (di5 || !powered) {
            airVentsAt = 0L;
            airVentsNoSince = 0L;
            int idle = AirVents.idleFitted(di5);
            if (next.airVents == idle && next.airVentMode[0] == UNKNOWN && next.airVentRange[0] == UNKNOWN) return false;
            next.airVents = idle;
            AirVents.clear(next.airVentMode, next.airVentH, next.airVentV, next.airVentRange);
            return true;
        }
        if (!AirVents.due(shown, refresh || opened, now, airVentsAt)) return false;
        airVentsAt = now;
        boolean read = collector != null && collector.readAcVentsNow(airVentReading);
        int fitted = read ? AirVents.fitted(airVentReading.supported, false) : UNKNOWN;
        // a NO only once it holds (the AC may answer 0 at first); no answer keeps the last word and the last reading
        if (fitted != NO) airVentsNoSince = 0L;
        else if (airVentsNoSince == 0L) airVentsNoSince = now;
        next.airVents = AirVents.settle(next.airVents, fitted, airVentsNoSince, now);
        int act = AirVents.action(read, airVentReading.supported, next.airVents);
        if (act == AirVents.FILL) {
            AirVents.fill(airVentReading, next.airVents, next.rightHandDrive == YES, next.airVentMode, next.airVentH,
                    next.airVentV, next.airVentRange);
        } else if (act == AirVents.CLEAR) {
            AirVents.clear(next.airVentMode, next.airVentH, next.airVentV, next.airVentRange);
        }
        if (next.airVents != airVentsLogged) {
            airVentsLogged = next.airVents;
            log.info("Air vents: " + (next.airVents == YES ? "electric front vents, read while a climate panel is open"
                    : next.airVents == NO ? "the car says it has no electric front vents" : "the car doesn't say"));
        }
        return true;
    }

    /**
     * lights: whether the reader asks the car about its light switches now: while a panel shows them ({@code shown}), at
     * once on {@code refresh} (a command ended, the panel just opened) and every second; otherwise only with the car on
     * and until it said that its screen has them ({@code onScreen} YES).
     */
    static boolean lightsDue(boolean shown, boolean refresh, boolean acc, int onScreen, long now, long at) {
        if (shown) return refresh || due(now, at, LIGHTS_MS);
        return acc && onScreen != YES && due(now, at, LIGHTS_ASK_MS);
    }

    private boolean readLightsIfDue(BydDataCollector collector, boolean acc, boolean refresh, long now) {
        boolean shown = RailsHost.lightsShown();
        boolean opened = shown && !lightsWereShown;
        lightsWereShown = shown;
        if (collector == null || !lightsDue(shown, refresh || opened, acc, next.lightsOnScreen, now, lightsAt)) return false;
        lightsAt = now;
        int screen = bit(readInt(collector::readLightsOnScreenNow));
        if (screen != UNKNOWN) next.lightsOnScreen = screen; // no answer keeps the last one
        if (shown) {
            int mode = readInt(collector::readHeadlightModeNow);
            next.headlights = mode >= VehicleSnapshot.HEADLIGHTS_OFF && mode <= VehicleSnapshot.HEADLIGHTS_DIPPED
                    ? mode : UNKNOWN;
            next.rearFog = bit(readInt(collector::readRearFogSwitchNow));
            next.daytimeLights = bit(readInt(collector::readDrlNow));
        }
        String line = (next.lightsOnScreen == YES ? "the screen has them" : next.lightsOnScreen == NO
                ? "a ring on the stalk has them" : "the car doesn't say where they are") + (shown ? "; headlight switch "
                + said(next.headlights) + ", rear fog " + said(next.rearFog) + ", daytime " + said(next.daytimeLights) : "");
        if (!line.equals(lightsLogged) && (shown || next.lightsOnScreen != UNKNOWN)) {
            lightsLogged = line;
            log.info("Light switches: " + line);
        }
        return true;
    }

    private static String said(int v) {
        return v == UNKNOWN ? "unknown" : String.valueOf(v);
    }

    private void readClimateLive(BydDataCollector collector, BydVehicleData vd, boolean di5) {
        boolean powered = vd != null && vd.powerLevel != BydVehicleData.UNAVAILABLE && vd.powerLevel >= 2;
        // The climate's zones while powered: DiLink 3/4's control register, else both setpoints reading (DiLink 5).
        int zones = collector == null || !(powered || di5) || vd == null ? BydVehicleData.UNAVAILABLE
                : BydDataCollector.climateZones(di5 ? BydVehicleData.UNAVAILABLE
                        : readInt(collector::readAcTemperatureControlModeNow), vd.acSetpointDriver, vd.acSetpointPassenger);
        next.climateZones = zones == 1 || zones == 2 ? zones : UNKNOWN;
        readRearAc(collector, powered);
        // DiLink 3/4 only, while powered, as vehicle control reads them.
        if (collector == null || di5 || !powered) {
            next.climateAuto = UNKNOWN;
            next.sync = UNKNOWN;
            next.defrostFront = UNKNOWN;
            next.defrostRear = UNKNOWN;
            return;
        }
        next.climateAuto = yesNo(() -> collector.readAcAutoModeNow());
        next.sync = yesNo(() -> collector.readAcTemperatureSyncNow());
        next.defrostFront = yesNo(() -> collector.readAcDefrostNow(1));
        next.defrostRear = yesNo(() -> collector.readAcDefrostNow(2));
    }

    /** rear-ac: whether the car has a rear A/C, and while it is on that A/C's power, level and lock. */
    private void readRearAc(BydDataCollector collector, boolean powered) {
        Boolean fitted = collector != null ? collector.rearAcFitted() : null;
        boolean has = Boolean.TRUE.equals(fitted);
        boolean live = has && powered;
        next.rearAc = fitted == null ? UNKNOWN : has ? YES : NO;
        next.rearFanTop = has ? collector.rearAcFanTop() : UNKNOWN;
        next.rearAcOn = live ? bit(readInt(collector::readRearAcPowerNow)) : UNKNOWN;
        int level = live ? readInt(collector::readRearAcWindLevelNow) : BydVehicleData.UNAVAILABLE;
        next.rearFanLevel = level == BydVehicleData.UNAVAILABLE ? UNKNOWN : level;
        next.rearAcLocked = live ? bit(readInt(collector::readRearAcLockNow)) : UNKNOWN;
    }

    private static int bit(int read) {
        return read == 1 ? YES : read == 0 ? NO : UNKNOWN;
    }

    /**
     * seatcaps: what the car says each front seat has ([SeatFitment]): its reported levels, DiLink 5's seat
     * configuration, and while the car is on DiLink 3/4's getters for the seats not decided yet. Logged as it changes.
     */
    private void readSeatFit(BydDataCollector collector, BydVehicleData vd, boolean di5, long now) {
        boolean powered = vd != null && vd.powerLevel != BydVehicleData.UNAVAILABLE && vd.powerLevel >= 2;
        long drive = com.overdrive.app.monitor.AccMonitor.lastAccOnElapsedMs();
        if (!powered || drive != seatFitDrive) {
            seatFit.carOff();
            seatFitDrive = drive;
            java.util.Arrays.fill(seatFitRawLogged, false);
        }
        if (vd != null) {
            for (int i = 0; i < 2; i++) {
                seatFit.level(i, true, at(vd.seatHeat, i));
                seatFit.level(i, false, at(vd.seatCool, i));
                if (di5) seatFit.config(i, false, at(vd.seatVentilationSupport, i));
            }
        }
        if (powered && !di5 && collector != null) {
            for (int c = 0; c < 4; c++) {
                final int seat = c / 2;
                final boolean heat = c % 2 == 0;
                if (!seatFit.wantsRead(seat, heat)) continue;
                int raw = readInt(() -> collector.readSeatClimateRaw(heat, seat + 1));
                seatFit.read(seat, heat, raw, now);
                // the car's first answer each drive, for the log (65535: BYD's "not available")
                if (!seatFitRawLogged[c] && raw != BydVehicleData.UNAVAILABLE) {
                    seatFitRawLogged[c] = true;
                    log.info("Seat fitment read: " + (seat == 0 ? "driver" : "passenger") + (heat ? " heating " : " ventilation ")
                            + "answered " + raw);
                }
            }
        }
        for (int i = 0; i < 2; i++) {
            next.seatHeatFitted[i] = seatFit.fitted(i, true);
            next.seatVentFitted[i] = seatFit.fitted(i, false);
        }
        // seat-levels: each seat's top level as core decided it from the car (a read of its third level, or BYD100F's
        // cooling range); 2 until proven
        if (collector != null) {
            for (int i = 0; i < 2; i++) {
                final int position = i + 1;
                int heatTop = readInt(() -> collector.getSeatHeatingTopLevel(position));
                int ventTop = readInt(() -> collector.getSeatCoolingTopLevel(position));
                next.seatHeatTop[i] = heatTop == 2 || heatTop == 3 ? heatTop : UNKNOWN;
                next.seatVentTop[i] = ventTop == 2 || ventTop == 3 ? ventTop : UNKNOWN;
            }
        }
        for (int c = 0; c < 4; c++) {
            int seat = c / 2;
            boolean heat = c % 2 == 0;
            int f = heat ? next.seatHeatFitted[seat] : next.seatVentFitted[seat];
            if (f == seatFitLogged[c]) continue;
            seatFitLogged[c] = f;
            log.info("Seat fitment: " + (seat == 0 ? "driver" : "passenger") + (heat ? " heating " : " ventilation ")
                    + (f == YES ? "yes" : f == NO ? "no" : "unknown") + (di5 ? " (DiLink 5)" : ""));
        }
    }

    private static int at(int[] a, int i) {
        return a != null && a.length > i ? a[i] : BydVehicleData.UNAVAILABLE;
    }

    private interface BoolRead {
        Boolean read();
    }

    private interface IntRead {
        int read();
    }

    private static int readInt(IntRead r) {
        try {
            return r.read();
        } catch (Throwable unavailable) {
            return BydVehicleData.UNAVAILABLE;
        }
    }

    private static int yesNo(BoolRead r) {
        try {
            return VehicleSnapshot.yesNo(r.read());
        } catch (Throwable unavailable) {
            return UNKNOWN;
        }
    }

    private void readSentryState() {
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline p =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            if (p == null) {
                next.sentryArmed = NO;
                next.recording = NO;
                return;
            }
            com.overdrive.app.surveillance.SurveillanceEngineGpu s = p.getSentry();
            next.sentryArmed = p.isSurveillanceMode() && s != null && s.isActive() ? YES : NO;
            next.recording = p.isEncoderWriting() ? YES : NO;
        } catch (Throwable unavailable) {
            next.sentryArmed = UNKNOWN;
            next.recording = UNKNOWN;
        }
    }

    private void readEvents() {
        try {
            com.overdrive.app.server.RecordingsIndex index = com.overdrive.app.server.RecordingsIndex.getInstance();
            if (!index.isAvailable()) return;
            com.overdrive.app.server.RecordingsIndex.Stats st = index.queryStats();
            next.sentryEventsToday = (int) Math.min(Integer.MAX_VALUE, st.sentryToday + st.proximityToday);
            long total = st.sentryCount + st.proximityCount;
            long now = SystemClock.uptimeMillis();
            // The newest event is looked up when the event count moves, and (lv2-sentry) again while it settles: its
            // sidecar, with the counts behind its kind and its hero frame, lands seconds after the clip is indexed.
            if (SentryEvent.reread(total != eventsTotal, latestEvent, now - latestSeenAt)) {
                eventsTotal = total;
                com.overdrive.app.server.RecordingsIndex.Filter f = new com.overdrive.app.server.RecordingsIndex.Filter();
                f.types = new java.util.HashSet<>(java.util.Arrays.asList("sentry", "proximity"));
                java.util.List<JSONObject> rows = index.queryRecordings(f, 1, 0);
                SentryEvent e = SentryEvent.of(rows != null && !rows.isEmpty() ? rows.get(0) : null);
                if (!SentryEvent.sameEvent(latestEvent, e)) latestSeenAt = now;
                latestEvent = e;
                next.sentryLastEventKind = e != null ? e.kind : VehicleSnapshot.EVENT_NONE;
                next.sentryLastEventLabel = e != null ? e.label : null;
                next.sentryLastEventAtMs = e != null ? e.atMs : 0L;
                next.sentryLastEventId = e != null ? e.id : null;
            }
            // lv2-sentry: today's latest event's still for the launcher's Sentry card, made only while no recording
            // is being written and the SoC is not hot
            String still = SentryEvent.stillFor(next.sentryEventsToday, latestEvent);
            boolean ready = com.overdrive.app.rails.widgets.SentryStills.get().want(still,
                    SentryEvent.settled(latestEvent, now - latestSeenAt),
                    com.overdrive.app.rails.widgets.SentryStills.gateOpen(next.recording, next.thermalLevel));
            next.sentryLastEventStill = ready ? YES : NO;
        } catch (Throwable unavailable) {
            eventsTotal = -1L;
        }
    }

    private void readThermal() {
        float c;
        try {
            c = com.overdrive.app.safekeep.util.Thermal.readCelsius();
        } catch (Throwable unavailable) {
            c = Float.NaN;
        }
        if (!finite(c) || c < -40 || c > 150) {
            next.socTempC = Float.NaN;
            next.thermalLevel = UNKNOWN;
            return;
        }
        next.socTempC = round(c, 1f);
        next.thermalLevel = c >= 90 ? VehicleSnapshot.THERMAL_CRITICAL : c >= 80 ? VehicleSnapshot.THERMAL_HOT
                : c >= 70 ? VehicleSnapshot.THERMAL_WARM : VehicleSnapshot.THERMAL_NORMAL;
    }

    private void readEnergySlow() {
        try {
            com.overdrive.app.monitor.SocHistoryDatabase db = com.overdrive.app.monitor.SocHistoryDatabase.getInstance();
            com.overdrive.app.abrp.SohEstimator soh = db != null ? db.getSohEstimator() : null;
            double pct = com.overdrive.app.abrp.SohEstimator.getDisplaySohOrOem(soh);
            next.sohPct = finite(pct) && pct > 0 && pct <= 120 ? round(pct, 10f) : Float.NaN;
        } catch (Throwable unavailable) {
            next.sohPct = Float.NaN;
        }
    }

    private void readChargeTarget(BydDataCollector collector) {
        try {
            int pct = collector != null ? collector.getChargeCapPercent() : -1;
            next.chargeTargetPct = collector != null && Boolean.TRUE.equals(collector.isChargeCapSupported())
                    && pct >= 50 && pct <= 100 ? pct : UNKNOWN;
        } catch (Throwable unavailable) {
            next.chargeTargetPct = UNKNOWN;
        }
    }

    private void readConfig(BydDataCollector collector) {
        try {
            JSONObject v = com.overdrive.app.config.UnifiedConfigManager.getVehicle();
            String id = v.optString("modelId", "");
            next.modelId = id.isEmpty() ? null : id;
            next.paintArgb = parseColor(v.optString("color", ""));
            // the owner's interior colour for the car pictures; empty is the model's own
            next.interiorArgb = parseColor(v.optString("interior", ""));
            // The car's own drive side (DiLink 5's steering-wheel setting, else DiLink 3's market), as the vehicle
            // page's seat tiles take it (#1844): the launcher lays its temperatures and seats out by it. The app's
            // driveSide defaults to "rhd", so it decides only for a car that says neither.
            boolean configRhd = !"lhd".equalsIgnoreCase(v.optString("driveSide", "rhd"));
            next.rightHandDrive = com.overdrive.app.byd.DriveSide.rightHandDrive(configRhd) ? YES : NO;
            JSONObject model = ModelManifest.find(id);
            String name = model != null ? model.optString("name", "") : "";
            next.modelName = name.isEmpty() ? null : name;
            next.phev = phevOf(model, collector != null ? collector.fuelCapableHybridAsProbed() : null);
        } catch (Throwable unavailable) {
            // Keeps the last reading.
        }
        try {
            // applang: the language OverDrive's pickers keep, which the launcher's own surfaces follow
            next.appLanguage = appLanguage(com.overdrive.app.server.LocaleManager.getRaw());
        } catch (Throwable unavailable) {
            // Keeps the last reading.
        }
        try {
            JSONObject th = com.overdrive.app.config.UnifiedConfigManager.getTyreThresholds();
            next.frontLow = th.optInt("frontLow", UNKNOWN);
            next.frontHigh = th.optInt("frontHigh", UNKNOWN);
            next.rearLow = th.optInt("rearLow", UNKNOWN);
            next.rearHigh = th.optInt("rearHigh", UNKNOWN);
            next.critical = th.optInt("criticalLow", UNKNOWN);
        } catch (Throwable unavailable) {
            // Defaults apply in the feed.
        }
    }

    /**
     * Whether the car is a plug-in hybrid, for the snapshot: the model manifest flags only its plug-in hybrids
     * ({@code "phev": true}), so a model it lists without the flag is battery-electric. Without such a model (none
     * picked, or one the manifest doesn't list) the collector's drivetrain verdict as it last probed it
     * ({@code probedHybrid}, a field read), else unknown.
     */
    static int phevOf(JSONObject model, Boolean probedHybrid) {
        if (model != null) return model.optBoolean("phev", false) ? YES : NO;
        return probedHybrid == null ? UNKNOWN : probedHybrid ? YES : NO;
    }

    private void readEnv() {
        try {
            com.overdrive.app.monitor.GpsMonitor gps = com.overdrive.app.monitor.GpsMonitor.getInstance();
            if (gps == null || !gps.hasLocation()) {
                next.night = UNKNOWN;
                return;
            }
            java.time.ZoneId zone = java.time.ZoneId.systemDefault();
            com.overdrive.app.automation.condition.SolarCalculator.SunTimes st =
                    com.overdrive.app.automation.condition.SolarCalculator.compute(
                            java.time.LocalDate.now(zone), gps.getLatitude(), gps.getLongitude(), zone);
            if (st == null) {
                next.night = UNKNOWN;
            } else {
                java.time.LocalTime t = java.time.LocalTime.now(zone);
                // lv2-daynight: wrap-aware, so a sunset after local midnight no longer reads as night nearly all day
                next.night = st.isNightAt(t.getHour() * 60 + t.getMinute()) ? YES : NO;
            }
        } catch (Throwable unavailable) {
            next.night = UNKNOWN;
        }
    }

    /**
     * The car's light sensor for the launcher's Auto day/night: BYD's level, 1 brightest (over 230 lux) to 5 darkest
     * (under 80 lux), unknown without a sensor. One "car day/night" line whenever its band (1, 2 to 4, 5, unknown), BYD's
     * own display day/night or the GPS sunset changes, so a drive at dusk shows which of the car's signals switch.
     */
    private void readLight(BydDataCollector collector) {
        int level = UNKNOWN;
        try {
            int v = collector != null ? collector.readLightIntensityNow() : UNKNOWN;
            if (v >= 1 && v <= 5) level = v;
        } catch (Throwable unavailable) {
            level = UNKNOWN;
        }
        next.lightLevel = level;
        int band = level == UNKNOWN ? 0 : level == 1 ? 1 : level == 5 ? 5 : 3;
        long now = SystemClock.elapsedRealtime();
        // the light alone at most once a minute: dappled shade on a drive flips it every few seconds
        boolean lightDue = band != loggedLightBand && (loggedLightAt == 0L || now - loggedLightAt >= 60_000L);
        if (lightDue || displayDayNight != loggedDisplayDayNight || next.night != loggedSun) {
            loggedLightAt = now;
            loggedLightBand = band;
            loggedDisplayDayNight = displayDayNight;
            loggedSun = next.night;
            log.info("car day/night: light sensor " + (level == UNKNOWN ? "-" : String.valueOf(level))
                    + ", BYD display " + (displayDayNight == Integer.MIN_VALUE ? "-" : String.valueOf(displayDayNight))
                    + " (sys_day_or_night), sun " + (next.night == YES ? "down" : next.night == NO ? "up" : "-")
                    + " (GPS)");
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static BydDataCollector collector() {
        try {
            return BydDataCollector.getInstance();
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static BydVehicleData data(BydDataCollector collector) {
        if (collector == null) return null;
        try {
            return collector.getData();
        } catch (Throwable unavailable) {
            return null;
        }
    }

    static int parseColor(String s) {
        if (s == null) return 0;
        String h = s.trim();
        if (h.startsWith("#")) h = h.substring(1);
        try {
            if (h.length() == 6) return 0xFF000000 | Integer.parseInt(h, 16);
            if (h.length() == 8) return (int) Long.parseLong(h, 16);
        } catch (NumberFormatException bad) {
            return 0;
        }
        return 0;
    }

    private static boolean known(int v) {
        return v != UNKNOWN;
    }

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static float round(double v, float steps) {
        return Math.round(v * steps) / steps;
    }

    private static void fill(int[] a) {
        for (int i = 0; i < a.length; i++) a[i] = UNKNOWN;
    }

    /** The bundled or downloaded car-model manifest, re-read only when a file changes. */
    static final class ModelManifest {
        private static final String BUNDLED = com.overdrive.app.util.ScratchRoot.path("web/shared/models/manifest.json");
        private static final String REMOTE = com.overdrive.app.util.ScratchRoot.path("overdrive/models/manifest.json");
        private static long bundledStamp = Long.MIN_VALUE;
        private static long remoteStamp = Long.MIN_VALUE;
        private static JSONObject bundled;
        private static JSONObject remote;

        static synchronized JSONObject find(String modelId) {
            if (modelId == null || modelId.isEmpty()) return null;
            java.io.File b = new java.io.File(BUNDLED);
            java.io.File r = new java.io.File(REMOTE);
            long bs = b.lastModified() ^ (b.length() << 20);
            long rs = r.lastModified() ^ (r.length() << 20);
            if (bs != bundledStamp) {
                bundledStamp = bs;
                bundled = read(b);
            }
            if (rs != remoteStamp) {
                remoteStamp = rs;
                remote = read(r);
            }
            JSONObject best = bundled == null ? remote : remote == null ? bundled
                    : remote.optInt("version", 0) > bundled.optInt("version", 0) ? remote : bundled;
            JSONArray models = best != null ? best.optJSONArray("models") : null;
            if (models == null) return null;
            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m != null && modelId.equals(m.optString("id"))) return m;
            }
            return null;
        }

        private static JSONObject read(java.io.File f) {
            if (!f.isFile() || f.length() > 4L * 1024 * 1024) return null;
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[(int) f.length()];
                int n = 0;
                while (n < buf.length) {
                    int k = in.read(buf, n, buf.length - n);
                    if (k < 0) break;
                    n += k;
                }
                JSONObject o = new JSONObject(new String(buf, 0, n, "UTF-8"));
                return o.optJSONArray("models") != null ? o : null;
            } catch (Throwable unreadable) {
                return null;
            }
        }
    }
}
