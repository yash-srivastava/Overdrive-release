package com.overdrive.app.rails.host;

import android.os.Looper;
import android.os.SystemClock;

import com.overdrive.app.rails.models.ModelsExtension;
import com.overdrive.rails.TrafficFrame;
import com.overdrive.rails.VehicleCommand;
import com.overdrive.rails.VehicleSnapshot;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Random;

/**
 * Debug builds only: the real rails (RailsHost, the broker registration, the caller checks, the "models" extension)
 * over a scripted car and radar, so the launcher's drive scenes can be checked on an emulator through the real
 * RailsClient path. Run it as the shell user instead of the camera daemon (never both: they would take turns being
 * core):
 *
 * <pre>
 * CLASSPATH=$(pm path com.overdrive.app | sed s/package://) OVERDRIVE_SCRATCH=/data/local/tmp/lv2rails \
 *     app_process /system/bin com.overdrive.app.rails.host.DriveSceneHarness scene=tour model=seal
 * </pre>
 *
 * Scenes: {@code tour} (a 72 s loop: P, D, ACC, lane changes, a cut-in, a truck alongside, a two-wheeler in the blind
 * spot, a pedestrian, a slot hand-over, objects appearing and vanishing, curves, R), {@code glass} and {@code clear}
 * (still scenes laid out like drive.png and clear-drive.png), {@code park}. Options: {@code model=<manifest id>},
 * {@code paint=RRGGBB}, {@code night=0|1}, {@code noise=0|1}, {@code recording=0|1}, {@code thermal=0..3} (the launcher's
 * fidelity gate), {@code hz=<n>} (the world moves only n times a second: a slow feed). Radar reports follow the rails' conventions: metres right
 * of the centreline, metres ahead of the rear bumper to the object's near face.
 *
 * <p>lv2-drive2: {@code scene=lanes} (a 64 s loop through lane types and counts: three lanes, the right-hand edge
 * solid, a lane change left, the left-hand edge solid with traffic two lanes over, unmarked, no lane data, curves
 * both ways on main beam, braking, and a lane change back right) and {@code scene=lamps} (still, cycling the lamps). Options: {@code rhd=0|1}
 * (a right-hand-drive car), {@code phev=0|1} (a plug-in hybrid, EV and HEV in turn), {@code pm=<in>,<out>} (PM2.5),
 * {@code temp=<outside>,<cabin>}, {@code brake=0|1|auto}, {@code beam=low|high|off|auto}, {@code widgets=1} (the
 * widgets extension with the debug car's range at the owner's driving, the debug car on in this process only).
 */
public final class DriveSceneHarness {
    public static void main(String[] args) throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Script script = new Script();
        for (String a : args) {
            int eq = a.indexOf('=');
            if (eq <= 0) continue;
            String k = a.substring(0, eq), v = a.substring(eq + 1);
            switch (k) {
                case "scene": script.scene = v; break;
                case "model": script.model = v; break;
                case "paint": script.paint = 0xFF000000 | Integer.parseInt(v.replace("#", ""), 16); break;
                case "night": script.night = "1".equals(v) ? VehicleSnapshot.YES : VehicleSnapshot.NO; break;
                case "noise": script.noise = !"0".equals(v); break;
                case "recording": script.recording = "1".equals(v) ? VehicleSnapshot.YES : VehicleSnapshot.NO; break;
                case "thermal": script.thermal = Integer.parseInt(v); break;
                case "hz": script.hz = Float.parseFloat(v); break;
                // lv2-drive2
                case "rhd": script.rhd = "1".equals(v) ? VehicleSnapshot.YES : VehicleSnapshot.NO; break;
                case "phev": script.phev = "1".equals(v); break;
                case "pm": { String[] p = v.split(","); script.pmIn = Integer.parseInt(p[0].trim());
                    script.pmOut = p.length > 1 ? Integer.parseInt(p[1].trim()) : VehicleSnapshot.UNKNOWN; break; }
                case "temp": { String[] p = v.split(","); script.outsideC = Float.parseFloat(p[0].trim());
                    script.cabinC = p.length > 1 ? Float.parseFloat(p[1].trim()) : Float.NaN; break; }
                case "brake": script.brakeMode = v; break;
                case "beam": script.beamMode = v; break;
                case "widgets": widgets = "1".equals(v); break;
                default: break;
            }
        }
        seedManifest();
        RailsHost.startWith(script, new Vehicle(), () -> null, true);
        ModelsExtension.start();
        if (widgets) startWidgets(script); // lv2-drive2
        System.out.println("drive harness up: scene=" + script.scene + " model=" + script.model);
        Looper.loop();
    }

    private static boolean widgets;

    /**
     * lv2-drive2: the widgets extension over the debug car's sections (its range at the owner's driving), the debug
     * car switched on in this process only (no scratch file, so nothing outlives the harness).
     */
    private static void startWidgets(Script script) {
        com.overdrive.app.rails.widgets.DebugCar.force((script.scene.equals("park") ? "park" : "drive") + (script.phev ? " phev" : ""));
        com.overdrive.app.rails.widgets.WidgetsHost.start();
    }

    /** The models extension reads core's manifest from scratch; copy the bundled one there if the daemon never did. */
    private static void seedManifest() {
        File f = new File(com.overdrive.app.util.ScratchRoot.path("web/shared/models/manifest.json"));
        if (f.isFile()) return;
        try (InputStream in = DriveSceneHarness.class.getClassLoader().getResourceAsStream("assets/web/shared/models/manifest.json")) {
            if (in == null) return;
            //noinspection ResultOfMethodCallIgnored
            f.getParentFile().mkdirs();
            try (OutputStream out = new FileOutputStream(f)) {
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            }
        } catch (Throwable t) {
            System.out.println("manifest seed failed: " + t);
        }
    }

    /** One scripted object: lane (0 ours, -1 left, +1 right) or a lateral offset, distance from the ego's centre. */
    private static final class Obj {
        int id;
        int cls;
        float lat;
        float z;
        float length;
        boolean present;
        boolean primary;
    }

    static final class Script implements RailsHost.Source {
        String scene = "tour";
        String model = "seal";
        int paint = 0;
        int night = VehicleSnapshot.YES;
        boolean noise = true;
        int recording = VehicleSnapshot.NO;
        int thermal = VehicleSnapshot.THERMAL_NORMAL;
        /** When above 0, the world only moves this many times a second (a slow or bursty feed). */
        float hz;
        // lv2-drive2: the car's side, a plug-in hybrid, the air, and forced lamps
        int rhd = VehicleSnapshot.NO;
        boolean phev;
        int pmIn = 6, pmOut = 14;
        float outsideC = 24f, cabinC = 21f;
        String brakeMode = "auto";
        String beamMode = "auto";
        private int brake = VehicleSnapshot.NO;
        private int energyMode = VehicleSnapshot.UNKNOWN;
        private int laneLeft = TrafficFrame.LANE_DASHED, laneRight = TrafficFrame.LANE_DASHED;
        private boolean laneData = true;
        private boolean laneAuto = true;

        private final long t0 = SystemClock.uptimeMillis();
        private final Random rnd = new Random(7);
        private final Obj[] objs = new Obj[12];
        private float egoLat; // the ego's lateral place on the road, metres right of lane 0's centre
        private float speedKmh;
        private int gear = VehicleSnapshot.GEAR_P;
        private int lamps;
        private int bsdL, bsdR;
        private float curvature;
        private int limit = VehicleSnapshot.UNKNOWN;
        private int accActive = VehicleSnapshot.NO, accSet = VehicleSnapshot.UNKNOWN, laneAssist = VehicleSnapshot.NO;
        private float powerKw;

        Script() {
            for (int i = 0; i < objs.length; i++) objs[i] = new Obj();
        }

        private static final float LANE = 3.5f;
        private static final float EGO_LEN = 4.8f;

        /** Feed thread, 20 Hz (snapshots) and 15 Hz (traffic): advances the script to now. */
        private void step(long now) {
            double t = (now - t0) / 1000.0;
            if (hz > 0f) t = Math.floor(t * hz) / hz;
            for (Obj o : objs) o.present = false;
            laneAuto = true;
            laneData = true;
            brake = VehicleSnapshot.NO;
            switch (scene) {
                case "glass": still(false); break;
                case "clear": still(true); break;
                case "park": park(); break;
                case "lanes": lanes(t % 64.0); break; // lv2-drive2
                case "lamps": lampCycle(t % 16.0); break; // lv2-drive2
                default: tour(t % 72.0); break;
            }
            // lv2-drive2: forced lamps, and a plug-in hybrid's EV/HEV choice (EV for 20 s, HEV for 20 s)
            if ("1".equals(brakeMode)) brake = VehicleSnapshot.YES; else if ("0".equals(brakeMode)) brake = VehicleSnapshot.NO;
            int beams = VehicleSnapshot.LAMP_LOW_BEAM | VehicleSnapshot.LAMP_HIGH_BEAM;
            if ("low".equals(beamMode)) lamps = (lamps & ~beams) | VehicleSnapshot.LAMP_LOW_BEAM;
            else if ("high".equals(beamMode)) lamps = lamps | beams;
            else if ("off".equals(beamMode)) lamps = lamps & ~beams;
            energyMode = phev && gear != VehicleSnapshot.GEAR_P
                    ? (((int) (t / 20)) % 2 == 0 ? VehicleSnapshot.ENERGY_MODE_EV : VehicleSnapshot.ENERGY_MODE_HEV) : VehicleSnapshot.UNKNOWN;
        }

        /**
         * lv2-drive2: a 64 s loop through the lane cases at 80 km/h. 0-8 three lanes (both our lines dashed, traffic
         * either side); 8-16 the right line solid (the lanes on the right go); 16-22 a lane change left; 22-32 the left
         * line solid with traffic two lanes to the right; 32-38 unmarked (no lines either side); 38-44 no lane data;
         * 44-56 curves right then left on main beam; 56-60 braking to 30 and back; 60-64 a lane change back right.
         */
        private void lanes(double t) {
            gear = VehicleSnapshot.GEAR_D;
            limit = 80; accActive = VehicleSnapshot.NO; accSet = VehicleSnapshot.UNKNOWN; laneAssist = VehicleSnapshot.NO;
            speedKmh = 80f;
            powerKw = 16f;
            lamps = VehicleSnapshot.LAMP_LOW_BEAM;
            boolean blink = ((int) (t * 3)) % 2 == 0;
            bsdL = 0; bsdR = 0;
            curvature = 0f;
            laneAuto = false;
            // lane 0 until the change at 16-22 s, lane -1 after it, back to lane 0 at 60-64 s
            egoLat = -LANE * smooth(ramp(t, 16, 22)) + LANE * smooth(ramp(t, 60, 64));
            laneLeft = TrafficFrame.LANE_DASHED; laneRight = TrafficFrame.LANE_DASHED;
            if (t >= 8 && t < 16) laneRight = TrafficFrame.LANE_SOLID;
            if (t >= 16 && t < 22 && blink) lamps |= VehicleSnapshot.LAMP_TURN_LEFT;
            if (t >= 22 && t < 32) laneLeft = TrafficFrame.LANE_SOLID;
            if (t >= 32 && t < 38) { laneLeft = TrafficFrame.LANE_NONE; laneRight = TrafficFrame.LANE_NONE; }
            if (t >= 38 && t < 44) laneData = false;
            if (t >= 44 && t < 56) {
                curvature = 0.006f * smooth(ramp(t, 44, 47)) - 0.012f * smooth(ramp(t, 49, 53)) + 0.006f * smooth(ramp(t, 54, 56));
                lamps |= VehicleSnapshot.LAMP_HIGH_BEAM;
            }
            if (t >= 56 && t < 60) {
                float slow = smooth(ramp(t, 56, 58)) * (1f - smooth(ramp(t, 59, 60)));
                speedKmh = 80f - 50f * slow;
                brake = t < 58.5 ? VehicleSnapshot.YES : VehicleSnapshot.NO;
                powerKw = t < 58.5 ? -24f : 30f;
            }
            if (t >= 60 && blink) lamps |= VehicleSnapshot.LAMP_TURN_RIGHT;
            // traffic, in road lanes (0 is the one we start in): ahead in lane 0, beside us left and right
            put(0, 301, TrafficFrame.CLASS_CAR, 0f, 26f + 4f * (float) Math.sin(t / 2), false);
            if (t < 8 || (t >= 16 && t < 22)) put(1, 302, TrafficFrame.CLASS_CAR, LANE, 9f + 2f * (float) Math.sin(t / 3), false);
            if (t < 15) put(2, 303, TrafficFrame.CLASS_CAR, -LANE, 15f - 1.2f * (float) (t % 8), false);
            if (t >= 22 && t < 32) {
                // we are in the left lane now: a car two lanes over, a truck in the lane next to us
                put(3, 304, TrafficFrame.CLASS_CAR, LANE, 20f - 1.5f * (float) (t - 22), false);
                put(4, 305, TrafficFrame.CLASS_TRUCK, 0f, 36f, false);
            }
        }

        /** lv2-drive2: still at 40 km/h, the lamps in turn every 2 s: off, low, high, brake, left, right, hazard, reverse. */
        private void lampCycle(double t) {
            gear = t >= 14 ? VehicleSnapshot.GEAR_R : VehicleSnapshot.GEAR_D;
            speedKmh = t >= 14 ? 3f : 40f; powerKw = 8f; curvature = 0f; egoLat = 0f;
            limit = VehicleSnapshot.UNKNOWN; accActive = VehicleSnapshot.NO; accSet = VehicleSnapshot.UNKNOWN; laneAssist = VehicleSnapshot.NO;
            bsdL = 0; bsdR = 0;
            int phase = (int) (t / 2);
            boolean blink = ((int) (t * 3)) % 2 == 0;
            lamps = 0;
            switch (phase) {
                case 1: lamps = VehicleSnapshot.LAMP_LOW_BEAM; break;
                case 2: lamps = VehicleSnapshot.LAMP_LOW_BEAM | VehicleSnapshot.LAMP_HIGH_BEAM; break;
                case 3: lamps = VehicleSnapshot.LAMP_LOW_BEAM; brake = VehicleSnapshot.YES; break;
                case 4: lamps = blink ? VehicleSnapshot.LAMP_TURN_LEFT : 0; break;
                case 5: lamps = blink ? VehicleSnapshot.LAMP_TURN_RIGHT : 0; break;
                case 6: lamps = blink ? VehicleSnapshot.LAMP_HAZARD | VehicleSnapshot.LAMP_TURN_LEFT | VehicleSnapshot.LAMP_TURN_RIGHT : 0; break;
                default: break;
            }
            put(0, 401, TrafficFrame.CLASS_CAR, 0f, 24f, false);
        }

        private void park() {
            gear = VehicleSnapshot.GEAR_P; speedKmh = 0f; powerKw = 0f; lamps = 0; bsdL = 0; bsdR = 0;
            limit = VehicleSnapshot.UNKNOWN; accActive = VehicleSnapshot.NO; accSet = VehicleSnapshot.UNKNOWN; laneAssist = VehicleSnapshot.NO;
            curvature = 0f; egoLat = 0f;
        }

        /** drive.png (glass) or clear-drive.png (clear), held still. */
        private void still(boolean clear) {
            gear = VehicleSnapshot.GEAR_D; speedKmh = 87f; powerKw = 24f; curvature = 0f; egoLat = 0f;
            lamps = VehicleSnapshot.LAMP_LOW_BEAM;
            limit = clear ? 70 : 90;
            accActive = VehicleSnapshot.YES; accSet = clear ? 72 : 90; laneAssist = clear ? VehicleSnapshot.YES : VehicleSnapshot.NO;
            if (!clear) {
                put(0, 11, TrafficFrame.CLASS_CAR, 0.2f, 11f, true);
                put(1, 12, TrafficFrame.CLASS_CAR, LANE * 0.92f, 4.5f, false);
                put(2, 13, TrafficFrame.CLASS_CAR, -LANE * 0.84f, -2.6f, false);
                bsdL = 1; bsdR = 0;
            } else {
                // clear-drive.png's traffic, its rows turned into metres through Clear's camera.
                put(0, 21, TrafficFrame.CLASS_CAR, 0f, 61f, false);
                put(1, 22, TrafficFrame.CLASS_TRUCK, LANE, 38f, false);
                put(2, 23, TrafficFrame.CLASS_CAR, -LANE, 23.7f, false);
                put(3, 24, TrafficFrame.CLASS_CAR, 0f, 11.4f, true);
                put(4, 25, TrafficFrame.CLASS_CAR, LANE * 1.02f, 8.5f, false);
                put(5, 26, TrafficFrame.CLASS_CAR, LANE * 1.05f, 2.0f, false);
                put(6, 27, TrafficFrame.CLASS_CAR, -LANE * 1.02f, 3.4f, false);
                put(7, 28, TrafficFrame.CLASS_CAR, -LANE * 1.2f, -8f, false);
                // The mock's truck behind on the right is mostly below the panel: a long truck sits further back.
                put(8, 29, TrafficFrame.CLASS_TRUCK, LANE * 1.22f, -13f, false);
                bsdL = 0; bsdR = 0;
            }
        }

        private void put(int slot, int id, int cls, float lat, float z, boolean primary) {
            Obj o = objs[slot];
            o.id = id; o.cls = cls; o.lat = lat; o.z = z; o.primary = primary; o.present = true;
            o.length = cls == TrafficFrame.CLASS_TRUCK ? 11f : cls == TrafficFrame.CLASS_TWO_WHEELER ? 2.1f
                    : cls == TrafficFrame.CLASS_PEDESTRIAN ? 0.5f : 4.7f;
        }

        private static float ramp(double t, double a, double b) {
            return (float) Math.max(0, Math.min(1, (t - a) / (b - a)));
        }

        private static float smooth(float x) {
            return x * x * (3 - 2 * x);
        }

        /** The 72 s loop. */
        private void tour(double t) {
            // Gear and speed: P, D at 4 s, up to 90, down to 30 for the town part, a lane change, stop, R, P.
            if (t < 4) { gear = VehicleSnapshot.GEAR_P; speedKmh = 0f; }
            else if (t < 66) { gear = VehicleSnapshot.GEAR_D; }
            else if (t < 69) { gear = VehicleSnapshot.GEAR_D; }
            else if (t < 71) { gear = VehicleSnapshot.GEAR_R; }
            else { gear = VehicleSnapshot.GEAR_P; }
            if (t >= 4 && t < 66) {
                float up = smooth(ramp(t, 5, 16)) * 90f;
                float town = smooth(ramp(t, 36, 40)) * 58f - smooth(ramp(t, 50, 54)) * 58f;
                speedKmh = Math.max(0f, up - town);
            } else if (t >= 66 && t < 69) {
                speedKmh = 90f * (1f - smooth(ramp(t, 66, 69)));
            } else if (t >= 69 && t < 71) {
                speedKmh = 4f * (float) Math.sin(Math.PI * (t - 69) / 2);
            } else speedKmh = 0f;
            powerKw = gear == VehicleSnapshot.GEAR_D ? (t < 16 ? 60f * (1f - ramp(t, 4, 16)) + 12f : 18f + 6f * (float) Math.sin(t)) : 0f;
            if (t >= 66 && t < 69) powerKw = -28f;
            // lv2-drive2: the brakes for the town and the stop
            brake = (t >= 36 && t < 39.5) || (t >= 66 && t < 69.5) ? VehicleSnapshot.YES : VehicleSnapshot.NO;
            // Lamps: low beam once driving; left signal before each lane change and for the blind-spot moment.
            lamps = t >= 4 ? VehicleSnapshot.LAMP_LOW_BEAM : 0;
            if (t >= 17 && t < 24) lamps |= VehicleSnapshot.LAMP_HIGH_BEAM; // lv2-drive2: main beam on the open road
            boolean blink = ((int) (t * 3)) % 2 == 0; // ~1.5 Hz like a cluster
            if (((t >= 27 && t < 31) || (t >= 46.5 && t < 52)) && blink) lamps |= VehicleSnapshot.LAMP_TURN_LEFT;
            if (t >= 56 && t < 60 && blink) lamps |= VehicleSnapshot.LAMP_TURN_RIGHT;
            // Limit sign, cruise, lane assist.
            limit = t < 8 ? VehicleSnapshot.UNKNOWN : t < 36 ? 90 : t < 52 ? 50 : 90;
            accActive = t >= 18 && t < 64 ? VehicleSnapshot.YES : VehicleSnapshot.NO;
            accSet = accActive == VehicleSnapshot.YES ? (t < 38 ? 90 : t < 52 ? 32 : 90) : VehicleSnapshot.UNKNOWN;
            laneAssist = t >= 20 && t < 46 ? VehicleSnapshot.YES : VehicleSnapshot.NO;
            // Curves.
            curvature = 0.0022f * smooth(ramp(t, 22, 26)) * (1f - smooth(ramp(t, 32, 35)))
                    - 0.0016f * smooth(ramp(t, 60, 62)) * (1f - smooth(ramp(t, 64, 66)));
            // Lane change left at 48..53 s (into lane -1), back right at 57..61 s.
            egoLat = -LANE * smooth(ramp(t, 48, 53)) + LANE * smooth(ramp(t, 57, 61));
            bsdL = 0; bsdR = 0;
            if (t < 4 || t >= 69) return;

            // The car ahead in our lane: the cruise target, a gentle gap breathing.
            put(0, 101, TrafficFrame.CLASS_CAR, 0f, 32f + 6f * (float) Math.sin(t / 3), accActive == VehicleSnapshot.YES);
            // A car in the right lane, slowly dropping back.
            if (t < 44) put(1, 102, TrafficFrame.CLASS_CAR, LANE, 18f - 0.4f * (float) (t - 4), false);
            // A truck alongside on the right: catches up from behind, sits beside us, then pulls ahead.
            if (t >= 16 && t < 38) {
                float z = -18f + 1.6f * (float) (t - 16);
                put(2, z < -2f ? 203 : 103, TrafficFrame.CLASS_TRUCK, LANE * 1.02f, z, false);
                if (z > -10f && z < 6f) bsdR = 1;
            }
            // A two-wheeler slips into the left blind spot; a warning while we signal left.
            if (t >= 24 && t < 34) {
                float z = -12f + 1.4f * (float) (t - 24);
                put(3, 104, TrafficFrame.CLASS_TWO_WHEELER, -LANE * 0.95f, z, false);
                if (z > -9f && z < 3f) bsdL = (lamps & VehicleSnapshot.LAMP_TURN_LEFT) != 0 || (t >= 27 && t < 31) ? 2 : 1;
            }
            // Town: a pedestrian on the right kerb, passed at 30 km/h.
            if (t >= 38 && t < 50) put(4, 105, TrafficFrame.CLASS_PEDESTRIAN, LANE * 1.6f, 40f - 3.6f * (float) (t - 38), false);
            // An overtaker on the left, handed from a rear slot to a front one as it passes (a new id).
            if (t >= 40 && t < 47) {
                float z = -14f + 3.2f * (float) (t - 40);
                put(5, z < 0f ? 206 : 106, TrafficFrame.CLASS_CAR, -LANE, z, false);
                if (z > -9f && z < 3f) bsdL = Math.max(bsdL, 1);
            }
            // A cut-in from the right lane ahead of us.
            if (t >= 54 && t < 64) {
                float lat = LANE * (1f - smooth(ramp(t, 57, 60)));
                put(6, 107, TrafficFrame.CLASS_CAR, lat, 14f + 0.3f * (float) (t - 54), t >= 60);
                if (t >= 60) objs[0].present = false;
            }
            // Objects that appear far ahead and vanish, and one that drops out for single reports.
            if (t >= 8 && t < 14) put(7, 108, TrafficFrame.CLASS_CAR, LANE, 70f - 2f * (float) (t - 8), false);
            if (t >= 30 && t < 44 && ((int) (t * 15)) % 9 != 0) put(8, 109, TrafficFrame.CLASS_CAR, -LANE, 48f + (float) Math.sin(t), false);
            // A car behind in our lane (mostly hidden behind the camera).
            if (t >= 10 && t < 30) put(9, 110, TrafficFrame.CLASS_CAR, 0f, -14f, false);
        }

        @Override
        public void sample(VehicleSnapshot o, long now) {
            step(now);
            o.gear = gear;
            o.speedKmh = Math.round(speedKmh * 10) / 10f;
            o.ready = scene.equals("park") ? VehicleSnapshot.YES : VehicleSnapshot.YES;
            o.acc = VehicleSnapshot.YES;
            o.powerLevel = VehicleSnapshot.POWER_OK;
            o.packPowerKw = Math.round(powerKw * 10) / 10f;
            o.socPct = 78f; o.rangeKm = 412; o.elecRangeKm = 412; o.chargeState = VehicleSnapshot.CHARGE_UNPLUGGED;
            // lv2-drive2: a plug-in hybrid's ranges and fuel; the brakes; the air
            if (phev) { o.elecRangeKm = 96; o.fuelRangeKm = 538; o.fuelPct = 64f; o.rangeKm = 96 + 538; }
            else { o.fuelRangeKm = VehicleSnapshot.UNKNOWN; o.fuelPct = Float.NaN; }
            o.energyMode = energyMode;
            o.brake = brake;
            o.outsideTempC = outsideC; o.cabinTempC = cabinC; o.pm25In = pmIn; o.pm25Out = pmOut;
            o.accActive = accActive; o.accSetKmh = accSet; o.laneAssist = laneAssist; o.laneWarn = 0;
            o.speedLimitKmh = limit; o.bsdLeft = bsdL; o.bsdRight = bsdR;
            o.lampsKnown = 0xFF; o.lamps = lamps;
            o.night = night;
            o.modelId = model; o.modelName = model; o.paintArgb = paint; o.phev = phev ? VehicleSnapshot.YES : VehicleSnapshot.NO;
            o.rightHandDrive = rhd; // lv2-drive2
            o.recording = recording; o.thermalLevel = thermal;
            o.locked = gear == VehicleSnapshot.GEAR_P ? VehicleSnapshot.YES : VehicleSnapshot.NO;
            o.lockScope = VehicleSnapshot.LOCK_SCOPE_VEHICLE;
        }

        @Override
        public boolean sampleTraffic(TrafficFrame f, long now) {
            step(now);
            f.clear();
            f.atMs = SystemClock.elapsedRealtime();
            f.egoSpeedKmh = speedKmh;
            for (Obj o : objs) {
                if (!o.present || f.count >= TrafficFrame.MAX_OBJECTS) continue;
                boolean rear = o.z < 0f;
                // Near face, metres ahead of the rear bumper; lateral relative to where the ego sits now.
                float near = rear ? o.z + o.length / 2f : o.z - o.length / 2f;
                float lon = near + EGO_LEN / 2f;
                float lat = o.lat - egoLat;
                if (lon > 150f || lon < -40f) continue;
                if (noise) {
                    lat += (float) rnd.nextGaussian() * 0.08f;
                    lon += (float) rnd.nextGaussian() * (0.06f + 0.004f * Math.abs(lon));
                }
                int i = f.count++;
                f.id[i] = o.id;
                f.cls[i] = o.cls;
                f.lateralM[i] = Math.round(lat * 10f) / 10f;
                f.longitudinalM[i] = Math.round(lon * 10f) / 10f;
                f.headingDeg[i] = Float.NaN;
                f.speedMps[i] = Float.NaN;
                f.side[i] = lat < -1.8f ? TrafficFrame.SIDE_LEFT : lat > 1.8f ? TrafficFrame.SIDE_RIGHT : TrafficFrame.SIDE_CENTER;
                f.flags[i] = (rear ? TrafficFrame.FLAG_REAR : 0) | (o.primary ? TrafficFrame.FLAG_PRIMARY : 0);
            }
            // Our lane's lines, relative to the ego (metres right): they slide across during a lane change.
            float centre = Math.round(egoLat / LANE) * LANE - egoLat;
            f.laneLeftType = Math.round(egoLat / LANE) <= -1 ? TrafficFrame.LANE_SOLID : TrafficFrame.LANE_DASHED;
            f.laneRightType = Math.round(egoLat / LANE) >= 1 ? TrafficFrame.LANE_SOLID : TrafficFrame.LANE_DASHED;
            if (!laneAuto) { f.laneLeftType = laneLeft; f.laneRightType = laneRight; } // lv2-drive2: scripted types
            if (scene.equals("park") || !laneData) {
                f.laneLeftType = TrafficFrame.LANE_UNKNOWN; f.laneRightType = TrafficFrame.LANE_UNKNOWN;
                f.laneLeftOffsetM = Float.NaN; f.laneRightOffsetM = Float.NaN; f.laneCurvature = Float.NaN;
            } else {
                float n = noise ? (float) rnd.nextGaussian() * 0.02f : 0f;
                f.laneLeftOffsetM = Math.round((centre - LANE / 2f + n) * 100f) / 100f;
                f.laneRightOffsetM = Math.round((centre + LANE / 2f + n) * 100f) / 100f;
                f.laneCurvature = Math.round(curvature * 100_000f) / 100_000f;
            }
            f.bsdLeft = bsdL;
            f.bsdRight = bsdR;
            return true;
        }

        @Override public long readSlow(long now, boolean boosted) { return 1_000L; }
        @Override public void setDemand(boolean snapshots, boolean traffic) { System.out.println("demand snapshots=" + snapshots + " traffic=" + traffic); }
        @Override public void refreshSoon() {}
        @Override public void restart() {}
    }

    /** Commands are accepted and never confirmed by a read-back: the drive scenes send none. */
    static final class Vehicle implements RailsCommandRunner.Vehicle {
        @Override public JSONObject execute(RailsCommandRunner.Route r) throws Exception { return new JSONObject("{\"success\":true}"); }
        @Override public int readback(VehicleCommand c) { return VehicleSnapshot.UNKNOWN; }
        @Override public boolean stepUpBlocks(String gate) { return false; }
    }
}
