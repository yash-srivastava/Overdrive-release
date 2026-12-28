package com.overdrive.app.rails.widgets;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.rails.VehicleCommand;
import com.overdrive.rails.VehicleSnapshot;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;

/**
 * Debug builds only: a scripted car for the launcher's rails on an emulator, switched on by the scratch file
 * {@code lv2_debug_car} holding a scene name ({@code park}, {@code charging} or {@code drive}; optionally
 * followed by {@code offline} to make the feed stop). lv2-drive2: the words {@code phev} (a plug-in hybrid: fuel, its
 * electric and fuel ranges, EV and HEV in turn while driving) and {@code rhd} (a right-hand-drive car) may follow, and
 * lv2-units: {@code fahrenheit} (a car whose climate shows °F), lv2-daynight: {@code day} (the sun up; it is down otherwise)
 * and {@code light1} … {@code light5} (the light sensor's level, bright to dark), lv2-rotate: {@code norotate} (a car with
 * no route for the Rotate screen key), {@code rotatefail} (its setter refuses) and {@code rotatestuck} (the screen stays
 * put); otherwise a turn turns the emulator's display. lv2-seatvent: {@code novent} is a car without ventilated seats
 * (no ventilation level, and the command not supported); seatcaps: {@code noheat} likewise for seat heating, and both
 * tell the launcher the seats lack it (VehicleSnapshot.seatHeatFitted); seat-levels: {@code heat3} and {@code vent3} are
 * a car whose seats' heating or ventilation has a third level (VehicleSnapshot.seatHeatTop, seatVentTop 3; two
 * otherwise, and the seat route refuses a level above them, as core's does). lv2-seatmem: {@code nomemory} is a car without seat memory,
 * {@code seatoff} one that is off for a recall, {@code seatmoving} one whose seat is moving; a recall within 2 s of the
 * last is "just sent". lv2-power: {@code bus} is a DiLink 3/4 battery-electric car: its power reaches the snapshot as the
 * engine device's bus power through core's own reading of it (the collector's 5 s poll), not as the scene's figure.
 * lv2-ambientaccent: {@code ambient1} … {@code ambient31} lights the car's ambient light in that colour of BYD's 31,
 * {@code ambientoff} switches it off (its colours stay known), {@code ambient7of7} is a 7-colour DiLink 5 car's colour 7
 * of its named seven, and {@code ambientunknown} a trim whose palette isn't known; without one, the real collector's.
 * climate-vents: the car has electric front vents (the driver's in Free, the passenger's sweeping), set and pointed by
 * the climate page's vent_mode and vent_direction within core's reach for its drive side; {@code noairvents} is a car
 * without them. rear-ac: {@code rearac} is a car with a rear A/C (the M6: four fan levels, {@code rearac7} seven), which
 * takes about five seconds to carry a command out; {@code rearstuck}: it takes them and nothing changes.
 * lights: the head unit's light switches (Auto at first); the rear fog lamp goes on only with the dipped beam lit, as on
 * most cars. {@code lightring} is a car whose lights a ring on the stalk switches, {@code lightsmute} one that says
 * nothing of them.
 * It feeds the snapshot the mocks' values, moves while driving,
 * and carries out commands against its own state after a car-like delay, so read-back confirms them; while driving
 * it refuses what the real driving gates refuse. Delete the file to give the real collector back.
 */
public final class DebugCar implements DebugCarHooks {
    private static final long CHECK_MS = 1_500L;
    private static final long ACTUATE_MS = 900L;
    /** rear-ac: what the M6 takes (#2174). */
    private static final long REAR_MS = 5_000L;

    private volatile long checkedAt;
    private volatile String scene;

    /** lv2-drive2: a scene set in-process (the drive harness), used instead of the scratch file while set. */
    private static volatile String forced;

    /** lv2-drive2: debug harnesses only: runs the debug car on [scene] in this process, or stops it ([scene] null). */
    public static void force(@Nullable String scene) {
        forced = scene;
    }
    private final long t0 = SystemClock.uptimeMillis();

    // the car's own state, changed by commands (command thread) and read by the feed
    private volatile boolean climateOn = true;
    private volatile boolean auto = true;
    // climate-parity: whole degrees, as a car's dial reports them
    private volatile float driverC = 22f;
    private volatile float passengerC = 22f;
    // climate-parity: BYD's MAX as the owner describes it: LO and the top fan level while on; a change of either ends it
    private volatile boolean maxCool;
    private volatile int fan = 3;
    private volatile int seatHeatDriver = 2;
    private volatile int seatHeatPassenger = 0;
    // ventilation, which BYD seats can't run with the heating: one on turns the other off
    private volatile int seatVentDriver = 0;
    private volatile int seatVentPassenger = 1;
    private volatile boolean steering = true;
    private volatile boolean defrostFront;
    private volatile boolean defrostRear;
    private volatile boolean recirc;
    private volatile boolean locked = true;
    private volatile boolean boot;
    private volatile int windowPct;
    private volatile int chargeTarget = 90;
    private volatile boolean sentry = true;
    private volatile boolean batteryWarm;
    // car controls (contract 8): what the Home's control tiles change through the catalog's entities
    private volatile String driveMode = "normal";
    private volatile String regen = "standard";
    private volatile String powertrain = "ev";
    private volatile Boolean mirrors; // null: as the scene has them (folded while parked)
    private volatile boolean hazard;
    private volatile boolean drl = true;
    // lights: the headlight switch and the rear fog lamp's
    private volatile int headlights = VehicleSnapshot.HEADLIGHTS_AUTO;
    private volatile boolean rearFog;
    private volatile boolean ambientOn = true;
    private volatile boolean sunroofOpen;
    private volatile boolean sunshadeOpen;
    // climate-vents: each side's vent mode and each vent's direction (degrees right, up), as the car reads them back
    private final java.util.concurrent.atomic.AtomicIntegerArray ventMode = new java.util.concurrent.atomic.AtomicIntegerArray(
            new int[] {VehicleSnapshot.AIR_VENT_FREE, VehicleSnapshot.AIR_VENT_SWING});
    private final java.util.concurrent.atomic.AtomicIntegerArray ventH =
            new java.util.concurrent.atomic.AtomicIntegerArray(new int[] {-8, -14, 6, 2}); // inside each reach, either side
    private final java.util.concurrent.atomic.AtomicIntegerArray ventV =
            new java.util.concurrent.atomic.AtomicIntegerArray(new int[] {-4, 0, -10, -6});

    // rear-ac
    private volatile boolean rearOn;
    private volatile int rearFan = 2;
    private volatile boolean rearLock;

    // the latest event's wall time, kept so the 20 Hz feed allocates no calendar
    private volatile long sentryAtMs;

    @Override
    public boolean active() {
        String f = forced; // lv2-drive2
        if (f != null) {
            scene = f;
            if (sentryAtMs == 0L) sentryAtMs = todayAt(18, 42);
            return true;
        }
        long now = SystemClock.uptimeMillis();
        if (now - checkedAt > CHECK_MS) {
            checkedAt = now;
            scene = readScene();
            sentryAtMs = todayAt(18, 42);
        }
        return scene != null;
    }

    @Nullable
    private static String readScene() {
        try {
            File f = new File(com.overdrive.app.util.ScratchRoot.path("lv2_debug_car"));
            if (!f.isFile()) return null;
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? "park" : s;
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean is(String s) {
        String sc = scene;
        return sc != null && sc.startsWith(s);
    }

    private boolean driving() {
        return is("drive");
    }

    /** lights: the dipped beam is lit: switched on, or by Auto, which finds it dark while driving. */
    private boolean dipped() {
        return headlights == VehicleSnapshot.HEADLIGHTS_DIPPED
                || (headlights == VehicleSnapshot.HEADLIGHTS_AUTO && driving());
    }

    /** lights: a switch of the Lights panel ("lights:<name>", its value the body). */
    private JSONObject lights(String name, String value) {
        android.util.Log.i("DebugCar", "light " + name + " " + value);
        boolean on = "1".equals(value);
        switch (name) {
            case "headlights": {
                int position = Integer.parseInt(value);
                if (position == VehicleSnapshot.HEADLIGHTS_OFF && driving()) return reply(false, "blocked_driving", "Not while driving");
                later(() -> { headlights = position; if (!dipped()) rearFog = false; });
                return reply(true, "success", "Headlights");
            }
            case "rear_fog": later(() -> rearFog = on && dipped()); return reply(true, "success", "Rear fog lamp");
            case "daytime": later(() -> drl = on); return reply(true, "success", "Daytime lights");
            default: return reply(false, "not_supported", "Not on the debug car");
        }
    }

    /** lv2-units: the scene's car shows temperatures in Fahrenheit ("park fahrenheit"). */
    private boolean fahrenheit() {
        return has("fahrenheit");
    }

    /** lv2-units: a setpoint as the car's dial reads it, in its own unit. */
    private int dial(float c) {
        return fahrenheit() ? Math.round(c * 9f / 5f + 32f) : Math.round(c);
    }

    /** lv2-daynight: the level a "light1" … "light5" word gives the car's light sensor, else unknown. */
    private int lightLevel() {
        String sc = scene;
        if (sc == null) return VehicleSnapshot.UNKNOWN;
        for (String w : sc.split("\\s+")) {
            if (w.length() == 6 && w.startsWith("light") && w.charAt(5) >= '1' && w.charAt(5) <= '5') return w.charAt(5) - '0';
        }
        return VehicleSnapshot.UNKNOWN;
    }

    /** lv2-drive2: a modifier word after the scene ("drive phev rhd"). */
    /** seat-levels: the seats' top heating ([heat]) or ventilation level on this scene: 3 with heat3 / vent3, else 2. */
    private int seatTop(boolean heat) {
        return has(heat ? "heat3" : "vent3") ? 3 : 2;
    }

    private boolean has(String word) {
        String sc = scene;
        if (sc == null) return false;
        for (String w : sc.split("\\s+")) if (w.equals(word)) return true;
        return false;
    }

    // ── snapshot ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void sample(VehicleSnapshot o, long now) {
        double t = (now - t0) / 1000.0;
        boolean drive = driving();
        boolean charging = is("charging");
        o.gear = drive ? VehicleSnapshot.GEAR_D : VehicleSnapshot.GEAR_P;
        o.ready = drive ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.acc = VehicleSnapshot.YES;
        o.powerLevel = drive ? VehicleSnapshot.POWER_OK : VehicleSnapshot.POWER_ON;
        o.speedKmh = drive ? (float) (Math.round((86 + 6 * Math.sin(t / 3.0)) * 10) / 10.0) : 0f;
        // lv2-power: a "bus" car's power is core's own, worked out from vehicleData() below
        if (!has("bus")) o.packPowerKw = drive ? (float) (Math.round((22 + 18 * Math.sin(t / 1.7)) * 10) / 10.0) : charging ? -142f : 0.4f;
        o.socPct = charging ? Math.min(90f, 61f + (float) ((now - t0) / 60_000.0)) : 78f;
        o.rangeKm = charging ? 326 : 412;
        o.elecRangeKm = o.rangeKm;
        o.fuelRangeKm = VehicleSnapshot.UNKNOWN;
        o.fuelPct = Float.NaN;
        // lv2-drive2: a plug-in hybrid's battery is smaller and its fuel carries most of the range
        boolean phev = has("phev");
        o.energyMode = VehicleSnapshot.UNKNOWN;
        if (phev) {
            o.elecRangeKm = charging ? 71 : 96;
            o.fuelRangeKm = 538;
            o.fuelPct = 64f;
            o.rangeKm = o.elecRangeKm + o.fuelRangeKm;
            if (drive) o.energyMode = ((int) (t / 20)) % 2 == 0 ? VehicleSnapshot.ENERGY_MODE_EV : VehicleSnapshot.ENERGY_MODE_HEV;
        }
        o.chargeState = charging ? VehicleSnapshot.CHARGE_CHARGING : VehicleSnapshot.CHARGE_UNPLUGGED;
        o.chargeKw = charging ? (float) (Math.round((142 + 4 * Math.sin(t / 9.0)) * 10) / 10.0) : Float.NaN;
        o.chargeTargetPct = chargeTarget;
        o.chargeEtaMin = charging ? 23 : VehicleSnapshot.UNKNOWN;
        o.chargeDc = charging ? VehicleSnapshot.YES : VehicleSnapshot.UNKNOWN;
        o.cellMinV = 3.34f; o.cellMaxV = 3.36f; o.packTempC = charging ? 31f : 24f; o.sohPct = 97f; o.aux12V = 13.2f;
        o.locked = locked ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.lockScope = VehicleSnapshot.LOCK_SCOPE_VEHICLE;
        o.doorsKnown = 31; o.doorsOpen = 0;
        for (int i = 0; i < 4; i++) {
            o.windowPct[i] = windowPct;
            o.tyreKpa[i] = i < 2 ? 240 : 242;
            o.tyreTempC[i] = i % 2 == 0 ? 21 : 22;
            o.tyreState[i] = VehicleSnapshot.TYRE_OK;
        }
        o.sunroofPct = 0;
        o.bootOpen = boot ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.chargePortOpen = charging ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        Boolean m = mirrors;
        o.mirrorsFolded = (m != null ? m : !drive) ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.tyreLowKpa = 234; o.tyreHighKpa = 310;
        o.climateOn = climateOn ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.climateAuto = auto ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.driverTempC = driverC; o.passengerTempC = passengerC;
        o.sync = VehicleSnapshot.NO;
        o.fanLevel = climateOn ? fan : 0;
        o.acCompressor = VehicleSnapshot.UNKNOWN; o.ventOnly = VehicleSnapshot.UNKNOWN;
        o.recirc = recirc ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.airDirection = 2;
        o.seatHeat[0] = seatHeatDriver; o.seatHeat[1] = seatHeatPassenger;
        o.seatVent[0] = seatVentDriver; o.seatVent[1] = seatVentPassenger;
        if (has("novent")) { o.seatVent[0] = VehicleSnapshot.UNKNOWN; o.seatVent[1] = VehicleSnapshot.UNKNOWN; }
        // seatcaps: what the seats have, as core would tell it ("noheat", "novent": the car says the seats lack it)
        if (has("noheat")) { o.seatHeat[0] = VehicleSnapshot.UNKNOWN; o.seatHeat[1] = VehicleSnapshot.UNKNOWN; }
        for (int i = 0; i < 2; i++) {
            o.seatHeatFitted[i] = has("noheat") ? VehicleSnapshot.NO : VehicleSnapshot.YES;
            o.seatVentFitted[i] = has("novent") ? VehicleSnapshot.NO : VehicleSnapshot.YES;
            o.seatHeatTop[i] = seatTop(true); // seat-levels
            o.seatVentTop[i] = seatTop(false);
        }
        o.steeringHeat = steering ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.defrostFront = defrostFront ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.defrostRear = defrostRear ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.maxCool = maxCool ? VehicleSnapshot.YES : VehicleSnapshot.NO; // climate-parity
        airVents(o); // climate-vents
        rearAc(o); // rear-ac
        o.cabinTempC = 22.8f; o.outsideTempC = 8f; o.pm25In = 6; o.pm25Out = 14;
        o.accActive = drive ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.accSetKmh = drive ? 90 : VehicleSnapshot.UNKNOWN;
        o.laneAssist = drive ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.laneWarn = 0;
        o.speedLimitKmh = drive ? 90 : VehicleSnapshot.UNKNOWN;
        o.bsdLeft = drive && ((int) (t / 6)) % 3 == 0 ? 1 : 0;
        o.bsdRight = 0;
        o.lampsKnown = 0xFF;
        o.lamps = (dipped() ? VehicleSnapshot.LAMP_LOW_BEAM : 0) | (hazard ? VehicleSnapshot.LAMP_HAZARD : 0)
                | (drl ? VehicleSnapshot.LAMP_DRL : 0) | (rearFog ? VehicleSnapshot.LAMP_REAR_FOG : 0);
        boolean mute = has("lightsmute"); // lights
        o.headlights = mute ? VehicleSnapshot.UNKNOWN : headlights;
        o.rearFog = mute ? VehicleSnapshot.UNKNOWN : yes(rearFog);
        o.daytimeLights = mute ? VehicleSnapshot.UNKNOWN : yes(drl);
        o.lightsOnScreen = mute ? VehicleSnapshot.UNKNOWN : yes(!has("lightring"));
        o.sunroofPct = sunroofOpen ? 100 : 0;
        // lv2-drive2: the brakes while the speed falls
        o.brake = drive ? (Math.cos(t / 3.0) < -0.4 ? VehicleSnapshot.YES : VehicleSnapshot.NO) : VehicleSnapshot.NO;
        o.sentryArmed = sentry && !drive ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.sentryEventsToday = 3;
        o.sentryLastEventKind = VehicleSnapshot.EVENT_PERSON;
        o.sentryLastEventAtMs = sentryAtMs;
        o.sentryLastEventLabel = "person";
        // lv2-daynight: the sun is down unless the scene says "day"; the light sensor's level from "light1" (bright) to
        // "light5" (dark), unknown without one (as a car without the sensor)
        o.night = has("day") ? VehicleSnapshot.NO : VehicleSnapshot.YES;
        o.lightLevel = lightLevel();
        o.modelId = "seal"; o.modelName = "Seal"; o.paintArgb = 0xFFD8E6EC; o.phev = VehicleSnapshot.NO;
        o.rightHandDrive = VehicleSnapshot.NO;
        // lv2-drive2: the modifiers
        if (phev) o.phev = VehicleSnapshot.YES; // (the bundled Seal stays the model: nothing to download)
        if (has("rhd")) o.rightHandDrive = VehicleSnapshot.YES;
        ambient(o); // lv2-ambientaccent
        o.recording = VehicleSnapshot.NO;
        o.thermalLevel = VehicleSnapshot.THERMAL_NORMAL;
        o.socTempC = 52f;
    }

    /** climate-vents: core's reach of each vent, {left, right, down, up} in vent order, left- and right-hand drive. */
    private static final int[][] VENT_REACH = {reach(false), reach(true)};

    private static int[] reach(boolean rhd) {
        int[] r = new int[16];
        for (int vent = 0; vent < 4; vent++) {
            System.arraycopy(com.overdrive.app.byd.AcVentControl.angleRange(vent, rhd), 0, r, vent * 4, 4);
        }
        return r;
    }

    /** climate-vents: the vents as core would send them ("noairvents": a car without), the reach for the drive side. */
    private void airVents(VehicleSnapshot o) {
        boolean has = !has("noairvents");
        int[] reach = VENT_REACH[has("rhd") ? 1 : 0];
        o.airVents = has ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        for (int s = 0; s < 2; s++) o.airVentMode[s] = has ? ventMode.get(s) : VehicleSnapshot.UNKNOWN;
        for (int vent = 0; vent < 4; vent++) {
            o.airVentH[vent] = has ? ventH.get(vent) : VehicleSnapshot.UNKNOWN;
            o.airVentV[vent] = has ? ventV.get(vent) : VehicleSnapshot.UNKNOWN;
        }
        for (int i = 0; i < 16; i++) o.airVentRange[i] = has ? reach[i] : VehicleSnapshot.UNKNOWN;
    }

    /** rear-ac: the car has a rear A/C ("rearac", "rearac7"). */
    private boolean hasRear() {
        return has("rearac") || has("rearac7");
    }

    /** rear-ac: the rear A/C as core would send it. */
    private void rearAc(VehicleSnapshot o) {
        boolean has = hasRear();
        o.rearAc = has ? VehicleSnapshot.YES : VehicleSnapshot.NO;
        o.rearFanTop = !has ? VehicleSnapshot.UNKNOWN : has("rearac7") ? 7 : 4;
        o.rearAcOn = has ? yes(rearOn) : VehicleSnapshot.UNKNOWN;
        o.rearFanLevel = has ? (rearOn ? rearFan : 0) : VehicleSnapshot.UNKNOWN;
        o.rearAcLocked = has ? yes(rearLock) : VehicleSnapshot.UNKNOWN;
    }

    /** lv2-ambientaccent: the scene's ambient light ("ambient12", "ambientoff", "ambient3of7", "ambientunknown"). */
    private void ambient(VehicleSnapshot o) {
        String sc = scene;
        if (sc == null) return;
        for (String w : sc.split("\\s+")) {
            if (!w.startsWith("ambient")) continue;
            String v = w.substring(7);
            if (v.equals("unknown")) {
                o.ambientPalette = null;
                o.ambientArgb = 0;
                return;
            }
            boolean seven = v.endsWith("of7");
            int[] palette = seven ? com.overdrive.app.byd.light.AmbientPalette.carPalette(7, true, null)
                    : com.overdrive.app.byd.light.AmbientPalette.AMBIENT_ARGB;
            int index = -1;
            try {
                index = v.equals("off") ? 0 : Integer.parseInt(seven ? v.substring(0, v.length() - 3) : v);
            } catch (NumberFormatException notOne) {
                continue;
            }
            o.ambientPalette = palette;
            o.ambientArgb = com.overdrive.app.byd.light.AmbientPalette.shownArgb(index > 0, index, index > 0 ? 1 : 0,
                    palette);
            return;
        }
    }

    // lv2-power: the "bus" car's collector readings, made again at the collector's 5 s poll (feed thread only)
    private static final long POLL_MS = 5_000L;
    private BydVehicleData busData;
    private long busAt;

    @Override
    public BydVehicleData vehicleData(BydVehicleData vd, long now) {
        if (!has("bus")) return vd;
        if (busData == null || now - busAt >= POLL_MS || now < busAt) {
            busAt = now;
            double t = (now - t0) / 1000.0;
            double kw = driving() ? Math.round((22 + 18 * Math.sin(t / 1.7)) * 10) / 10.0 : 0.4;
            // no pack reading (DiLink 3/4), and the engine device's reading stamped now, as the poll stamps it
            busData = new BydVehicleData.Builder().enginePowerKw(kw).build();
        }
        return busData;
    }

    // ── commands ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public JSONObject execute(String path, String body) {
        JSONObject req;
        try {
            req = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Throwable t) {
            req = new JSONObject();
        }
        String action = req.optString("action", "");
        boolean drive = driving();
        // the driving gates the real router keeps
        if (drive && (path.endsWith("/unlock") || (path.endsWith("/trunk") && "open".equals(action))
                || (path.endsWith("/window") && "vent".equals(action)))) {
            return reply(false, "blocked_driving", "Not while driving");
        }
        if (path.endsWith("/lock")) { later(() -> locked = true); return reply(true, "success", "Locked"); }
        if (path.endsWith("/unlock")) { later(() -> locked = false); return reply(true, "success", "Unlocked"); }
        if (path.endsWith("/trunk")) { boolean open = "open".equals(action); later(() -> boot = open); return reply(true, "success", "Boot"); }
        if (path.endsWith("/window")) {
            boolean vent = "vent".equals(action);
            // car controls: all windows open (command 1) as well as vent and close
            boolean open = req.optInt("command", 0) == 1;
            if (drive && open) return reply(false, "blocked_driving", "Not while driving");
            later(() -> windowPct = vent ? 10 : open ? 100 : 0);
            return reply(true, "success", "Windows");
        }
        // car controls: the catalog's entities, as the Home's control tiles run them ("catalog:<entity>")
        if (path.startsWith("lights:")) return lights(path.substring("lights:".length()), body); // lights
        if (path.startsWith("catalog:") && !path.equals("catalog:infotainment_rotation")) {
            return catalog(path.substring("catalog:".length()), req.optString("payload", ""), drive);
        }
        if (path.endsWith("/media") && "ambient_power".equals(req.optString("target"))) {
            boolean on = req.optInt("value", 0) > 0;
            later(() -> ambientOn = on);
            return reply(true, "success", "Ambient light");
        }
        if (path.endsWith("/start-charging")) {
            return is("charging") ? reply(false, "failed", "Already charging") : reply(true, "success", "Charging requested");
        }
        if (path.endsWith("/charging-schedule")) return reply(true, "success", "Smart charging");
        if (path.endsWith("/surveillance/enable") || path.endsWith("/surveillance/disable")) {
            boolean on = path.endsWith("/enable");
            later(() -> sentry = on);
            return reply(true, "success", "Sentry");
        }
        if (path.endsWith("/flash") || path.endsWith("/find-car")) return reply(true, "success", "Flashed");
        if (path.endsWith("/seat")) {
            int pos = req.optInt("position", 1);
            int level = req.optInt("level", 0);
            boolean heat = "heating".equals(action);
            // lv2-seatmem: the Seat memory key, the Vehicle screen's memory tiles' request
            if ("position".equals(action) || "save".equals(action)) {
                return seatMemory("save".equals(action), pos, drive);
            }
            if (!heat && !"ventilation".equals(action)) return reply(false, "not_supported", "Not on the debug car");
            if (!heat && has("novent")) return reply(false, "not_supported", "No ventilated seats");
            if (heat && has("noheat")) return reply(false, "not_supported", "No heated seats"); // seatcaps
            // seat-levels: core's route refuses a level above the seat's top
            if (level < 0 || level > seatTop(heat)) return reply(false, "failed", "Seat level must be 0-" + seatTop(heat));
            // what the car was asked, for the emulator check of seats and sides
            android.util.Log.i("DebugCar", "seat " + action + " position=" + pos + " level=" + level);
            later(() -> {
                if (heat) {
                    if (pos == 1) seatHeatDriver = level; else seatHeatPassenger = level;
                    if (level > 0) { if (pos == 1) seatVentDriver = 0; else seatVentPassenger = 0; }
                } else {
                    if (pos == 1) seatVentDriver = level; else seatVentPassenger = level;
                    if (level > 0) { if (pos == 1) seatHeatDriver = 0; else seatHeatPassenger = 0; }
                }
            });
            return reply(true, "success", "Seat");
        }
        if (path.endsWith("/climate")) {
            switch (action) {
                // climate-parity: "resume" is the car's last settings (nothing but the power changes)
                case "power_on": case "resume": later(() -> climateOn = true); break;
                case "power_off": later(() -> { climateOn = false; maxCool = false; }); break;
                case "set_temp": { float tc = (float) req.optDouble("temp", 22); int z = req.optInt("zone", 0);
                    later(() -> { maxCool = false; if (z != 2) driverC = tc; if (z != 1) passengerC = tc; }); break; }
                case "step_temp": {
                    if (!climateOn) return reply(false, "failed", "Climate is off");
                    int d = req.optInt("delta", 0); int z = req.optInt("zone", 0);
                    // lv2-units: a notch is a degree of the dial's unit; a Fahrenheit car's runs 64..91
                    boolean f = fahrenheit();
                    float next = f ? Math.max(17.8f, Math.min(32.8f, (z == 2 ? passengerC : driverC) + d * 5f / 9f))
                            : Math.max(17f, Math.min(33f, (z == 2 ? passengerC : driverC) + d));
                    later(() -> { maxCool = false; if (z != 2) driverC = next; if (z != 1) passengerC = next; });
                    JSONObject r = reply(true, "success", "Temperature");
                    try { r.put("setpoint", dial(next)); } catch (Throwable ignored) { }
                    return r;
                }
                case "set_fan": { int f = req.optInt("fan", 3); later(() -> { maxCool = false; fan = f; }); break; }
                case "step_fan": {
                    if (!climateOn) return reply(false, "failed", "Climate is off");
                    int next = Math.max(1, Math.min(7, fan + req.optInt("delta", 0)));
                    later(() -> { maxCool = false; fan = next; });
                    JSONObject r = reply(true, "success", "Fan");
                    try { r.put("fanLevel", next); } catch (Throwable ignored) { }
                    return r;
                }
                case "auto_on": case "auto_off": { boolean on = action.endsWith("on"); later(() -> auto = on); break; }
                case "recirculate_on": case "recirculate_off": { boolean on = action.endsWith("on"); later(() -> recirc = on); break; }
                case "defrost_front_on": case "defrost_front_off": { boolean on = action.endsWith("on"); later(() -> defrostFront = on); break; }
                case "defrost_rear_on": case "defrost_rear_off": { boolean on = action.endsWith("on"); later(() -> defrostRear = on); break; }
                case "steering_heat_on": case "steering_heat_off": { boolean on = action.endsWith("on"); later(() -> steering = on); break; }
                case "max_cool_on": case "max_cool_off": {
                    boolean on = action.endsWith("on");
                    if (on && !climateOn) return reply(false, "failed", "Climate is off");
                    // climate-parity: on goes to LO and the top fan level; off leaves them where they are
                    later(() -> {
                        maxCool = on;
                        if (on) {
                            float lo = fahrenheit() ? 18f : 17f; // 64 °F on a Fahrenheit dial, 17 (LO) on a Celsius one
                            driverC = lo;
                            passengerC = lo;
                            fan = 7;
                        }
                    });
                    break;
                }
                case "purify_on": case "purify_off":
                case "fan_only_on": case "fan_only_off": case "sync_on": case "sync_off": case "set_airflow":
                    break;
                // climate-vents: as the climate page's: a side's mode, and a vent clamped to its reach (the reply says
                // what was sent)
                case "vent_mode": {
                    if (has("noairvents")) return reply(false, "failed", "No electric vents"); // as core's refusal
                    String side = req.optString("side", "");
                    int seat = "driver".equals(side) ? 0 : "passenger".equals(side) ? 1 : -1;
                    int mode = ventModeCode(req.optString("mode", ""));
                    if (seat < 0 || mode < 0) return reply(false, "failed", "side or mode");
                    android.util.Log.i("DebugCar", "vent mode " + side + " " + req.optString("mode", ""));
                    later(() -> ventMode.set(seat, mode));
                    break;
                }
                case "vent_direction": {
                    if (has("noairvents")) return reply(false, "failed", "No electric vents");
                    int vent = com.overdrive.app.byd.AcVentControl.ventIndex(req.optString("vent", ""));
                    if (vent < 0 || !req.has("h") || !req.has("v")) return reply(false, "failed", "vent, h and v");
                    int[] reach = com.overdrive.app.byd.AcVentControl.angleRange(vent, has("rhd"));
                    int h = Math.max(reach[0], Math.min(reach[1], req.optInt("h", 0)));
                    int v = Math.max(reach[2], Math.min(reach[3], req.optInt("v", 0)));
                    android.util.Log.i("DebugCar", "vent " + req.optString("vent", "") + " h=" + h + " v=" + v);
                    later(() -> {
                        ventH.set(vent, h);
                        ventV.set(vent, v);
                    });
                    JSONObject r = reply(true, "success", "Vent");
                    try {
                        r.put("h", h);
                        r.put("v", v);
                    } catch (Throwable ignored) {
                        // plain ints
                    }
                    return r;
                }
                // rear-ac
                case "rear_power_on": case "rear_power_off": case "set_rear_fan": case "rear_lock_on": case "rear_lock_off": {
                    if (!hasRear()) return reply(false, "not_supported", "No rear A/C");
                    int level = req.optInt("fan", 0);
                    if ("set_rear_fan".equals(action) && (level < 1 || level > (has("rearac7") ? 7 : 4))) {
                        return reply(false, "failed", "level");
                    }
                    android.util.Log.i("DebugCar", action + " " + level);
                    if (!has("rearstuck")) later(REAR_MS, () -> {
                        if ("set_rear_fan".equals(action)) rearFan = level;
                        else if (action.startsWith("rear_lock")) rearLock = action.endsWith("_on");
                        else rearOn = action.endsWith("_on");
                    });
                    break;
                }
                default:
                    return reply(false, "not_supported", "Unknown action");
            }
            return reply(true, "success", "Climate");
        }
        // lv2-rotate: the bar's Rotate screen key, after the catalog chose the orientation from the screen ({"rotation":
        // 1 horizontal, 2 vertical}): the emulator's display turns a moment later as a rotating screen's does (display 0
        // upright at 1080x1920), so core's read-back sees it. "norotate" after the scene: a car with no route for it;
        // "rotatefail": the setter refuses; "rotatestuck": the car takes it and the screen stays where it is.
        if (path.equals("catalog:infotainment_rotation")) {
            if (has("norotate")) return reply(false, "not_supported", "This screen doesn't turn");
            if (has("rotatefail")) return reply(false, "failed", "The setter refused it");
            int rotation = req.optInt("rotation", 0);
            android.util.Log.i("DebugCar", "rotate screen to " + (rotation == 2 ? "vertical" : "horizontal"));
            if (!has("rotatestuck")) later(() -> turnDisplay(rotation == 2));
            return reply(true, "success", "Screen");
        }
        return reply(false, "not_supported", "Not on the debug car");
    }

    /**
     * Car controls: a catalog entity's command against the scene ({@code payload} as the automation sends it), with the
     * driving gates the router keeps (the mirrors don't fold while driving).
     */
    private JSONObject catalog(String entity, String payload, boolean drive) {
        android.util.Log.i("DebugCar", "control " + entity + " " + payload);
        boolean on = "on".equals(payload) || "open".equals(payload);
        int level = "max".equals(payload) ? 3 : "high".equals(payload) ? 2 : "low".equals(payload) ? 1 : 0;
        // seat-levels: the catalog takes "max" only on a seat with a third level
        if (level == 3 && entity.startsWith("seat_") && level > seatTop(entity.startsWith("seat_heat_"))) {
            return reply(false, "failed", "No third level");
        }
        switch (entity) {
            case "drive_mode": later(() -> driveMode = payload); return reply(true, "success", "Drive mode");
            case "regen_level": later(() -> regen = payload); return reply(true, "success", "Regen");
            case "powertrain_mode":
                if (!has("phev")) return reply(false, "not_supported", "Not a hybrid");
                later(() -> powertrain = payload);
                return reply(true, "success", "EV/HEV");
            case "mirror_fold":
                if (drive && on) return reply(false, "blocked_driving", "Not while driving");
                later(() -> mirrors = on);
                return reply(true, "success", "Mirrors");
            case "hazard": later(() -> hazard = on); return reply(true, "success", "Hazard");
            case "drl": later(() -> drl = on); return reply(true, "success", "DRL");
            case "sunroof": later(() -> sunroofOpen = on); return reply(true, "success", "Sunroof");
            case "sunshade": later(() -> sunshadeOpen = on); return reply(true, "success", "Sunshade");
            case "seat_heat_driver": later(() -> { seatHeatDriver = level; if (level > 0) seatVentDriver = 0; }); return reply(true, "success", "Seat");
            case "seat_heat_passenger": later(() -> { seatHeatPassenger = level; if (level > 0) seatVentPassenger = 0; }); return reply(true, "success", "Seat");
            case "seat_vent_driver":
                if (has("novent")) return reply(false, "not_supported", "No ventilated seats");
                later(() -> { seatVentDriver = level; if (level > 0) seatHeatDriver = 0; });
                return reply(true, "success", "Seat");
            case "seat_vent_passenger":
                if (has("novent")) return reply(false, "not_supported", "No ventilated seats");
                later(() -> { seatVentPassenger = level; if (level > 0) seatHeatPassenger = 0; });
                return reply(true, "success", "Seat");
            case "charge_cap_percent": {
                int pct;
                try { pct = Integer.parseInt(payload); } catch (NumberFormatException e) { return reply(false, "failed", "Bad percent"); }
                later(() -> chargeTarget = pct);
                return reply(true, "success", "Charge limit");
            }
            case "headlight_mode": case "child_lock": case "steering_mode": case "wireless_charging":
                return reply(true, "success", entity);
            default:
                return reply(false, "not_supported", "Not on the debug car");
        }
    }

    /** Car controls: what the scene's car has ("novent", "noheat", a hybrid's own). */
    @Override
    public boolean controlSupported(String id) {
        if (id.startsWith("seat_vent_")) return !has("novent");
        if (id.startsWith("seat_heat_")) return !has("noheat");
        if ("powertrain_mode".equals(id)) return has("phev");
        return true;
    }

    /**
     * Car values: the scene's readings of core's own keys (the doors and windows, the belts and seats, the modes, the
     * radar and road, Sentry's last, the phone): closed and buckled while parked, the modes as the control tiles set them.
     */
    @Override
    public void values(String[] keys, java.util.Map<String, Object> out, long now) {
        double t = (now - t0) / 1000.0;
        boolean drive = driving();
        boolean phev = has("phev");
        for (String k : keys) {
            Object v;
            switch (k) {
                case "aux_12v_state": case "key_battery": v = "normal"; break;
                case "powertrain_mode": v = phev ? (drive && ((int) (t / 20)) % 2 == 1 ? "hev" : powertrain) : null; break;
                case "soc_target": v = phev ? 30.0 : null; break;
                // the pedals rest while parked
                case "accel_pct": v = drive ? (double) Math.round(24 + 30 * Math.max(0, Math.cos(t / 3.0))) : 0.0; break;
                case "brake_pct": v = drive ? (Math.cos(t / 3.0) < -0.4 ? (double) Math.round(-40 * Math.cos(t / 3.0)) : 0.0) : 0.0; break;
                case "motor_front_rpm": case "motor_rear_rpm": v = drive ? Math.round((86 + 6 * Math.sin(t / 3.0)) * 9.2) * 10.0 : 0.0; break;
                case "drive_mode": v = driveMode; break;
                case "regen_level": v = regen; break;
                case "steering_angle": v = drive ? (double) Math.round(12 * Math.sin(t / 5.0)) : 0.0; break;
                case "hard_brake": case "hard_accel": v = 0.0; break;
                case "seatbelt_driver": case "occupant_driver": v = true; break;
                case "seatbelt_passenger": case "occupant_passenger": v = drive; break;
                case "door_any": case "boot": v = boot; break;
                case "door_driver": case "door_passenger": case "door_rear_left": case "door_rear_right":
                case "bonnet": case "fuel_cap": v = false; break;
                case "windows_open": case "window_fl_open": case "window_fr_open": case "window_rl_open":
                case "window_rr_open": v = windowPct > 0; break;
                case "sunroof_open": v = sunroofOpen; break;
                case "sunshade_open": v = sunshadeOpen; break;
                case "sunshade_pct": v = sunshadeOpen ? 100.0 : 0.0; break;
                case "auto_lights": case "auto_wipers": v = true; break;
                case "ambient_light": v = ambientOn; break;
                case "wipers": v = false; break;
                case "tyre_pressure_warning": case "tyre_leak_warning": v = "normal"; break;
                case "blind_spot": case "blind_spot_left": v = drive && ((int) (t / 6)) % 3 == 0; break;
                case "blind_spot_right": case "rear_cross_left": case "rear_cross_right":
                case "door_warning_left": case "door_warning_right": v = false; break;
                case "radar_nearest": v = drive ? null : 85.0; break;
                case "speed_limit_warning": v = true; break;
                case "child_presence": v = "on"; break;
                case "hazard_ahead": v = drive; break;
                case "hazard_type": v = drive ? (((int) (t / 30)) % 2 == 0 ? 0.0 : 1.0) : null; break;
                case "hazard_m": v = drive ? (double) Math.round(340 - (t % 30) * 11) : null; break;
                case "hazard_sev": v = drive ? 2.0 : null; break;
                case "hazard_count": v = drive ? 1.0 : null; break;
                case "altitude_m": v = (double) Math.round(214 + 18 * Math.sin(t / 40.0)); break;
                case "grade_pct": v = drive ? Math.round(30 * Math.cos(t / 40.0)) / 10.0 : 0.0; break;
                case "slope": v = drive ? (double) Math.round(1.7 * Math.cos(t / 40.0)) : 0.0; break;
                case "sentry_threat": v = "notice"; break;
                case "sentry_object": v = "person"; break;
                case "unlock_source": v = "none"; break;
                case "easy_entry": v = "idle"; break;
                case "phone_nearby": case "key_nearby": v = "near"; break;
                case "wifi_network": v = "Garage"; break;
                case "bt_device": v = "Phone"; break;
                case "call_state": v = "idle"; break;
                case "rain_chance": v = 20.0; break;
                case "location_zone": v = drive ? null : "Home"; break;
                default: continue;
            }
            out.put(k, v);
        }
    }

    // lv2-seatmem: when the debug car last sent a recall, for the Sealion 7's one recall at a time
    private volatile long recallAt;

    /**
     * lv2-seatmem: a seat-memory recall or save as the real seat path answers it: "not_supported" on a car without seat
     * memory, "blocked_driving" for a recall while driving, one held back (the car off, the seat moving, a recall
     * within 2 s of the last) with its "reason", else sent.
     */
    private JSONObject seatMemory(boolean save, int pos, boolean drive) {
        android.util.Log.i("DebugCar", "seat memory " + (save ? "save" : "recall") + " position=" + pos);
        if (has("nomemory")) return reply(false, "not_supported", "This car has no seat memory");
        if (!save && drive) return reply(false, "blocked_driving", "Not while driving");
        long now = SystemClock.uptimeMillis();
        String hold = !save && has("seatoff") ? "seat_memory_car_off"
                : has("seatmoving") ? "seat_memory_moving"
                : !save && recallAt > 0L && now - recallAt < 2_000L ? "seat_memory_just_sent"
                : null;
        if (hold != null) {
            JSONObject r = reply(false, "failed", "Not sent");
            try { r.put("reason", hold); } catch (Throwable ignored) { }
            return r;
        }
        if (!save) recallAt = now;
        return reply(true, "success", save ? "Saved" : "Sent");
    }

    /** lv2-rotate: display 0 upright (1080x1920) or back to the emulator's own landscape size. */
    private static void turnDisplay(boolean upright) {
        try {
            Process p = new ProcessBuilder("wm", "size", upright ? "1080x1920" : "reset").redirectErrorStream(true).start();
            p.waitFor();
        } catch (Throwable t) {
            android.util.Log.w("DebugCar", "the display didn't turn: " + t);
        }
    }

    /** Carries the change out a moment later, as a car's actuators do. */
    private static void later(Runnable r) {
        later(ACTUATE_MS, r);
    }

    private static void later(long ms, Runnable r) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
                return;
            }
            r.run();
        }, "DebugCarActuator");
        t.setDaemon(true);
        t.start();
    }

    private static JSONObject reply(boolean ok, String outcome, String message) {
        JSONObject r = new JSONObject();
        try {
            r.put("success", ok);
            r.put("outcome", outcome);
            r.put("message", message);
            if (!ok) r.put("error", message);
        } catch (Throwable ignored) {
            // a plain map
        }
        return r;
    }

    @Override
    public int readback(VehicleCommand c, @Nullable JSONObject reply) {
        switch (c.type) {
            case VehicleCommand.LOCK: return yes(locked);
            case VehicleCommand.UNLOCK: return yes(!locked);
            case VehicleCommand.TRUNK_OPEN: return yes(boot);
            case VehicleCommand.TRUNK_CLOSE: return yes(!boot);
            case VehicleCommand.WINDOWS_CLOSE: return yes(windowPct == 0);
            case VehicleCommand.WINDOWS_VENT: return yes(windowPct > 0);
            case VehicleCommand.CLIMATE_ON: return yes(climateOn);
            case VehicleCommand.CLIMATE_OFF: return yes(!climateOn);
            case VehicleCommand.CLIMATE_SET_TEMP: return yes(Math.abs((c.intArg == 2 ? passengerC : driverC) - c.floatArg) < 0.6f);
            case VehicleCommand.CLIMATE_SET_FAN: return yes(fan == c.intArg);
            case VehicleCommand.CLIMATE_STEP_FAN: return reply != null && reply.has("fanLevel") ? yes(fan == reply.optInt("fanLevel")) : VehicleSnapshot.UNKNOWN;
            case VehicleCommand.CLIMATE_STEP_TEMP: return reply != null && reply.has("setpoint")
                    ? yes(dial(c.intArg == 2 ? passengerC : driverC) == reply.optInt("setpoint")) : VehicleSnapshot.UNKNOWN;
            case VehicleCommand.CLIMATE_SET_AUTO: return yes(auto == (c.intArg == 1));
            case VehicleCommand.CLIMATE_SET_RECIRC: return yes(recirc == (c.intArg == 1));
            case VehicleCommand.CLIMATE_SET_DEFROST: return yes((c.intArg == 0 ? defrostFront : defrostRear) == (c.intArg2 == 1));
            case VehicleCommand.CLIMATE_SET_STEERING_HEAT: return yes(steering == (c.intArg == 1));
            case VehicleCommand.CLIMATE_SET_MAX_COOL: return yes(maxCool == (c.intArg == 1)); // climate-parity
            case VehicleCommand.SEAT_SET_HEAT: return yes((c.intArg == 0 ? seatHeatDriver : seatHeatPassenger) == c.intArg2);
            case VehicleCommand.SEAT_SET_VENT: return yes((c.intArg == 0 ? seatVentDriver : seatVentPassenger) == c.intArg2);
            // climate-vents
            case VehicleCommand.CLIMATE_SET_AIR_VENT_MODE: return yes(ventMode.get(c.intArg == 1 ? 1 : 0) == c.intArg2);
            case VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION: {
                if (reply == null || !reply.has("h") || !reply.has("v") || c.intArg < 0 || c.intArg > 3) {
                    return VehicleSnapshot.UNKNOWN;
                }
                return yes(ventH.get(c.intArg) == reply.optInt("h") && ventV.get(c.intArg) == reply.optInt("v"));
            }
            // rear-ac
            case VehicleCommand.CLIMATE_SET_REAR: return yes(rearOn == (c.intArg == 1));
            case VehicleCommand.CLIMATE_SET_REAR_FAN: return yes(rearOn && rearFan == c.intArg);
            case VehicleCommand.CLIMATE_SET_REAR_LOCK: return yes(rearLock == (c.intArg == 1));
            // lights
            case VehicleCommand.HEADLIGHTS: return has("lightsmute") ? VehicleSnapshot.UNKNOWN : yes(headlights == c.intArg);
            case VehicleCommand.REAR_FOG_LAMP: return has("lightsmute") ? VehicleSnapshot.UNKNOWN : yes(rearFog == (c.intArg == 1));
            case VehicleCommand.DAYTIME_LIGHTS: return has("lightsmute") ? VehicleSnapshot.UNKNOWN : yes(drl == (c.intArg == 1));
            default: return VehicleSnapshot.UNKNOWN;
        }
    }

    private static int yes(boolean b) {
        return b ? VehicleSnapshot.YES : VehicleSnapshot.NO;
    }

    /** climate-vents: the snapshot's code for a climate page vent mode, -1 for none. */
    private static int ventModeCode(String mode) {
        switch (mode) {
            case "off": return VehicleSnapshot.AIR_VENT_OFF;
            case "swing": return VehicleSnapshot.AIR_VENT_SWING;
            case "free": return VehicleSnapshot.AIR_VENT_FREE;
            case "focus": return VehicleSnapshot.AIR_VENT_FOCUS;
            case "avoid": return VehicleSnapshot.AIR_VENT_AVOID;
            default: return -1;
        }
    }

    // ── the widgets extension ────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void fill(WidgetsState o, long now) {
        o.reset(WidgetsState.SECTIONS_ALL);
        boolean drive = driving();
        boolean charging = is("charging");
        // trip: the one driving now, else the last one (today 18:05)
        o.tripLive = drive ? WidgetsState.YES : WidgetsState.NO;
        o.tripStartMs = drive ? now - 22 * 60_000L : todayAt(17, 13);
        o.tripEndMs = drive ? 0L : todayAt(18, 5);
        o.tripKm = drive ? 21.4f : 46.2f;
        o.tripMinutes = drive ? 22 : 52;
        o.tripKwh = drive ? 3.1f : 6.8f;
        o.tripWhPerKm = drive ? 142 : 148;
        o.tripUsualWhPerKm = 160;
        o.tripEngine = WidgetsState.NO;
        o.tripAvgKmh = drive ? 58f : 53.3f;
        o.tripTopKmh = drive ? 96 : 104;
        o.tripCost = 2.14f;
        o.tripCurrency = "€";
        o.tripScore = drive ? WidgetsState.UNKNOWN : 86;
        o.tripSocStart = 84; o.tripSocEnd = 78;
        float[] v = {17, 15, 14, 16, 19, 13, 12, 14, 15, 13, 12, 13, 15, 14, 12, 11, 13, 14};
        o.tripSparkKind = WidgetsState.SPARK_SPEED;
        System.arraycopy(v, 0, o.tripSpark, 0, v.length);
        o.tripSparkCount = drive ? 0 : v.length;
        // charging session
        o.chargeActive = charging ? WidgetsState.YES : WidgetsState.NO;
        o.chargePlugged = charging ? WidgetsState.YES : WidgetsState.NO;
        o.chargeTargetPct = chargeTarget;
        o.chargeTargetSupported = WidgetsState.YES;
        // the pre-heat toggle alone, as the mock's charging screen (off until asked for)
        o.batteryHeating = batteryWarm ? WidgetsState.YES : WidgetsState.NO;
        if (charging) {
            o.chargeDc = WidgetsState.YES;
            o.chargeStartMs = todayAt(21, 35);
            o.chargeAddedKwh = 28.4f;
            o.chargePeakKw = 168f;
            o.chargeAddedKm = 186;
            o.chargeCost = 11.08f;
            o.chargeCurrency = "€";
            o.chargePricePerKwh = 0.39f;
            o.chargeMinutesLeft = 23;
            o.chargeBatteryTempC = 31;
            o.chargeSite = "Harbour Supercharge · bay 4";
            float[] curve = {48, 96, 132, 158, 166, 168, 167, 164, 160, 156, 152, 148, 145, 142};
            System.arraycopy(curve, 0, o.chargeCurve, 0, curve.length);
            o.chargeCurveCount = curve.length;
        }
        // departure: tomorrow 07:40, cabin 21°, battery warm; a charge to 90% in time
        o.departScheduled = WidgetsState.YES;
        o.departAtMs = tomorrowAt(7, 40);
        o.departCabinC = 21f;
        o.departBatteryWarm = WidgetsState.YES;
        o.chargeScheduleEnabled = WidgetsState.YES;
        o.chargeStartMin = 1 * 60;
        o.chargeEndMin = 6 * 60 + 30;
        o.chargeToFull = WidgetsState.NO;
        o.calibratedKm = charging ? 309 : 389;
        o.temperatureUnit = fahrenheit() ? WidgetsState.UNIT_F : WidgetsState.UNIT_C; // lv2-units
        String[][] places = {{"Home", "1"}, {"Work", "2"}, {"Harbour Supercharge", "3"}, {"Old Mill Quarter", "0"}};
        for (int i = 0; i < places.length; i++) {
            o.placeName[i] = places[i][0];
            o.placeKind[i] = Integer.parseInt(places[i][1]);
            o.placeQuery[i] = String.format(java.util.Locale.ROOT, "%.5f,%.5f", 51.5 + i * 0.01, -0.12 - i * 0.01);
            o.placeDetail[i] = i == 0 ? "12 min" : i == 1 ? "24 min" : null;
        }
        o.placeCount = places.length;
        o.hereName = drive ? null : "Home";
        String[][] keys = {{"a1", "Pre-heat cabin", "fan"}, {"a2", "Sentry at night", "shield"}, {null, null, null}};
        for (int i = 0; i < 3; i++) {
            o.shortcutId[i] = keys[i][0]; o.shortcutName[i] = keys[i][1]; o.shortcutGlyph[i] = keys[i][2];
            o.shortcutFlags[i] = i == 1 ? WidgetsState.SHORTCUT_OFF : 0;
        }
        String[] seats = {"Driver", "Valet", "Long trip"};
        for (int i = 0; i < seats.length; i++) { o.seatId[i] = String.valueOf(i + 1); o.seatName[i] = seats[i]; }
        o.seatCount = seats.length;
        o.seatsBlocked = drive ? WidgetsState.YES : WidgetsState.NO;
        o.seatsBlockReason = drive ? "Seats can't move while driving" : null;
    }

    /**
     * lv2-widgetkeys: the readings core's feed gives a car like the scene's. Driving: the pedals as the speed rises and
     * falls (the brake while it falls, as the snapshot's brakes), both motors turning with the wheels, a gentle hill and a
     * speed breaker coming closer, then the next hazard. Parked: no live sample, so no pedals; the motors at rest; no
     * terrain once parked a while; no hazard feed.
     */
    @Override
    public void signals(WidgetsState out, int interest, long now) {
        double t = (now - t0) / 1000.0;
        boolean drive = driving();
        java.util.HashMap<String, Object> m = new java.util.HashMap<>();
        if (drive) {
            double kmh = 86 + 6 * Math.sin(t / 3.0);
            boolean braking = Math.cos(t / 3.0) < -0.4;
            // the speed's slope: rising in the first half of each swing
            boolean rising = Math.cos(t / 3.0) > 0;
            m.put("accel_pct", braking ? 0.0 : rising ? (double) Math.round(24 + 30 * Math.cos(t / 3.0)) : 9.0);
            m.put("brake_pct", braking ? (double) Math.round(-40 * Math.cos(t / 3.0)) : 0.0);
            double rpm = Math.round(kmh * 92 / 10.0) * 10.0;
            m.put("motor_front_rpm", rpm);
            m.put("motor_rear_rpm", rpm);
            // up the hill while the altitude climbs
            m.put("altitude_m", (double) Math.round(214 + 18 * Math.sin(t / 40.0)));
            m.put("grade_pct", Math.round(30 * Math.cos(t / 40.0)) / 10.0);
            // a speed breaker, then a pothole, each closing in from 340 m over half a minute
            int lap = (int) (t / 30) % 2;
            m.put("hazard_ahead", true);
            m.put("hazard_type", lap == 0 ? 0.0 : 1.0);
            m.put("hazard_m", (double) Math.round(340 - (t % 30) * 11));
            m.put("hazard_sev", lap == 0 ? 2.0 : 3.0);
            m.put("hazard_count", 1.0);
        } else {
            m.put("motor_front_rpm", 0.0);
            m.put("motor_rear_rpm", 0.0);
        }
        out.putSignals(m, interest);
    }

    @Override
    public void act(int action, int arg, @Nullable String text) {
        try {
            Thread.sleep(ACTUATE_MS);
        } catch (InterruptedException ignored) {
            return;
        }
        switch (action) {
            case WidgetsContract.ACTION_CHARGE_TARGET: chargeTarget = arg; break;
            case WidgetsContract.ACTION_SENTRY: sentry = arg == 1; break;
            case WidgetsContract.ACTION_BATTERY_WARM: batteryWarm = arg == 1; break;
            default: break;
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static long todayAt(int h, int m) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, h);
        c.set(Calendar.MINUTE, m);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static long tomorrowAt(int h, int m) {
        return todayAt(h, m) + 24L * 3600_000L;
    }
}
