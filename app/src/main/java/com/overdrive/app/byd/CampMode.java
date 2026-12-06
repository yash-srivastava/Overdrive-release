package com.overdrive.app.byd;

import android.content.Context;

import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.Messages;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Wires {@link CampModePolicy} to the car: a pass every {@link CampModePolicy#LOOP_MS} on one
 * daemon thread, plus a quick pass on every ACC edge. With the socket source engaged, a light Park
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
    /** First pass after start, once the collector and ACC monitor have settled. */
    private static final long FIRST_PASS_MS = 30_000L;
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
    private static boolean started;

    private CampMode() {}

    /** Starts the loop in the daemon. Idempotent; never runs in the app process. */
    public static synchronized void start(BydDataCollector dataCollector) {
        if (started || dataCollector == null || isAppProcess()) return;
        collector = dataCollector;
        policy();
        ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "CampMode");
            t.setDaemon(true);
            return t;
        });
        loop.scheduleWithFixedDelay(CampMode::pass, FIRST_PASS_MS, CampModePolicy.LOOP_MS,
                TimeUnit.MILLISECONDS);
        loop.scheduleWithFixedDelay(CampMode::watchPark, FIRST_PASS_MS, PARK_WATCH_MS,
                TimeUnit.MILLISECONDS);
        scheduler = loop;
        started = true;
        logger.info("camp mode: loop started, every " + CampModePolicy.LOOP_MS / 1000 + " s");
    }

    /** ACC changed: run a pass now, so the car switching on puts everything back at once. */
    public static void onAccEdge(boolean accOn) {
        ScheduledExecutorService loop = scheduler;
        if (loop == null) return;
        cachedCar = null;
        try {
            loop.execute(CampMode::pass);
        } catch (Throwable t) {
            logger.warn("camp mode: ACC " + (accOn ? "on" : "off") + " pass not scheduled: "
                    + t.getMessage());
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

    /** A V2L write just happened: the next status read goes to the car. */
    public static void invalidateStatus() {
        cachedCar = null;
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

    /** Runs one pass on the loop thread and waits for it, up to {@link #PASS_WAIT_MS}. */
    public static void runPassNow() {
        ScheduledExecutorService loop = scheduler;
        if (loop == null) return;
        cachedCar = null;
        try {
            Future<?> pass = loop.submit(CampMode::pass);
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

    /** One policy pass, then persist what changed. Never throws. */
    static void pass() {
        try {
            policy().tick(PORT);
        } catch (Throwable t) {
            logger.warn("camp mode: pass failed: " + t.getClass().getSimpleName() + ": "
                    + t.getMessage());
        }
        persist();
    }

    /**
     * Socket source engaged: a pass at once when the movement guard no longer says parked, so
     * the lights come back on before the car drives off. Does nothing otherwise. Never throws.
     */
    static void watchPark() {
        try {
            if (!policy().watchingPark()) return;
            String reason = DrivingSafetyGuard.getMovementBlockReason();
            if (reason == null) return;
            logger.info("camp mode: Park check says " + reason + ", running a pass now");
            pass();
        } catch (Throwable t) {
            logger.warn("camp mode: Park check failed: " + t.getMessage());
        }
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

        /** The battery from the last car read, else the daemon snapshot. */
        public Double socPercent() {
            JSONObject car = cachedCar;
            return socFrom(car != null ? car : readCarHere(false));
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
                    try {
                        return collector().setScreenPower(on);
                    } catch (Throwable t) {
                        logger.warn("camp mode: screen " + (on ? "on" : "off") + " failed: "
                                + t.getMessage());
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
