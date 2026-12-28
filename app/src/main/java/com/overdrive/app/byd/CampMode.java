package com.overdrive.app.byd;

import android.content.Context;

import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.Messages;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Wires {@link CampModePolicy} to the car. Passes run on one daemon thread that is only made once
 * camp mode is switched on or has something to put back, so an owner who never uses it gets no
 * thread and no reads. Each pass books the next one as the policy asks
 * ({@link CampModePolicy#nextPassMs}): every {@link CampModePolicy#LOOP_MS} while there is
 * something to watch, further apart while V2L is off with the car parked, and none at all with
 * camp mode off or the 12 V battery low. An ACC edge, a camp settings save and the V2L switch each
 * run a pass at once. With the socket source engaged, a light Park
 * check every {@link #PARK_WATCH_MS} runs a pass as soon as the car is not confirmed parked, so
 * the lights come back before the car drives off. Light commands and the V2L start and stop
 * ({@link V2lCommand}) go through {@link VehicleCommandRouter}; the screen uses the same backlight
 * path as the screen power automation ({@link BydDataCollector#setScreenPower}). V2L reads come
 * from {@link V2lControl#status}. Settings live in {@code vehicle.camp*}; what camp mode switched
 * off is persisted in the {@code campMode} section, written only when it changes, so a daemon
 * restart can still put it back. Off by default.
 *
 * <p>On DiLink 5 the light and V2L readings only answer in the app process, so they are read
 * there through {@link VehicleActuatorBridge#readDiLink5Camp}, one bridge call per read.
 */
public final class CampMode {
    private static final DaemonLogger logger = DaemonLogger.getInstance("CampMode");

    /** Config section holding what camp mode switched off and its keep alive record. */
    public static final String STATE_SECTION = "campMode";
    private static final String APP_PROCESS = "com.overdrive.app";
    private static final String SETTING_DEVICE =
            "android.hardware.bydauto.setting.BYDAutoSettingDevice";
    private static final String STATISTIC_DEVICE =
            "android.hardware.bydauto.statistic.BYDAutoStatisticDevice";
    private static final String OTA_DEVICE = "android.hardware.bydauto.ota.BYDAutoOtaDevice";
    /** First pass after start, once the collector and ACC monitor have settled. */
    private static final long FIRST_PASS_MS = 30_000L;
    /** A 12 V reading outside this window is a sentinel, not a battery. */
    private static final double AUX_VOLTS_MIN = 8d;
    private static final double AUX_VOLTS_MAX = 16d;
    /** The daemon's 12 V reading counts only when it is this recent. */
    private static final long SNAPSHOT_AUX_MAX_AGE_MS = 10L * 60_000L;
    /** {@code GET /api/vehicle/camp} reuses a reading this recent. */
    private static final long STATUS_CACHE_MS = 4_000L;
    /** How long a settings save waits for its pass (a restart takes up to about 32 s). */
    private static final long PASS_WAIT_MS = 45_000L;
    /** Socket source engaged: how often the Park check runs between passes. */
    static final long PARK_WATCH_MS = 2_000L;
    /** Notification category for the socket source's battery floor alert. */
    static final String CATEGORY_BATTERY_LOW = "vehicle.camp.battery_low";
    /** The daemon's battery reading counts only when its snapshot is this recent. */
    private static final long SNAPSHOT_SOC_MAX_AGE_MS = 60L * 60_000L;

    private static final Object LOCK = new Object();
    private static volatile ScheduledExecutorService scheduler;
    private static volatile BydDataCollector collector;
    private static volatile CampModePolicy policy;
    private static volatile String lastPersisted;
    private static volatile JSONObject cachedCar;
    private static volatile long cachedCarAtElapsedMs;
    private static volatile String lastLoggedV2l;
    /** The movement guard's last answer for the socket source, for the status. */
    private static volatile String lastParkReason;
    private static volatile boolean started;
    /** The pass that is waiting to run, if any. Guarded by the class lock. */
    private static ScheduledFuture<?> nextPass;
    /** The Park check, running only while the policy asks for it. Guarded by the class lock. */
    private static ScheduledFuture<?> parkWatch;
    /** Park watch: passes it ran in a row with Park still not confirmed. Loop thread only. */
    private static int watchPasses;
    /** Park watch: when it last ran a pass. Loop thread only. */
    private static long watchPassAt;
    private static boolean restingLogged;
    /** A wake came in and no pass has started since: the next pass runs at once. */
    private static final java.util.concurrent.atomic.AtomicBoolean wakePending =
            new java.util.concurrent.atomic.AtomicBoolean();

    private CampMode() {}

    /**
     * Called once the daemon's collector is up. Starts nothing unless camp mode is switched on or
     * an earlier run left something switched off; the loop thread is made on first need
     * ({@link #loop}). Idempotent; never runs in the app process.
     */
    public static synchronized void start(BydDataCollector dataCollector) {
        if (started || dataCollector == null || isAppProcess()) return;
        collector = dataCollector;
        started = true;
        com.overdrive.app.config.ServiceVisit.addListener(
                hidden -> wake("a service visit " + (hidden ? "started" : "ended")));
        CampModePolicy loaded = policy();
        boolean carryOn = loaded.active() || !loaded.applied().isEmpty();
        if (!carryOn && !settings().enabled) return;
        // Something is still switched off from before a restart: put it right at once, not
        // after the settling delay.
        schedule(carryOn ? 0L : FIRST_PASS_MS);
    }

    /** ACC changed: run a pass now, so the car switching on puts everything back at once. */
    public static void onAccEdge(boolean accOn) {
        wake("ACC " + (accOn ? "on" : "off"));
    }

    /**
     * {@code POST /api/vehicle/v2l} ran a start or a stop. With camp mode off this does nothing.
     * A stop the car took is the owner's, so camp mode does not start V2L again on its own until
     * it runs again; a refused or failed stop is not one.
     */
    public static void onV2lCommand(boolean start, boolean accepted) {
        cachedCar = null;
        if (!started) return;
        boolean enabled = settings().enabled;
        if (CampModePolicy.ownerStopped(enabled, start, accepted)) noteUserStop();
        if (enabled) wake("the V2L switch");
    }

    /** True when camp mode is switched on or still has something to put back. */
    private static boolean needed() {
        CampModePolicy current = policy();
        return current.active() || !current.applied().isEmpty() || settings().enabled;
    }

    /**
     * The car or the owner did something camp mode has to look at: a pass now, at the usual pace
     * again. Does nothing while camp mode is off with nothing to put back.
     */
    private static void wake(String why) {
        if (!started) return;
        try {
            if (!needed()) return;
            policy().noteWake();
            cachedCar = null;
            wakePending.set(true);
            schedule(0L);
        } catch (Throwable t) {
            logger.warn("camp mode: pass after " + why + " not scheduled: " + t.getMessage());
        }
    }

    /**
     * The loop thread, made on first need. Once made it is left idle, not stopped, when camp
     * mode is switched off: with no pass booked it does nothing.
     */
    private static synchronized ScheduledExecutorService loop() {
        ScheduledExecutorService current = scheduler;
        if (current != null) return current;
        ScheduledThreadPoolExecutor made = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "CampMode");
            t.setDaemon(true);
            return t;
        });
        made.setRemoveOnCancelPolicy(true);
        scheduler = made;
        logger.info("camp mode: loop started");
        return made;
    }

    /** Books one pass after {@code delayMs}, in place of any pass already waiting. */
    private static synchronized void schedule(long delayMs) {
        if (nextPass != null) nextPass.cancel(false);
        nextPass = loop().schedule(CampMode::pass, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    /**
     * After a pass: books the next one when the policy wants one, and runs the Park check only
     * while a car on source has something switched off. A wake that came in while the pass ran
     * gets its own pass at once. Never throws.
     */
    private static synchronized void afterPass(long nextMs) {
        try {
            if (wakePending.get()) {
                restingLogged = false;
                schedule(0L);
            } else if (nextMs == CampModePolicy.NO_PASS) {
                if (nextPass != null) nextPass.cancel(false);
                nextPass = null;
                if (!restingLogged) {
                    restingLogged = true;
                    logger.info("camp mode: nothing to watch, no pass until the car or the owner"
                            + " wakes it");
                }
            } else {
                restingLogged = false;
                schedule(nextMs);
            }
            boolean watch = policy().watchingPark();
            if (watch && parkWatch == null) {
                watchPasses = 0;
                parkWatch = loop().scheduleWithFixedDelay(CampMode::watchPark, 0L, PARK_WATCH_MS,
                        TimeUnit.MILLISECONDS);
            } else if (!watch && parkWatch != null) {
                parkWatch.cancel(false);
                parkWatch = null;
            }
        } catch (Throwable t) {
            logger.warn("camp mode: next pass not booked: " + t.getMessage());
        }
    }

    /**
     * The owner stopped V2L ({@code POST /api/vehicle/v2l} with a stop) or switched camp mode
     * off: never start it again until it runs again.
     */
    public static void noteUserStop() {
        policy().noteUserStop(System.currentTimeMillis());
        cachedCar = null;
        logger.info("camp mode: V2L stopped by the owner, no restart until it runs again");
        // Saved from the loop thread, after any pass in progress, so the caller never waits.
        ScheduledExecutorService loop = scheduler;
        if (loop == null) {
            persist();
            return;
        }
        try {
            loop.execute(CampMode::persist);
        } catch (Throwable t) {
            logger.warn("camp mode: owner stop not saved: " + t.getMessage());
        }
    }

    /**
     * Camp mode was switched on with the both source: an earlier owner stop of V2L no longer
     * holds, so the next Park starts V2L. Saved by the pass the caller runs next.
     */
    public static void clearUserStop() {
        policy().clearUserStop();
        logger.info("camp mode: both source switched on, an earlier V2L stop no longer holds");
    }

    /** Current settings, defaults when the config cannot be read. */
    public static CampModePolicy.Settings settings() {
        try {
            return CampModePolicy.Settings.from(
                    com.overdrive.app.config.UnifiedConfigManager.getVehicle());
        } catch (Throwable t) {
            return CampModePolicy.Settings.from(null);
        }
    }

    /**
     * Runs one pass on the loop thread and waits for it, up to {@link #PASS_WAIT_MS}. Makes the
     * loop when camp mode was just switched on; does nothing when it is off and never ran.
     */
    public static void runPassNow() {
        if (!started || (scheduler == null && !needed())) return;
        cachedCar = null;
        try {
            policy().noteWake();
            Future<?> pass = loop().submit(CampMode::pass);
            pass.get(PASS_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            logger.info("camp mode: pass still running, answering with the current state");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            logger.warn("camp mode: pass failed: " + t.getMessage());
        }
    }

    /**
     * The body of {@code GET /api/vehicle/camp}: V2L as {@link V2lControl#status} reports it,
     * with the battery, and camp mode's own state. A reading under {@link #STATUS_CACHE_MS} old
     * is reused. The time left shows only while V2L runs; the car gives no power reading through
     * {@link V2lControl}, so the power fields stay null.
     */
    public static JSONObject statusJson() throws JSONException {
        JSONObject car = carStatus();
        JSONObject v2lStatus = car.optJSONObject("v2l");
        CampModePolicy.V2l v2l = CampModePolicy.V2l.fromStatus(v2lStatus);
        long now = System.currentTimeMillis();
        Double soc = socFrom(car);
        boolean running = v2l.state == CampModePolicy.V2L_RUNNING;
        JSONObject v2lJson = v2lStatus != null
                ? new JSONObject(v2lStatus.toString()) : new JSONObject().put("supported", false);
        v2lJson.put("state", V2lControlPolicy.stateName(v2l.state))
                .put("stateRaw", v2l.state == CampModePolicy.UNKNOWN
                        ? JSONObject.NULL : (Object) v2l.state)
                .put("adapterConnected", v2l.adapterConnected != null
                        ? (Object) v2l.adapterConnected : JSONObject.NULL)
                .put("remainingMinutes", running && v2l.remainingMs != null
                        ? (Object) (v2l.remainingMs / 60_000L) : JSONObject.NULL)
                .put("powerWatts", JSONObject.NULL)
                .put("voltage", JSONObject.NULL)
                .put("currentAmps", JSONObject.NULL)
                .put("socPercent", soc != null ? (Object) Math.round(soc) : JSONObject.NULL)
                .put("readAt", car.optLong("readAt", now));
        CampModePolicy current = policy();
        JSONObject keepAlive = current.lastKeepAliveJson();
        CampModePolicy.Settings settings = settings();
        JSONObject socket = new JSONObject();
        if (settings.source.carOn()) {
            String reason = currentParkReason();
            socket.put("parked", reason == null)
                    .put("parkReason", reason != null ? reason : JSONObject.NULL);
        }
        JSONObject camp = settings.toJson()
                .put("active", current.active())
                .put("applied", new JSONArray(current.applied()))
                .put("lastKeepAlive", keepAlive != null ? keepAlive : JSONObject.NULL)
                .put("note", noteText(current));
        return new JSONObject()
                .put("success", true)
                .put("v2l", v2lJson)
                .put("socket", socket)
                .put("camp", camp);
    }

    /** The movement guard's block reason now, null when parked; the last one if it throws. */
    private static String currentParkReason() {
        try {
            String reason = DrivingSafetyGuard.getMovementBlockReason();
            if (reason == null && !DrivingSafetyGuard.isAccConfirmedOn()) return "car_off";
            return reason;
        } catch (Throwable t) {
            return lastParkReason != null ? lastParkReason : "unreadable";
        }
    }

    /** A 1 or 0 reading as true or false, anything else as null. */
    private static Boolean onOffValue(int value) {
        if (value == 1) return Boolean.TRUE;
        if (value == 0) return Boolean.FALSE;
        return null;
    }

    /**
     * Everything camp mode reads, in this process: {@link V2lControl#status}, a live battery
     * reading and, when asked, the lights. Called directly on legacy units and in the app process
     * on DiLink 5 (from {@code VehicleActuatorService}). Reads only.
     */
    public static JSONObject readCar(Context context, BydDataCollector dataCollector,
                                     boolean withLights) {
        JSONObject json = new JSONObject();
        try {
            json.put("readAt", System.currentTimeMillis());
            json.put("v2l", V2lControl.status(context));
            Double soc = liveSoc(context);
            json.put("socPercent", soc != null ? (Object) soc : JSONObject.NULL);
            Double aux = liveAuxVolts(context);
            json.put("auxVolts", aux != null ? (Object) aux : JSONObject.NULL);
            if (withLights) json.put("lights", readLights(context, dataCollector));
        } catch (Throwable t) {
            try {
                json.put("exception", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (JSONException ignored) {
            }
        }
        return json;
    }

    // ── Loop ────────────────────────────────────────────────────────────

    /** One policy pass, then persist what changed and book the next pass. Never throws. */
    static void pass() {
        long next = CampModePolicy.LOOP_MS;
        wakePending.set(false);
        try {
            CampModePolicy current = policy();
            current.tick(PORT);
            next = current.nextPassMs();
        } catch (Throwable t) {
            logger.warn("camp mode: pass failed: " + t.getClass().getSimpleName() + ": "
                    + t.getMessage());
        }
        persist();
        afterPass(next);
    }

    /**
     * A car on source with something still to put back: a pass at once when the movement guard no
     * longer says parked, so the lights come back on before the car drives off. Nothing while
     * the car reads off, as the car switching off runs its own pass. A check that throws runs the
     * pass anyway, so a broken guard never leaves the lights off. While Park stays unconfirmed,
     * the passes after the first only retry what failed, so they come further apart
     * ({@link CampModePolicy#parkWatchWaitMs}); Park confirmed again starts over. Never throws.
     */
    static void watchPark() {
        String why;
        try {
            if (!policy().watchingPark() || DrivingSafetyGuard.isAccConfirmedOff()) return;
            String reason = DrivingSafetyGuard.getMovementBlockReason();
            if (reason == null) {
                watchPasses = 0;
                return;
            }
            why = "Park check says " + reason;
        } catch (Throwable t) {
            why = "Park check failed (" + t.getMessage() + ")";
        }
        long now = System.currentTimeMillis();
        if (now - watchPassAt < CampModePolicy.parkWatchWaitMs(watchPasses, PARK_WATCH_MS)) return;
        watchPasses++;
        watchPassAt = now;
        logger.info("camp mode: " + why + ", running a pass now"
                + (watchPasses > 1 ? " (" + watchPasses + " in a row)" : ""));
        pass();
    }

    /** The policy, carried on from the persisted state on first use. */
    static CampModePolicy policy() {
        CampModePolicy current = policy;
        if (current != null) return current;
        synchronized (LOCK) {
            if (policy == null) {
                JSONObject saved = null;
                try {
                    JSONObject section = com.overdrive.app.config.UnifiedConfigManager
                            .loadConfig().optJSONObject(STATE_SECTION);
                    if (section != null) saved = new JSONObject(section.toString());
                } catch (Throwable t) {
                    logger.warn("camp mode: saved state unreadable: " + t.getMessage());
                }
                CampModePolicy loaded = new CampModePolicy(saved);
                lastPersisted = loaded.stateJson().toString();
                if (!loaded.applied().isEmpty()) {
                    logger.info("camp mode: carrying on with " + loaded.applied()
                            + " switched off");
                }
                policy = loaded;
            }
            return policy;
        }
    }

    /** Writes the state only when it changed: every config write invalidates other processes. */
    private static void persist() {
        synchronized (LOCK) {
            try {
                JSONObject state = policy().stateJson();
                String text = state.toString();
                if (text.equals(lastPersisted)) return;
                if (com.overdrive.app.config.UnifiedConfigManager.replaceSection(
                        STATE_SECTION, state)) {
                    lastPersisted = text;
                } else {
                    logger.warn("camp mode: state not saved");
                }
            } catch (Throwable t) {
                logger.warn("camp mode: state not saved: " + t.getMessage());
            }
        }
    }

    // ── Reads ───────────────────────────────────────────────────────────

    /** The collector camp mode was started with, else the shared one. */
    private static BydDataCollector collector() {
        BydDataCollector current = collector;
        return current != null ? current : BydDataCollector.getInstance();
    }

    /** Reads the car, over the bridge on DiLink 5. */
    private static JSONObject readCarHere(boolean withLights) {
        BydDataCollector current = collector();
        Context context = current.getRuntimeContext();
        JSONObject car;
        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected() && !isAppProcess()) {
            car = VehicleActuatorBridge.readDiLink5Camp(context, withLights);
        } else {
            car = readCar(context, current, withLights);
        }
        cachedCar = car;
        cachedCarAtElapsedMs = android.os.SystemClock.elapsedRealtime();
        logV2lChange(car);
        return car;
    }

    /**
     * Logs the V2L reading whenever its support, state or adapter changes, so an uploaded log
     * shows every transition without a line for each minute of the countdown.
     */
    private static void logV2lChange(JSONObject car) {
        JSONObject v2l = car.optJSONObject("v2l");
        if (v2l == null) {
            String error = car.optString("error", car.optString("exception", "no reading"));
            if (!error.equals(lastLoggedV2l)) {
                lastLoggedV2l = error;
                logger.info("camp mode: V2L unreadable: " + error);
            }
            return;
        }
        String key = v2l.opt("supported") + "|" + v2l.opt("state") + "|"
                + v2l.opt("adapterConnected") + "|" + v2l.opt("gunState");
        if (key.equals(lastLoggedV2l)) return;
        lastLoggedV2l = key;
        logger.info("camp mode: V2L " + v2l + " socPercent=" + car.opt("socPercent"));
    }

    /** The last reading when it is fresh enough, else a new one. */
    private static JSONObject carStatus() {
        JSONObject car = cachedCar;
        if (car != null && android.os.SystemClock.elapsedRealtime() - cachedCarAtElapsedMs
                < STATUS_CACHE_MS) {
            return car;
        }
        try {
            return readCarHere(false);
        } catch (Throwable t) {
            logger.warn("camp mode: V2L status unreadable: " + t.getMessage());
            return new JSONObject();
        }
    }

    /** The live battery reading from a car read, else the daemon's snapshot when recent. */
    private static Double socFrom(JSONObject car) {
        Object live = car != null ? car.opt("socPercent") : null;
        if (live instanceof Number) return ((Number) live).doubleValue();
        try {
            BydVehicleData data = collector().getData();
            if (data == null) return null;
            long age = System.currentTimeMillis() - data.timestamp;
            double soc = data.socPercent;
            if (age < 0L || age > SNAPSHOT_SOC_MAX_AGE_MS || !Double.isFinite(soc)
                    || soc < 0d || soc > 100d) {
                return null;
            }
            return soc;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The 12 V battery from a car read just taken, else the daemon's snapshot when recent. */
    private static Double auxVolts() {
        JSONObject car = cachedCar;
        Object live = car != null ? car.opt("auxVolts") : null;
        if (live instanceof Number) return ((Number) live).doubleValue();
        try {
            BydVehicleData data = collector().getData();
            if (data == null || data.voltage12vAtMs <= 0L) return null;
            long age = System.currentTimeMillis() - data.voltage12vAtMs;
            double volts = data.voltage12v;
            if (age < 0L || age > SNAPSHOT_AUX_MAX_AGE_MS || !Double.isFinite(volts)
                    || volts < AUX_VOLTS_MIN || volts > AUX_VOLTS_MAX) {
                return null;
            }
            return volts;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The 12 V battery from the OTA device, read now. Null when it does not answer sensibly. */
    private static Double liveAuxVolts(Context context) {
        try {
            Object device = BydDeviceHelper.getDevice(OTA_DEVICE, context);
            Object value = device != null
                    ? BydDeviceHelper.callGetter(device, "getBatteryPowerVoltage") : null;
            if (!(value instanceof Number)) return null;
            double volts = ((Number) value).doubleValue();
            return volts >= AUX_VOLTS_MIN && volts <= AUX_VOLTS_MAX ? volts : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Lights the screen again. {@link BydDataCollector#setScreenPower} is refused by the display
     * guard once the car is out of Park, for on as well as off, so when it does not take, the
     * panel wake the ACC on edge uses lights it: that wake is never guarded, as lighting the
     * screen is always safe.
     */
    private static boolean wakeScreen() {
        try {
            if (collector().setScreenPower(true)) return true;
        } catch (Throwable t) {
            logger.warn("camp mode: screen on failed: " + t.getMessage());
        }
        try {
            Context context = collector().getRuntimeContext();
            if (context == null) return false;
            com.overdrive.app.power.StealthPanel.requestUserOverride();
            boolean lit = com.overdrive.app.power.StealthPanel.turnOn(context);
            logger.info("camp mode: screen on through the panel wake: " + lit);
            return lit;
        } catch (Throwable t) {
            logger.warn("camp mode: panel wake failed: " + t.getMessage());
            return false;
        }
    }

    /** Traction battery from the statistic device, read now. Null when it does not answer. */
    private static Double liveSoc(Context context) {
        try {
            Object device = BydDeviceHelper.getDevice(STATISTIC_DEVICE, context);
            Object value = device != null
                    ? BydDeviceHelper.callGetter(device, "getElecPercentageValue") : null;
            if (!(value instanceof Number)) return null;
            double soc = ((Number) value).doubleValue();
            boolean diLink5 = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected();
            return soc >= (diLink5 ? 1d : 0d) && soc <= 100d ? soc : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** What is lit or switched on now, each value true, false or null when unreadable. */
    private static JSONObject readLights(Context context, BydDataCollector c)
            throws JSONException {
        JSONObject json = new JSONObject();
        if (c == null) return json;
        int mode = BydVehicleData.UNAVAILABLE;
        try {
            mode = c.readHeadlightModeNow();
        } catch (Throwable ignored) {
        }
        json.put("headlightMode", mode == BydVehicleData.UNAVAILABLE ? JSONObject.NULL : mode);
        json.put("lowBeam", onOff(() -> c.readBeamNow(false)));
        json.put("drl", onOff(c::readDrlNow));
        json.put("ambient", onOff(c::getAmbientLightEnabled));
        json.put("reading", onOff(c::getReadingLightState));
        Object welcome = null;
        try {
            Object setting = BydDeviceHelper.getDevice(SETTING_DEVICE, context);
            Object raw = setting != null
                    ? BydDeviceHelper.callGetter(setting, "getSmartWelcomeLightState") : null;
            if (raw instanceof Number) {
                int value = ((Number) raw).intValue();
                if (value == 1) welcome = Boolean.TRUE;
                if (value == 2) welcome = Boolean.FALSE;
            }
        } catch (Throwable ignored) {
        }
        json.put("welcome", welcome != null ? welcome : JSONObject.NULL);
        return json;
    }

    /** A 1 or 0 reader as true, false or JSON null. */
    private static Object onOff(java.util.function.IntSupplier reader) {
        try {
            int value = reader.getAsInt();
            if (value == 1) return Boolean.TRUE;
            if (value == 0) return Boolean.FALSE;
        } catch (Throwable ignored) {
        }
        return JSONObject.NULL;
    }

    /** The lights reading as the policy takes it, with the screen read in this process. */
    private static CampModePolicy.Lights lightsFrom(JSONObject json, Boolean screen) {
        if (json == null) {
            return new CampModePolicy.Lights(CampModePolicy.UNKNOWN, null, null, null, null,
                    null, screen);
        }
        Object mode = json.opt("headlightMode");
        return new CampModePolicy.Lights(
                mode instanceof Number ? ((Number) mode).intValue() : CampModePolicy.UNKNOWN,
                bool(json, "lowBeam"), bool(json, "drl"), bool(json, "ambient"),
                bool(json, "reading"), bool(json, "welcome"), screen);
    }

    /** The same reading with the climate added. */
    private static CampModePolicy.Lights withClimate(CampModePolicy.Lights lights,
                                                     Boolean climate) {
        return new CampModePolicy.Lights(lights.headlightMode, lights.lowBeam, lights.drl,
                lights.ambient, lights.reading, lights.welcome, lights.screen, climate);
    }

    /** A JSON boolean, or null. */
    private static Boolean bool(JSONObject json, String key) {
        Object value = json.opt(key);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    /** The note in plain words, or JSON null. */
    private static Object noteText(CampModePolicy current) {
        String key = current.noteKey();
        if (key == null) return JSONObject.NULL;
        try {
            String arg = current.noteArg();
            return arg != null ? Messages.get(key, arg) : Messages.get(key);
        } catch (Throwable t) {
            return key;
        }
    }

    /** True in the app process, where the loop never runs. */
    private static boolean isAppProcess() {
        try {
            return APP_PROCESS.equals(android.app.Application.getProcessName());
        } catch (Throwable t) {
            return false;
        }
    }

    // ── The car, for the policy ─────────────────────────────────────────

    private static final CampModePolicy.Port PORT = new CampModePolicy.Port() {
        /** Wall clock. */
        public long now() { return System.currentTimeMillis(); }

        /** The saved settings. */
        public CampModePolicy.Settings settings() { return CampMode.settings(); }

        /** Any reading of on counts as on; off only when confirmed. */
        public CampModePolicy.Acc acc() {
            try {
                if (com.overdrive.app.monitor.AccMonitor.isAccOn()
                        || DrivingSafetyGuard.isAccConfirmedOn()) {
                    return CampModePolicy.Acc.ON;
                }
                com.overdrive.app.monitor.AccMonitor.confirmDiLink5StateForSafety();
                if (DrivingSafetyGuard.isAccConfirmedOff()) return CampModePolicy.Acc.OFF;
            } catch (Throwable t) {
                logger.debug("camp mode: ACC unreadable: " + t.getMessage());
            }
            return CampModePolicy.Acc.UNKNOWN;
        }

        /** A fresh V2L reading, over the bridge on DiLink 5. */
        public CampModePolicy.V2l readV2l() {
            JSONObject v2l = readCarHere(false).optJSONObject("v2l");
            return CampModePolicy.V2l.fromStatus(v2l);
        }

        /**
         * The battery from a car read under {@link #STATUS_CACHE_MS} old, else a new one: the
         * socket source reads nothing else from the car, so an older reading would never change.
         */
        public Double socPercent() {
            return socFrom(carStatus());
        }

        /** The 12 V battery from the car read just taken, else the daemon snapshot. */
        public Double auxVolts() {
            return CampMode.auxVolts();
        }

        /** The lights from the car, and the screen from this process. */
        public CampModePolicy.Lights readLights() {
            JSONObject car = readCarHere(true);
            Boolean screen = null;
            try {
                Context context = collector().getRuntimeContext();
                if (context != null) {
                    screen = !com.overdrive.app.power.StealthPanel.isAlreadyDark(context);
                }
            } catch (Throwable ignored) {
            }
            CampModePolicy.Lights lights = lightsFrom(car.optJSONObject("lights"), screen);
            Boolean climate = null;
            if (settings().source.carOn()) {
                try {
                    climate = onOffValue(collector().readAcPowerNow());
                } catch (Throwable ignored) {
                }
                lights = withClimate(lights, climate);
            }
            logger.info("camp mode: lights " + car.optJSONObject("lights") + " screenOn=" + screen
                    + " climateOn=" + climate);
            return lights;
        }

        /** The headlight selector through the router. */
        public boolean setHeadlightMode(int mode) {
            return run(new VehicleCommandRouter.HeadlightModeCommand(mode));
        }

        /** One light or the screen on or off. */
        public boolean setItem(CampModePolicy.Item item, boolean on) {
            switch (item) {
                case DRL:
                    return run(new VehicleCommandRouter.LightsCommand(on));
                case AMBIENT:
                    return run(new VehicleCommandRouter.AmbientPowerCommand(on, "both"));
                case READING:
                    return run(new VehicleCommandRouter.ReadingLightCommand(on));
                case WELCOME:
                    return run(new VehicleCommandRouter.WelcomeLightCommand(on));
                case CLIMATE:
                    // Only ever switched off; camp mode never switches the climate back on.
                    return !on && run(new VehicleCommandRouter.ClimateOffCommand());
                case SCREEN:
                    // Not a router command: the same backlight path the screen automation uses.
                    if (on) return wakeScreen();
                    try {
                        return collector().setScreenPower(false);
                    } catch (Throwable t) {
                        logger.warn("camp mode: screen off failed: " + t.getMessage());
                        return false;
                    }
                default:
                    return false;
            }
        }

        /** Start V2L, as {@code POST /api/vehicle/v2l} does: refused unless parked. */
        public boolean startV2l() {
            return run(new V2lCommand(true));
        }

        /** Stop V2L, as {@code POST /api/vehicle/v2l} does: never blocked by the movement guard. */
        public boolean stopV2l() {
            return run(new V2lCommand(false));
        }

        /** Saves {@code vehicle.campEnabled} false, the same write as the owner's switch. */
        public boolean disarm() {
            try {
                boolean saved = com.overdrive.app.config.UnifiedConfigManager.updateSection(
                        "vehicle", new JSONObject()
                                .put(CampModePolicy.Settings.KEY_ENABLED, false));
                if (!saved) logger.warn("camp mode: switching itself off was not saved");
                return saved;
            } catch (Throwable t) {
                logger.warn("camp mode: switching itself off failed: " + t.getMessage());
                return false;
            }
        }

        /** Writes the state now, before a switch off is sent. */
        public void persist() {
            CampMode.persist();
        }

        /** Sleeps the loop thread. */
        public void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Logs under CampMode. */
        public void log(String message) { logger.info(message); }

        /**
         * In Park and stationary as the movement guard sees it; on DiLink 5 Park also needs a
         * fresh ACC on with a live Park read.
         */
        public CampModePolicy.Parked parked() {
            try {
                String reason = DrivingSafetyGuard.getMovementBlockReason();
                lastParkReason = reason;
                boolean confirmed = com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()
                        ? DrivingSafetyGuard.isDiLink5AccOnAndParked()
                        : DrivingSafetyGuard.isAccConfirmedOn();
                return CampModePolicy.parked(reason, confirmed);
            } catch (Throwable t) {
                logger.debug("camp mode: Park unreadable: " + t.getMessage());
                return CampModePolicy.Parked.UNKNOWN;
            }
        }

        /** A hidden Service Mode visit is on. */
        public boolean serviceVisit() {
            return com.overdrive.app.config.ServiceVisit.isHidden();
        }

        /** One push to the owner: the battery is below the camp floor. */
        public void alertBatteryFloor(int floorPercent, int socPercent) {
            try {
                com.overdrive.app.notifications.NotificationBus.get().publish(
                        new com.overdrive.app.notifications.NotificationEvent(
                                CATEGORY_BATTERY_LOW,
                                com.overdrive.app.notifications.NotificationEvent.Severity.WARN,
                                Messages.get("vehicle_control.camp_battery_floor_title"),
                                Messages.get("vehicle_control.camp_battery_floor_body",
                                        socPercent, floorPercent),
                                "camp-battery", "/vehicle-control.html",
                                new JSONObject().put("socPercent", socPercent)
                                        .put("floorPercent", floorPercent)));
            } catch (Throwable t) {
                logger.warn("camp mode: battery alert not sent: " + t.getMessage());
            }
        }

        /** Every car command goes through the router, like every other local write. */
        private boolean run(VehicleCommandRouter.VehicleCommand command) {
            try {
                VehicleCommandRouter.CommandResult result =
                        VehicleCommandRouter.getInstance().execute(command);
                boolean ok = result.outcome == VehicleCommandRouter.Outcome.SUCCESS;
                logger.info("camp mode: " + command.name() + " " + result.outcome
                        + " path=" + result.pathString());
                cachedCar = null;
                return ok;
            } catch (Throwable t) {
                logger.warn("camp mode: " + command.name() + " failed: " + t.getMessage());
                return false;
            }
        }
    };
}
