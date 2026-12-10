package com.overdrive.app.remoteaccess;

import android.car.Car;
import android.car.VehiclePropertyIds;
import android.car.hardware.CarPropertyValue;
import android.car.hardware.property.CarPropertyManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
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
    static final int BRAKE = 0x21403a05, GEAR = 0x21406406, SPEED = 0x21604601;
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
        float speed();
        long lastChange();
    }

    // A positive value identifies the OEM remote session; zero is the ordinary vehicle state.
    static long session(Properties p, int confirmedPower) {
        int state = p.integer(VEHICLE_STATE);
        if (state == 0) return 0L;
        if (state != 1 && confirmedPower == 0) return INDEPENDENT_OFF;
        long start = p.lastChange();
        if (state == 2 && start > 0) return DRIVER_TAKEOVER;
        if (state != 1 || start <= 0) return -1L;
        int power = p.integer(POWER), ready = p.integer(READY), evReady = p.integer(EV_READY);
        // Climate alone can leave READY low. Both coherent ignition tuples still require the OEM remote session.
        boolean coherent = (power == 1 && ready == 0 && evReady == 0)
                || (power == 3 && ready == 1 && evReady == 1);
        if (!coherent || p.integer(BRAKE) != 0 || p.lastChange() > start
                || p.integer(GEAR) != 1
                || p.speed() != 0f || p.integer(VEHICLE_STATE) != 1
                || p.lastChange() != start) return -1L;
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
            reader = Reader.get();
            long session = session(reader, confirmedPower);
            if (forActuation && session > 0) {
                BydDataCollector collector = BydDataCollector.getInstance();
                if (collector.readDoorLockState() != BydDataCollector.DOOR_STATE_LOCK
                        || !closed(collector.readAllDoorOpenStates())
                        || takeoverObserved(session, collector.lastUnlockEdgeElapsedMs(), collector.readDriverOccupancyNow()))
                    return -1L;
            }
            return selected() && BluetoothProximityDecisionGuard.fresh(began, SystemClock.elapsedRealtime(),
                    DiLink5DaemonPowerReader.MAX_SAMPLE_AGE_MS) ? session : -1L;
        } catch (RuntimeException | LinkageError unavailable) {
            // Preserve a fresh independent OFF reading unless the vendor already reported remote start.
            if (forActuation && confirmedPower == 0 && (reader == null || !reader.sawRemoteStart)
                    && BluetoothProximityDecisionGuard.fresh(began, SystemClock.elapsedRealtime(),
                            DiLink5DaemonPowerReader.MAX_SAMPLE_AGE_MS)) return INDEPENDENT_OFF;
            return -1L;
        }
    }

    static boolean takeoverObserved(long sessionNanos, long lastUnlockMs, int occupancy) {
        // A belt/reminder can veto a remote arrival. Its absence does not establish an empty seat.
        return occupancy == 1 || (lastUnlockMs > 0 && lastUnlockMs >= sessionNanos / 1_000_000L);
    }

    static boolean closed(int[] doors) {
        if (doors == null || doors.length < 6) return false;
        for (int i = 0; i < 6; i++) if (doors[i] != 0) return false;
        return true;
    }

    public static boolean localAuthorized() {
        try {
            return hasDoorGrants(CameraDaemon.getAppContext())
                    && BydDataCollector.isDiLink5LocalLockWriteVerified() && Reader.get().integer(ANTI_THEFT) == 0;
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
                    () -> Reader.get().value(String.class, VehiclePropertyIds.INFO_VIN).getValue());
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

    /** Each batch owns its timestamp. The process shares only the read-only Car service connection. */
    private static final class Reader implements Properties {
        private static Car car;
        private static final java.util.concurrent.atomic.AtomicInteger lastLoggedVehicleState =
                new java.util.concurrent.atomic.AtomicInteger(Integer.MIN_VALUE);
        private final CarPropertyManager manager;
        private long timestamp;
        private boolean sawRemoteStart;

        private Reader(CarPropertyManager manager) { this.manager = manager; }

        static synchronized Reader get() {
            if (car == null || !car.isConnected()) car = Car.createCar(CameraDaemon.getAppContext());
            return new Reader((CarPropertyManager) car.getCarManager(Car.PROPERTY_SERVICE));
        }

        <T> CarPropertyValue<T> value(Class<T> type, int id) {
            CarPropertyValue<T> result = manager.getProperty(type, id, 0);
            if (result == null || result.getPropertyId() != id || result.getAreaId() != 0
                    || result.getStatus() != CarPropertyValue.STATUS_AVAILABLE || result.getValue() == null)
                throw new IllegalStateException("Vehicle property unavailable");
            return result;
        }

        public int integer(int id) {
            CarPropertyValue<Integer> result = value(Integer.class, id);
            if (id == VEHICLE_STATE && result.getValue() == 1) sawRemoteStart = true;
            long changed = result.getTimestamp();
            if (changed <= 0 || changed > SystemClock.elapsedRealtimeNanos())
                throw new IllegalStateException("Vehicle property timestamp unavailable");
            timestamp = changed;
            if (id == VEHICLE_STATE) {
                int state = result.getValue();
                if (lastLoggedVehicleState.getAndSet(state) != state)
                    CameraDaemon.log("Proximity: preconditioning OEM vehicle state=" + state);
            }
            return result.getValue();
        }

        public float speed() {
            CarPropertyValue<Float> result = value(Float.class, SPEED);
            long observed = result.getTimestamp(), now = SystemClock.elapsedRealtimeNanos();
            return observed > 0 && observed <= now
                    && now - observed <= DiLink5DaemonPowerReader.MAX_SAMPLE_AGE_MS * 1_000_000L
                    ? result.getValue() : Float.NaN;
        }

        public long lastChange() { return timestamp; }
    }
}
