package com.overdrive.app.remoteaccess;

import android.car.Car;
import android.car.VehiclePropertyIds;
import android.car.hardware.CarPropertyValue;
import android.car.hardware.property.CarPropertyManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.CarSvcTelemetry;
import com.overdrive.app.byd.dilink5.DiLink5AdapterDynamics;
import com.overdrive.app.monitor.DiLink5IgnitionEvidence;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate;
import com.overdrive.app.byd.cloud.BydCloudConfig;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import org.json.JSONObject;

/** Read-only Sealion 7 preconditioning evidence. No SDK permission wrapper or held telemetry. */
public final class Sealion7Preheat {
    public static final String SETTING = "preheatPhoneUnlock";
    public static final String CLOUD_SETTING = "preheatCloudUnlock";
    static final int VEHICLE_STATE = 0x21405069;
    static final int POWER = 0x2140500f, READY = 0x21405065, EV_READY = 0x21405091;
    static final int BRAKE = 0x21403a05;
    static final int ANTI_THEFT = 0x21405052;

    static final long DRIVER_TAKEOVER = -2L;
    static final long INDEPENDENT_OFF = -3L;

    private Sealion7Preheat() {}

    public static boolean selected() {
        if (!DiLink5Platform.isSelected()) return false;
        JSONObject vehicle = UnifiedConfigManager.getVehicle();
        return vehicle != null && "user".equals(vehicle.optString("modelSource"))
                && DiLink5AssistOffGate.modelConfirmedForProfile(true,
                        vehicle.optString("modelId"), vehicle.optString("modelSource"));
    }

    interface Properties {
        int integer(int id);
        String motionBlock();
        default long blocked(String reason) { return -1L; }
        long lastChange();
    }

    // A positive value identifies the OEM remote session; zero is the ordinary vehicle state.
    static long session(Properties p, int confirmedPower) {
        return session(p, confirmedPower, true);
    }

    static long session(Properties p, int confirmedPower, boolean forActuation) {
        int state = p.integer(VEHICLE_STATE);
        if (state == 0) return 0L;
        if (state != 1 && confirmedPower == 0) return INDEPENDENT_OFF;
        long start = p.lastChange();
        if (state == 2 && start > 0) return DRIVER_TAKEOVER;
        if (state != 1 || start <= 0) return p.blocked("OEM origin unavailable");
        int power = p.integer(POWER), ready = p.integer(READY), evReady = p.integer(EV_READY);
        // Climate alone can leave READY low. Both coherent ignition tuples still require the OEM remote session.
        boolean coherent = (power == 1 && ready == 0 && evReady == 0)
                || (power == 3 && ready == 1 && evReady == 1);
        if (!coherent) return p.blocked("incoherent READY");
        if (p.integer(BRAKE) != 0 || p.lastChange() > start) return p.blocked("brake since remote start");
        if (forActuation) {
            String motion = p.motionBlock();
            if (motion != null) return p.blocked(motion);
        }
        if (p.integer(VEHICLE_STATE) != 1 || p.lastChange() != start) return p.blocked("OEM origin changed");
        return start;
    }

    /** A locally started powered visit requires a known ordinary or driver-takeover state. */
    public static boolean permitsPoweredOrigin(long session) {
        return session == 0L || session == DRIVER_TAKEOVER;
    }

    /** Independent OFF evidence can recover only the ordinary OFF path when origin is unavailable. */
    public static boolean ordinaryOffSession(long session) {
        return session == 0L || session == INDEPENDENT_OFF;
    }

    public static boolean phoneEligible(int power, long session, boolean nativeProof, String motionBlock, boolean unlockOn) {
        return ordinaryOffSession(session) ? power == 0
                : (power == 0 || power == 1) && session > 0 && nativeProof && motionBlock == null && unlockOn;
    }

    public static boolean permitsCandidate(long visit, long session, boolean arrival) {
        if (visit != 0) return visit > 0 && permitsPoweredOrigin(session);
        return ordinaryOffSession(session) || session > 0 && arrival;
    }

    public static long readSession(JSONObject settings, int confirmedPower) {
        return readSession(settings, confirmedPower, true);
    }

    /** Collector startup can precede the app producer that supplies closure and lock readbacks. */
    public static boolean collectorWanted(JSONObject settings) {
        return settings.optBoolean("unlockEnabled") && readSession(settings, -1, false) > 0;
    }

    private static long readSession(JSONObject settings, int confirmedPower, boolean forActuation) {
        if (!settings.optBoolean(SETTING) || !selected()) return 0L;
        long began = SystemClock.elapsedRealtime();
        Reader reader = null;
        try {
            reader = new Reader(CarSvcTelemetry.readFreshDump(), SystemClock.elapsedRealtimeNanos());
            long session = session(reader, confirmedPower, forActuation);
            if (forActuation && session > 0) {
                BydDataCollector collector = BydDataCollector.getInstance();
                if (collector.readDoorLockState() != BydDataCollector.DOOR_STATE_LOCK)
                    return report(-1L, "lock unconfirmed", true);
                if (!closed(collector.readAllDoorOpenStates()))
                    return report(-1L, "closures unconfirmed", true);
                String takeover = takeoverReason(session, collector.lastUnlockObservedElapsedMs(),
                        collector.lastCabinOpenElapsedMs(), collector.driverBeltReminderActive());
                if (takeover != null) return report(-1L, takeover, true);
                if (!collector.hasEntryHistorySinceRemoteStart(session))
                    return report(-1L, "entry history unavailable at remote start", true);
            }
            if (!selected() || !reader.stillCurrent() || !BluetoothProximityDecisionGuard.fresh(began,
                    SystemClock.elapsedRealtime(), DiLink5DaemonPowerReader.MAX_SAMPLE_AGE_MS))
                return report(-1L, "snapshot expired", forActuation);
            if (forActuation && session > 0) {
                String motion = reader.motionBlock();
                if (motion != null) return report(-1L, motion, forActuation);
            }
            return report(session, session == DRIVER_TAKEOVER ? "OEM driver takeover" : reader.reason, forActuation);
        } catch (RuntimeException | LinkageError unavailable) {
            return report(-1L, reader == null || reader.reason == null ? "vehicle read unavailable" : reader.reason, forActuation);
        } finally {
            if (reader != null && reader.state != -1 && Reader.lastLoggedVehicleState.getAndSet(reader.state) != reader.state)
                CameraDaemon.log("Proximity: preconditioning OEM vehicle state=" + reader.state);
        }
    }

    private static String lastCollectorReason, lastActuationReason;
    private static synchronized long report(long result, String reason, boolean forActuation) {
        String previous = forActuation ? lastActuationReason : lastCollectorReason;
        if (!java.util.Objects.equals(previous, reason))
            CameraDaemon.log("Proximity: preconditioning " + (forActuation ? "arrival " : "collector ")
                    + (reason == null ? "evidence available" : reason));
        if (forActuation) lastActuationReason = reason;
        else lastCollectorReason = reason;
        return result;
    }

    /** Retain explicit movement vetoes and require an independent, live adapter sample. */
    public static String movementBlockReason(String sharedReason) {
        return movementBlockReason(sharedReason, DiLink5AdapterDynamics.current(SystemClock.elapsedRealtime()),
                SystemClock.elapsedRealtime());
    }

    static String movementBlockReason(String sharedReason, DiLink5AdapterDynamics.Sample sample, long now) {
        if (sharedReason != null && !"gear_unknown".equals(sharedReason) && !"speed_unknown".equals(sharedReason))
            return sharedReason;
        if (!DiLink5AdapterDynamics.isFresh(sample, now)) return "adapter dynamics unavailable";
        if (sample.gear != DiLink5AdapterDynamics.GEAR_P) return "not_park";
        if (sample.speedKmh != 0.0) return "moving";
        if (sample.brakePercent != 0) return "adapter brake pressed or unavailable";
        return null;
    }

    static String takeoverReason(long sessionNanos, long lastUnlockMs, long lastCabinOpenMs,
                                 boolean driverReminderActive) {
        long startMs = sessionNanos / 1_000_000L;
        if (lastUnlockMs > 0 && lastUnlockMs >= startMs) return "unlock observed since remote start";
        if (lastCabinOpenMs > 0 && lastCabinOpenMs >= startMs) return "cabin door opened since remote start";
        if (driverReminderActive) return "driver belt reminder active";
        return null;
    }

    static boolean closed(int[] doors) {
        if (doors == null || doors.length < 6) return false;
        for (int i = 0; i < 6; i++) if (doors[i] != 0) return false;
        return true;
    }

    public static boolean localAuthorized() {
        try {
            return hasDoorGrants(CameraDaemon.getAppContext())
                    && BydDataCollector.isDiLink5LocalLockWriteVerified() && unarmedNow();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** PackageManager checks the installed application, independent of any SDK Context wrapper. */
    public static boolean hasDoorGrants(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            return hasDoorGrants(permission -> pm.checkPermission(permission, "com.overdrive.app")
                    == PackageManager.PERMISSION_GRANTED);
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    static boolean hasDoorGrants(java.util.function.Predicate<String> granted) {
        return granted.test("android.permission.BYDAUTO_DOOR_LOCK_COMMON")
                && granted.test("android.permission.BYDAUTO_DOOR_LOCK_GET")
                && granted.test("android.permission.BYDAUTO_DOOR_LOCK_SET");
    }

    static boolean sameVin(String local, String target) {
        return local != null && local.matches("[A-HJ-NPR-Z0-9]{17}") && !local.chars().allMatch(c -> c == local.charAt(0))
                && local.equals(target);
    }

    /** Check the configured account before routing and its actual VIN again before each network post. */
    public static String cloudBlockReason(String targetVin) {
        try {
            JSONObject saved = UnifiedConfigManager.loadConfig().optJSONObject(RemoteAccessSettings.SECTION);
            BydCloudConfig account = BydCloudConfig.fromUnifiedConfig();
            return cloudBlockReason(saved, account.isVerified(), account.vin, targetVin,
                    Sealion7Preheat::physicalVin);
        } catch (RuntimeException | LinkageError unavailable) {
            return "Physical vehicle identity unavailable";
        }
    }

    static String cloudBlockReason(JSONObject saved, boolean verified, String accountVin, String targetVin,
                                   java.util.function.Supplier<String> physicalVin) {
        if (saved == null || !Boolean.TRUE.equals(saved.opt(CLOUD_SETTING)))
            return "Cloud unlock during preconditioning has not been enabled";
        if (!RemoteAccessSettings.cloudFallback(saved)
                || !RemoteAccessSettings.confirmWithVehicle(RemoteAccessSettings.effective(saved)))
            return "Cloud fallback and vehicle confirmation are required";
        if (!verified) return "Cloud account is not configured for this vehicle";
        String local = physicalVin.get();
        if (!sameVin(local, accountVin) || targetVin != null && !local.equals(targetVin))
            return "Cloud account vehicle does not match this car";
        return null;
    }

    private static Car vinCar;
    private static synchronized String physicalVin() {
        if (vinCar == null || !vinCar.isConnected()) vinCar = Car.createCar(CameraDaemon.getAppContext());
        CarPropertyManager manager = (CarPropertyManager) vinCar.getCarManager(Car.PROPERTY_SERVICE);
        CarPropertyValue<String> vin = manager.getProperty(String.class, VehiclePropertyIds.INFO_VIN, 0);
        return vin != null && vin.getPropertyId() == VehiclePropertyIds.INFO_VIN && vin.getAreaId() == 0
                && vin.getStatus() == CarPropertyValue.STATUS_AVAILABLE ? vin.getValue() : null;
    }

    private static boolean unarmedNow() {
        Reader reader = new Reader(CarSvcTelemetry.readFreshDump(), SystemClock.elapsedRealtimeNanos());
        return reader.integer(ANTI_THEFT) == 0 && reader.stillCurrent();
    }

    /** On-change enum timestamps identify transitions. The dump source time bounds observation age. */
    static class Reader implements Properties {
        private static final java.util.concurrent.atomic.AtomicInteger lastLoggedVehicleState =
                new java.util.concurrent.atomic.AtomicInteger(Integer.MIN_VALUE);
        private final CarSvcTelemetry.CachedDump dump;
        private final long nowNanos;
        private long timestamp;
        int state = -1;
        String reason;

        Reader(CarSvcTelemetry.CachedDump dump, long nowNanos) {
            if (dump == null || !BluetoothProximityDecisionGuard.fresh(dump.getObservedAtElapsedMs(),
                    nowNanos / 1_000_000L, CarSvcTelemetry.DUMP_TTL_MS)
                    || DiLink5IgnitionEvidence.dumpFailed(dump.getText()))
                throw new IllegalStateException("Vehicle snapshot unavailable");
            this.dump = dump;
            this.nowNanos = nowNanos;
        }

        public int integer(int id) {
            DiLink5IgnitionEvidence.Event event = DiLink5IgnitionEvidence.singleGlobalEnum(dump.getText(), id, nowNanos);
            if (event == null) {
                // Older firmware can omit this property. Only confirmed OFF can use the ordinary path.
                if (id == VEHICLE_STATE && !dump.getText().contains("lastEvent:Property:0x21405069")) return -1;
                reason = "unavailable vehicle property 0x" + Integer.toHexString(id);
                throw new IllegalStateException(reason);
            }
            timestamp = event.timestamp;
            if (id == VEHICLE_STATE) state = event.value;
            return event.value;
        }

        boolean stillCurrent() {
            CarSvcTelemetry.CachedDump latest = CarSvcTelemetry.cachedDump();
            return latest != null && latest.getText() == dump.getText()
                    && latest.getObservedAtElapsedMs() == dump.getObservedAtElapsedMs();
        }

        public String motionBlock() { return movementBlockReason(null); }
        public long lastChange() { return timestamp; }
        public long blocked(String reason) { this.reason = reason; return -1L; }
    }
}
