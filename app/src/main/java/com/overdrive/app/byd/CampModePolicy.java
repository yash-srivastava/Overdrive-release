package com.overdrive.app.byd;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Camp mode: while V2L powers a camp with the car off, switch off what the car leaves on (outside
 * lights, inside lights, the welcome light, optionally the screen) and keep V2L going past the
 * car's five hour discharge timer. Pure decisions, independent of Android and the vendor SDK; the
 * car sits behind {@link Port} and {@link CampMode} wires it up.
 *
 * <p>Two power sources. {@link Source#V2L}, the default, is the V2L adapter at the charge port
 * with the car off, under the rules below. {@link Source#SOCKET} is the tray (pickup bed) socket,
 * which only works with the car on: camp mode then runs only while the car is on and confirmed in
 * Park and stationary, switches off the chosen lights and, when the owner chose it, the climate,
 * and puts everything back the moment the car is anything but on and confirmed in Park: out of
 * Park, moving, switched off, or a reading that cannot be confirmed. The screen is never switched
 * off with the car on: the display guard refuses to light it again once the car leaves Park. The
 * climate is switched off at most once each time camp mode is switched on, never at every later
 * Park, and never switched back on, so it is off by default and the owner has to choose it. Each
 * item is saved before its switch off is sent, and Park is checked again before each one. Below the battery floor it keeps a note and sends one alert, as the engine may
 * start to keep the socket going; it never switches the car off.
 * {@link Source#BOTH} follows the socket rules and also starts V2L once each time the car is
 * confirmed in Park, keeps it going with the keep alive below, and leaves it alone when it stops
 * with time left: a note says so and camp mode does not start it again until the next Park.
 *
 * <p>The car on sources are armed by hand each time: once the car is confirmed off, camp mode
 * puts back what it changed and switches itself off ({@link Port#disarm}). A remote climate start
 * with the car off reads exactly like the car on in Park, so camp mode left armed would switch off
 * the climate the owner had just started. The V2L source stays on across sessions.
 *
 * <p>V2L source rules, in the order {@link #tick} applies them:
 * <ul>
 *   <li>The car switching on always wins: everything camp mode changed is put back at once, and
 *       the headlight switch is never left off with the car on.</li>
 *   <li>Camp mode switched off puts everything back too.</li>
 *   <li>While V2L runs (state 2) with the car confirmed off, each chosen item that reads as on is
 *       switched off once and its earlier state saved. Only what was on is touched.</li>
 *   <li>Once V2L has not been running for {@link #NOT_RUNNING_GRACE_MS} (state 0, or the adapter
 *       unplugged), the settings go back: the headlight selector, daytime running lights and the
 *       welcome light. What lights up with the car off ({@link Item#lit}: ambient, reading light,
 *       screen) stays off until the car comes on, so it does not drain the 12 V battery.</li>
 *   <li>The headlights stay on the list to put back until a reading with the car on shows the
 *       selector is not off; a write the car took is not taken as proof.</li>
 *   <li>Keep alive, only with the car off, the adapter in and the battery at or above the chosen
 *       floor: at {@link #RESTART_AT_MS} or less left, stop V2L and start it again, which gives
 *       the car's timer a fresh five hours. The car ignores every request for a longer timer, so
 *       a restart is the only way. When the timer ran out between two passes, start V2L again.
 *       Never after the owner stopped it, never below the battery floor, never when it stopped
 *       with plenty of time left.</li>
 * </ul>
 * An unknown ACC reading never switches anything off or touches V2L; an unknown V2L reading
 * holds everything as it is.
 *
 * <p>Passes run only as often as there is something to watch ({@link #nextPassMs}). With the V2L
 * source, the car off and V2L not running, they thin out to one every {@link #LONG_IDLE_LOOP_MS},
 * even while something is still to be put back, and a 12 V battery below {@link #MIN_AUX_VOLTS}
 * ends them until the car comes on or the owner uses camp mode or the V2L switch: the car coming
 * on puts everything back anyway. With camp mode off there is no pass with the car off, only when
 * it comes on.
 */
public final class CampModePolicy {

    public static final int UNKNOWN = Integer.MIN_VALUE;

    /** V2L states as {@link V2lControlPolicy} reads them. */
    public static final int V2L_OFF = V2lControlPolicy.OFF;
    public static final int V2L_STARTING = V2lControlPolicy.STARTING;
    public static final int V2L_RUNNING = V2lControlPolicy.RUNNING;
    public static final int V2L_STOPPING = V2lControlPolicy.STOPPING;

    /** The OEM headlight selector, the same 1 to 4 values as {@code BydDataCollector}. */
    public static final int HEADLIGHT_OFF = 1;
    public static final int HEADLIGHT_AUTO = 2;
    public static final int HEADLIGHT_PARKING = 3;
    public static final int HEADLIGHT_LOW_BEAM = 4;

    /** How often {@link CampMode} runs a pass. */
    public static final long LOOP_MS = 20_000L;
    /** V2L must be off this long before anything is put back, so a restart never flickers. */
    public static final long NOT_RUNNING_GRACE_MS = 30_000L;
    /** At this much time left or less, restart V2L for a fresh timer. */
    public static final long RESTART_AT_MS = 2L * 60_000L;
    /** V2L that stopped with this little time last seen ran out on its own timer. */
    public static final long RAN_OUT_MS = 3L * 60_000L;
    /** The last time left reading must be this recent to say the timer ran out. */
    public static final long RAN_OUT_RECENT_MS = 5L * 60_000L;
    /** Longest wait for V2L to stop, and again to start, during a restart. */
    public static final long WAIT_MS = 15_000L;
    public static final long POLL_MS = 1_000L;
    /** V2L source, car off, V2L not running: the passes stay at {@link #LOOP_MS} this long. */
    public static final long IDLE_AFTER_MS = 10L * 60_000L;
    /** Then one pass this often. */
    public static final long IDLE_LOOP_MS = 5L * 60_000L;
    /** Idle this long, and the passes thin out again. */
    public static final long LONG_IDLE_AFTER_MS = 60L * 60_000L;
    /** The widest gap between idle passes. */
    public static final long LONG_IDLE_LOOP_MS = 30L * 60_000L;
    /** {@link #nextPassMs}: no pass until the car or the owner wakes camp mode. */
    public static final long NO_PASS = -1L;
    /** Park watch: the longest wait between its passes while Park stays unconfirmed. */
    public static final long PARK_WATCH_MAX_WAIT_MS = 30_000L;
    /**
     * V2L source: with V2L not running, a 12 V battery below this ends the passes. The parked
     * keep alive's default cutoff.
     */
    public static final double MIN_AUX_VOLTS = 11.8;
    /** Socket source: the battery must climb this far above the floor before a new alert. */
    static final int FLOOR_ALERT_RESET_POINTS = 2;
    /** Starts tried after V2L ran out before camp mode gives up until V2L runs again. */
    public static final int MAX_RESTART_ATTEMPTS = 3;

    /** The only keep alive method: stop V2L, then start it again. */
    public static final String METHOD_RESTART = "restart";

    /** Server message keys for {@code note}; resolved by {@link CampMode}. */
    public static final String NOTE_SWITCH_OFF_FAILED = "vehicle_control.camp_switch_off_failed";
    public static final String NOTE_RESTORE_FAILED = "vehicle_control.camp_restore_failed";
    public static final String NOTE_RESTART_FAILED = "vehicle_control.camp_restart_failed";
    public static final String NOTE_RESTART_LIMIT = "vehicle_control.camp_restart_limit";
    public static final String NOTE_SOC_LOW = "vehicle_control.camp_soc_low";
    public static final String NOTE_SOC_UNKNOWN = "vehicle_control.camp_soc_unknown";
    public static final String NOTE_ADAPTER_UNKNOWN = "vehicle_control.camp_adapter_unknown";
    public static final String NOTE_AUX_LOW = "vehicle_control.camp_aux_low";
    public static final String NOTE_PARK_UNKNOWN = "vehicle_control.camp_park_unknown";
    public static final String NOTE_SOCKET_SOC_LOW = "vehicle_control.camp_socket_soc_low";
    public static final String NOTE_BOTH_V2L_OFF = "vehicle_control.camp_both_v2l_off";
    public static final String NOTE_CAR_OFF_DISARMED = "vehicle_control.camp_car_off_disarmed";
    public static final String NOTE_DISARM_FAILED = "vehicle_control.camp_disarm_failed";
    /** Waiting in place of an owner stop time: the owner asked for V2L again. */
    private static final long CLEAR_USER_STOP = -1L;

    /** The car's ignition as camp mode sees it. Unknown holds. */
    public enum Acc { ON, OFF, UNKNOWN }

    /** Where camp power comes from, which decides when camp mode applies. */
    public enum Source {
        V2L("v2l"),
        SOCKET("socket"),
        BOTH("both");

        public final String key;

        /** The source with its API and config value. */
        Source(String key) {
            this.key = key;
        }

        /** The source for a config or API value; V2L for anything else. */
        public static Source fromKey(String key) {
            if (SOCKET.key.equals(key)) return SOCKET;
            if (BOTH.key.equals(key)) return BOTH;
            return V2L;
        }

        /** True when this source needs the car on in Park: the tray socket, alone or with V2L. */
        public boolean carOn() {
            return this != V2L;
        }

        /** True when the config or API value names a source. */
        public static boolean isKey(Object value) {
            for (Source source : values()) {
                if (source.key.equals(value)) return true;
            }
            return false;
        }
    }

    /** Whether the car is in Park and stationary, as the movement guard sees it. */
    public enum Parked { YES, NO, UNKNOWN }

    /**
     * The Park reading from the movement guard: out of Park or moving is a firm no; Park counts
     * only with no block reason and a fresh confirmation; anything else is unknown.
     */
    public static Parked parked(String blockReason, boolean confirmedParked) {
        if ("not_park".equals(blockReason) || "moving".equals(blockReason)) return Parked.NO;
        if (blockReason == null && confirmedParked) return Parked.YES;
        return Parked.UNKNOWN;
    }

    /** Everything camp mode may switch off, in the order it does so and reports it. */
    public enum Item {
        HEADLIGHTS("headlights", false),
        DRL("drl", false),
        AMBIENT("ambient", true),
        READING("reading", true),
        WELCOME("welcome", false),
        SCREEN("screen", true),
        CLIMATE("climate", false);

        public final String key;
        /**
         * Lights up with the car off, on the 12 V battery: once V2L stops it stays off until the
         * car comes on, rather than being lit again in a parked car.
         */
        public final boolean lit;

        /** The item with its API and config key, and whether it lights up with the car off. */
        Item(String key, boolean lit) {
            this.key = key;
            this.lit = lit;
        }

        /** Whether the settings ask for this item to be switched off. */
        public boolean wanted(Settings settings) {
            switch (this) {
                case HEADLIGHTS:
                case DRL:
                    return settings.lightsOff;
                case AMBIENT:
                case READING:
                    return settings.interiorOff;
                case WELCOME:
                    return settings.welcomeOff;
                case SCREEN:
                    // Car off only: the display guard refuses a screen on outside Park.
                    return settings.screenOff && !settings.source.carOn();
                case CLIMATE:
                    return settings.climateOff && settings.source.carOn();
                default:
                    return false;
            }
        }

        /** The item for a JSON key, or null. */
        public static Item fromKey(String key) {
            for (Item item : values()) {
                if (item.key.equals(key)) return item;
            }
            return null;
        }
    }

    /** The car, the clock and the commands, as the policy needs them. */
    public interface Port {
        /** Wall clock, in milliseconds. */
        long now();
        /** The saved camp mode settings, read fresh each pass. */
        Settings settings();
        /** ON when any reading says the car is on; OFF only when confirmed off. */
        Acc acc();
        /** A fresh V2L reading. */
        V2l readV2l();
        /** Traction battery, 0 to 100, or null when it cannot be read or is stale. */
        Double socPercent();
        /** What is on right now. Called only when there is something to switch or put back. */
        Lights readLights();
        /** The headlight selector, 1 to 4. */
        boolean setHeadlightMode(int mode);
        /** Any item other than {@link Item#HEADLIGHTS} on or off. */
        boolean setItem(Item item, boolean on);
        /** {@code CHARGING_VTOL_SET} start, through the router: refused unless parked. */
        boolean startV2l();
        /** {@code CHARGING_VTOL_SET} stop, through the router: never blocked. */
        boolean stopV2l();
        /** Car on sources: saves camp mode as switched off, as the owner switching it off would. */
        boolean disarm();
        /** Waits between a write and its read back. */
        void sleep(long millis);
        /** One line in the daemon log. */
        void log(String message);

        /** The 12 V battery in volts as last read, or null when it cannot be read. */
        default Double auxVolts() {
            return null;
        }

        /** Socket and both sources: whether the car is in Park and stationary right now. */
        default Parked parked() {
            return Parked.UNKNOWN;
        }

        /** True during a hidden Service Mode visit: camp mode then changes nothing on the car. */
        default boolean serviceVisit() {
            return false;
        }

        /** Socket and both sources: tells the owner the battery fell below the floor. */
        default void alertBatteryFloor(int floorPercent, int socPercent) {
        }

        /**
         * Saves the state now, mid pass: called before each switch off is sent, so a daemon that
         * dies before the pass ends still knows to put it back.
         */
        default void persist() {
        }
    }

    /** The user's settings, read from the {@code vehicle} config section. */
    public static final class Settings {
        public static final String KEY_ENABLED = "campEnabled";
        public static final String KEY_LIGHTS_OFF = "campLightsOff";
        public static final String KEY_INTERIOR_OFF = "campInteriorOff";
        public static final String KEY_WELCOME_OFF = "campWelcomeOff";
        public static final String KEY_SCREEN_OFF = "campScreenOff";
        public static final String KEY_KEEP_V2L_ON = "campKeepV2lOn";
        public static final String KEY_MIN_SOC = "campMinSocPercent";
        public static final String KEY_SOURCE = "campSource";
        public static final String KEY_CLIMATE_OFF = "campClimateOff";
        public static final int MIN_SOC = 10;
        public static final int MAX_SOC = 90;
        public static final int DEFAULT_MIN_SOC = 25;

        public final boolean enabled;
        /** Headlight switch off and daytime running lights off. */
        public final boolean lightsOff;
        /** Ambient and reading lights off. */
        public final boolean interiorOff;
        public final boolean welcomeOff;
        public final boolean screenOff;
        public final boolean keepV2lOn;
        public final int minSocPercent;
        /** V2L with the car off, or the tray socket, alone or with V2L, with the car on. */
        public final Source source;
        /** Socket and both sources: switch the climate off. Off unless the owner chose it. */
        public final boolean climateOff;

        /** V2L settings as given, the battery floor held to 10 to 90. */
        public Settings(boolean enabled, boolean lightsOff, boolean interiorOff,
                        boolean welcomeOff, boolean screenOff, boolean keepV2lOn,
                        int minSocPercent) {
            this(enabled, lightsOff, interiorOff, welcomeOff, screenOff, keepV2lOn,
                    minSocPercent, Source.V2L, false);
        }

        /** Settings as given, the battery floor held to 10 to 90; a null source is V2L. */
        public Settings(boolean enabled, boolean lightsOff, boolean interiorOff,
                        boolean welcomeOff, boolean screenOff, boolean keepV2lOn,
                        int minSocPercent, Source source, boolean climateOff) {
            this.source = source != null ? source : Source.V2L;
            this.climateOff = climateOff;
            this.enabled = enabled;
            this.lightsOff = lightsOff;
            this.interiorOff = interiorOff;
            this.welcomeOff = welcomeOff;
            this.screenOff = screenOff;
            this.keepV2lOn = keepV2lOn;
            this.minSocPercent = Math.max(MIN_SOC, Math.min(MAX_SOC, minSocPercent));
        }

        /**
         * Settings from the vehicle section; off, with every switch off choice but the screen
         * and the climate, which camp mode cannot put back.
         */
        public static Settings from(JSONObject vehicle) {
            JSONObject v = vehicle == null ? new JSONObject() : vehicle;
            return new Settings(v.optBoolean(KEY_ENABLED, false),
                    v.optBoolean(KEY_LIGHTS_OFF, true),
                    v.optBoolean(KEY_INTERIOR_OFF, true),
                    v.optBoolean(KEY_WELCOME_OFF, true),
                    v.optBoolean(KEY_SCREEN_OFF, false),
                    v.optBoolean(KEY_KEEP_V2L_ON, true),
                    v.optInt(KEY_MIN_SOC, DEFAULT_MIN_SOC),
                    Source.fromKey(v.optString(KEY_SOURCE, Source.V2L.key)),
                    v.optBoolean(KEY_CLIMATE_OFF, false));
        }

        /** The settings as the API reports them. */
        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("enabled", enabled)
                    .put("lightsOff", lightsOff)
                    .put("interiorOff", interiorOff)
                    .put("welcomeOff", welcomeOff)
                    .put("screenOff", screenOff)
                    .put("keepV2lOn", keepV2lOn)
                    .put("minSocPercent", minSocPercent)
                    .put("source", source.key)
                    .put("climateOff", climateOff);
        }

        /**
         * The vehicle section patch for a settings request that may carry any subset of the
         * fields, or the reason it was refused. Unknown fields and loose types are refused.
         */
        public static Patch patchFrom(JSONObject request) {
            if (request == null) return Patch.fail("body must be a JSON object");
            JSONObject patch = new JSONObject();
            try {
                for (Iterator<String> keys = request.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    Object value = request.opt(key);
                    String configKey = booleanConfigKey(key);
                    if (configKey != null) {
                        if (!(value instanceof Boolean)) {
                            return Patch.fail(key + " must be true or false");
                        }
                        patch.put(configKey, value);
                    } else if ("minSocPercent".equals(key)) {
                        Integer percent = wholeNumber(value);
                        if (percent == null || percent < MIN_SOC || percent > MAX_SOC) {
                            return Patch.fail("minSocPercent must be a whole number from "
                                    + MIN_SOC + " to " + MAX_SOC);
                        }
                        patch.put(KEY_MIN_SOC, percent);
                    } else if ("source".equals(key)) {
                        if (!Source.isKey(value)) {
                            return Patch.fail("source must be v2l, socket or both");
                        }
                        patch.put(KEY_SOURCE, value);
                    } else {
                        return Patch.fail("unknown field: " + key);
                    }
                }
            } catch (JSONException impossible) {
                return Patch.fail("body must be a JSON object");
            }
            return Patch.ok(patch);
        }

        /** The config key for a boolean request field, or null when it is not one. */
        private static String booleanConfigKey(String requestKey) {
            switch (requestKey) {
                case "enabled": return KEY_ENABLED;
                case "lightsOff": return KEY_LIGHTS_OFF;
                case "interiorOff": return KEY_INTERIOR_OFF;
                case "welcomeOff": return KEY_WELCOME_OFF;
                case "screenOff": return KEY_SCREEN_OFF;
                case "keepV2lOn": return KEY_KEEP_V2L_ON;
                case "climateOff": return KEY_CLIMATE_OFF;
                default: return null;
            }
        }

        /** A JSON whole number that fits an int; strings, fractions and booleans give null. */
        private static Integer wholeNumber(Object raw) {
            if (raw instanceof Integer) return (Integer) raw;
            if (raw instanceof Long) {
                long value = (Long) raw;
                return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE
                        ? (int) value : null;
            }
            return null;
        }
    }

    /** A settings patch for the vehicle section, or why the request was refused. */
    public static final class Patch {
        public final JSONObject vehicle;
        public final String error;

        /** A patch, or the refusal. */
        private Patch(JSONObject vehicle, String error) {
            this.vehicle = vehicle;
            this.error = error;
        }

        /** An accepted patch. */
        static Patch ok(JSONObject vehicle) { return new Patch(vehicle, null); }

        /** A refused request. */
        static Patch fail(String error) { return new Patch(null, error); }
    }

    /** One V2L reading. */
    public static final class V2l {
        /** 0 to 3, or {@link #UNKNOWN}. */
        public final int state;
        /** Null when the gun state could not be read. */
        public final Boolean adapterConnected;
        /** Time left on the car's discharge timer, or null. */
        public final Long remainingMs;

        /** A reading; a state outside 0 to 3 becomes unknown. */
        public V2l(int state, Boolean adapterConnected, Long remainingMs) {
            this.state = state >= V2L_OFF && state <= V2L_STOPPING ? state : UNKNOWN;
            this.adapterConnected = adapterConnected;
            this.remainingMs = remainingMs;
        }

        /** Running, and the adapter not read as unplugged. */
        public boolean running() {
            return state == V2L_RUNNING && !Boolean.FALSE.equals(adapterConnected);
        }

        /** Off, or the adapter read as unplugged. */
        public boolean stopped() {
            return state == V2L_OFF || Boolean.FALSE.equals(adapterConnected);
        }

        /** Starting, running or stopping: worth a pass at the usual pace. */
        public boolean busy() {
            return state == V2L_STARTING || state == V2L_RUNNING || state == V2L_STOPPING;
        }

        /**
         * From the status JSON {@link V2lControl#status} builds: the state by name, the adapter
         * and the minutes left on the car's timer. Unknown when null.
         */
        public static V2l fromStatus(JSONObject status) {
            if (status == null) return new V2l(UNKNOWN, null, null);
            Object adapter = status.opt("adapterConnected");
            Object minutes = status.opt("remainingMinutes");
            return new V2l(stateFromName(status.opt("state")),
                    adapter instanceof Boolean ? (Boolean) adapter : null,
                    minutes instanceof Number ? ((Number) minutes).longValue() * 60_000L : null);
        }
    }

    /** The state for a name {@link V2lControlPolicy#stateName} gave, or {@link #UNKNOWN}. */
    public static int stateFromName(Object name) {
        for (int state = V2L_OFF; state <= V2L_STOPPING; state++) {
            if (V2lControlPolicy.stateName(state).equals(name)) return state;
        }
        return UNKNOWN;
    }

    /** What is on right now. Null means it could not be read. */
    public static final class Lights {
        /** The headlight selector, 1 to 4, or {@link #UNKNOWN}. */
        public final int headlightMode;
        /** Low beam lit, the fallback evidence when the selector cannot be read. */
        public final Boolean lowBeam;
        public final Boolean drl;
        public final Boolean ambient;
        public final Boolean reading;
        public final Boolean welcome;
        public final Boolean screen;
        /** The climate switched on, or null when unknown. */
        public final Boolean climate;

        /** A reading without the climate; a selector outside 1 to 4 becomes unknown. */
        public Lights(int headlightMode, Boolean lowBeam, Boolean drl, Boolean ambient,
                      Boolean reading, Boolean welcome, Boolean screen) {
            this(headlightMode, lowBeam, drl, ambient, reading, welcome, screen, null);
        }

        /** A reading; a selector outside 1 to 4 becomes unknown. */
        public Lights(int headlightMode, Boolean lowBeam, Boolean drl, Boolean ambient,
                      Boolean reading, Boolean welcome, Boolean screen, Boolean climate) {
            this.climate = climate;
            this.headlightMode = headlightMode >= HEADLIGHT_OFF
                    && headlightMode <= HEADLIGHT_LOW_BEAM ? headlightMode : UNKNOWN;
            this.lowBeam = lowBeam;
            this.drl = drl;
            this.ambient = ambient;
            this.reading = reading;
            this.welcome = welcome;
            this.screen = screen;
        }

        /** Nothing could be read. */
        public static Lights unknown() {
            return new Lights(UNKNOWN, null, null, null, null, null, null, null);
        }

        /**
         * Whether the item is on, or null when unknown. The headlights count as on whenever the
         * selector is anywhere but off; with no selector reading, a lit low beam says on.
         */
        public Boolean isOn(Item item) {
            switch (item) {
                case HEADLIGHTS:
                    if (headlightMode != UNKNOWN) return headlightMode != HEADLIGHT_OFF;
                    return lowBeam;
                case DRL: return drl;
                case AMBIENT: return ambient;
                case READING: return reading;
                case WELCOME: return welcome;
                case SCREEN: return screen;
                case CLIMATE: return climate;
                default: return null;
            }
        }
    }

    /** Persisted between passes and across daemon restarts. */
    static final class State {
        /** Items camp mode switched off, with what to put back (the headlight selector). */
        final Map<Item, Integer> saved = new EnumMap<>(Item.class);
        /** Items already looked at in this camp session. */
        final Set<Item> handled = EnumSet.noneOf(Item.class);
        boolean engaged;
        long notRunningSince;
        boolean userStopped;
        long userStoppedAt;
        int restartAttempts;
        long keepAliveAt;
        String keepAliveMethod;
        boolean keepAliveOk;
        String noteKey;
        String noteArg;
        /** The source of the session that switched things off. */
        Source source = Source.V2L;
        /** Socket source: the battery floor alert was sent and has not re-armed. */
        boolean floorAlerted;
        /** Both source: V2L was looked at this Park session, so it is not started again. */
        boolean v2lStartTried;
        /** Car on sources: the climate was looked at since camp mode was switched on. */
        boolean climateDone;
        /** Not persisted: they change every pass and only matter for minutes. */
        long lastRemainingMs = -1L;
        long lastRemainingAt;
        /** V2L source: since when nothing has needed watching, 0 while something does. */
        long idleSince;
        /** V2L source: the 12 V battery read low with V2L not running. */
        boolean auxLow;
        /**
         * The last pass that could read the ignition read it on; one that read it off clears
         * this, an unknown reading leaves it. The Park watch runs only while it is set.
         */
        boolean carSeenOn;

        /** The persisted form; the time left tracking is left out on purpose. */
        JSONObject toJson() throws JSONException {
            JSONObject saved = new JSONObject();
            for (Map.Entry<Item, Integer> entry : this.saved.entrySet()) {
                saved.put(entry.getKey().key, entry.getValue());
            }
            JSONArray handled = new JSONArray();
            for (Item item : this.handled) handled.put(item.key);
            JSONObject json = new JSONObject()
                    .put("saved", saved)
                    .put("handled", handled)
                    .put("engaged", engaged)
                    .put("notRunningSince", notRunningSince)
                    .put("userStopped", userStopped)
                    .put("userStoppedAt", userStoppedAt)
                    .put("restartAttempts", restartAttempts)
                    .put("keepAliveAt", keepAliveAt)
                    .put("keepAliveOk", keepAliveOk)
                    .put("source", source.key)
                    .put("floorAlerted", floorAlerted)
                    .put("v2lStartTried", v2lStartTried)
                    .put("climateDone", climateDone);
            if (keepAliveMethod != null) json.put("keepAliveMethod", keepAliveMethod);
            if (noteKey != null) json.put("noteKey", noteKey);
            if (noteArg != null) json.put("noteArg", noteArg);
            return json;
        }

        /** The state from its persisted form; empty when there is none. */
        static State from(JSONObject json) {
            State state = new State();
            if (json == null) return state;
            JSONObject saved = json.optJSONObject("saved");
            if (saved != null) {
                for (Iterator<String> keys = saved.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    Item item = Item.fromKey(key);
                    if (item != null) state.saved.put(item, saved.optInt(key, UNKNOWN));
                }
            }
            JSONArray handled = json.optJSONArray("handled");
            if (handled != null) {
                for (int i = 0; i < handled.length(); i++) {
                    Item item = Item.fromKey(handled.optString(i));
                    if (item != null) state.handled.add(item);
                }
            }
            state.engaged = json.optBoolean("engaged", false);
            state.notRunningSince = json.optLong("notRunningSince", 0L);
            state.userStopped = json.optBoolean("userStopped", false);
            state.userStoppedAt = json.optLong("userStoppedAt", 0L);
            state.restartAttempts = json.optInt("restartAttempts", 0);
            state.keepAliveAt = json.optLong("keepAliveAt", 0L);
            state.keepAliveOk = json.optBoolean("keepAliveOk", false);
            // A record from a build that also tried the timer is dropped: restart is the only one.
            String method = json.optString("keepAliveMethod", null);
            state.keepAliveMethod = METHOD_RESTART.equals(method) ? method : null;
            state.noteKey = json.optString("noteKey", null);
            state.noteArg = json.optString("noteArg", null);
            state.source = Source.fromKey(json.optString("source", Source.V2L.key));
            state.floorAlerted = json.optBoolean("floorAlerted", false);
            state.v2lStartTried = json.optBoolean("v2lStartTried", false);
            state.climateDone = json.optBoolean("climateDone", false);
            return state;
        }
    }

    /** What the API shows, published after every pass so a reader never waits for one. */
    private static final class View {
        final boolean active;
        final List<String> applied;
        final long keepAliveAt;
        final String keepAliveMethod;
        final boolean keepAliveOk;
        final String noteKey;
        final String noteArg;
        final boolean userStopped;
        final boolean watchingPark;
        final long nextPassMs;

        /**
         * A copy of what the API shows from the current state, and when the next pass is due.
         * Park is watched only once a pass has read the car on: with the car read off there is
         * no Park to watch, and the car coming on runs a pass. An unknown reading, such as a door
         * waking the head unit of a parked car, does not start it.
         */
        View(State state, long nextPassMs) {
            this.nextPassMs = nextPassMs;
            this.watchingPark = state.source.carOn() && !state.saved.isEmpty() && state.carSeenOn;
            this.active = state.engaged;
            this.applied = savedKeys(state);
            this.keepAliveAt = state.keepAliveAt;
            this.keepAliveMethod = state.keepAliveMethod;
            this.keepAliveOk = state.keepAliveOk;
            this.noteKey = state.noteKey;
            this.noteArg = state.noteArg;
            this.userStopped = state.userStopped;
        }
    }

    private final State state;
    private volatile View view;
    /**
     * A stop by the owner, taken in at the next pass: the time it was asked for, {@link
     * #CLEAR_USER_STOP} when the owner asked for V2L again, 0 when nothing is waiting.
     */
    private final java.util.concurrent.atomic.AtomicLong userStopRequestAt =
            new java.util.concurrent.atomic.AtomicLong();
    /** The car or the owner did something: the next pass starts the idle clock again. */
    private final java.util.concurrent.atomic.AtomicBoolean wakeRequested =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** What the last pass saw, for {@link #nextPass}. */
    private boolean passEnabled;
    private Source passSource = Source.V2L;
    private Acc passAcc = Acc.UNKNOWN;
    private boolean passV2lBusy;
    private boolean passVisit;

    /** A fresh policy with nothing saved. */
    public CampModePolicy() {
        this(null);
    }

    /** A policy that carries on from a persisted state, as {@link #stateJson} wrote it. */
    public CampModePolicy(JSONObject persisted) {
        this.state = State.from(persisted);
        this.view = new View(state, LOOP_MS);
    }

    /**
     * The state to persist; it changes only on real transitions, not every pass. Waits for a
     * pass in progress, so call it from the loop thread.
     */
    public synchronized JSONObject stateJson() {
        try {
            JSONObject json = state.toJson();
            long requested = userStopRequestAt.get();
            if (requested == CLEAR_USER_STOP) {
                json.put("userStopped", false).put("userStoppedAt", 0L);
            } else if (requested != 0L) {
                json.put("userStopped", true).put("userStoppedAt", requested);
            }
            return json;
        } catch (JSONException impossible) {
            return new JSONObject();
        }
    }

    /**
     * True while camp mode is in effect: V2L running with the car off, or the socket or both
     * source with the car on in Park.
     */
    public boolean active() {
        return view.active;
    }

    /**
     * True while a car on source still has something to put back and the last pass that could
     * read the ignition read it on, engaged or not, so the car leaving Park is caught between
     * passes even after a restore that failed. It starts only after a pass that read the car on,
     * and stops at one that reads it off.
     */
    public boolean watchingPark() {
        return view.watchingPark;
    }

    /**
     * Park watch: how long to wait before it runs another pass while Park is still not
     * confirmed, after {@code passesInARow} passes it already ran for that. The first runs at
     * once. Each pass puts back everything it can, so the ones after it only retry what failed:
     * the wait doubles from {@code checkMs} up to {@link #PARK_WATCH_MAX_WAIT_MS}.
     */
    public static long parkWatchWaitMs(int passesInARow, long checkMs) {
        if (passesInARow <= 0) return 0L;
        long wait = checkMs;
        for (int i = 1; i < passesInARow && wait < PARK_WATCH_MAX_WAIT_MS; i++) wait *= 2;
        return Math.min(wait, PARK_WATCH_MAX_WAIT_MS);
    }

    /**
     * How long until the next pass is due, or {@link #NO_PASS} when nothing needs one until the
     * car or the owner wakes camp mode ({@link #noteWake}).
     */
    public long nextPassMs() {
        return view.nextPassMs;
    }

    /**
     * Whether a V2L command sent through OverDrive is the owner stopping V2L, which camp mode
     * then leaves stopped. Only with camp mode switched on, only a stop, and only one the car
     * took: a refused or failed stop leaves V2L running, so nothing changes.
     */
    public static boolean ownerStopped(boolean campEnabled, boolean start, boolean accepted) {
        return campEnabled && !start && accepted;
    }

    /**
     * The car switched on or off, the owner saved camp settings or used the V2L switch: the next
     * pass runs at the usual pace again and takes a fresh look at the 12 V battery.
     */
    public void noteWake() {
        wakeRequested.set(true);
    }

    /** Keys of what camp mode switched off and will put back, in item order. */
    public List<String> applied() {
        return new ArrayList<>(view.applied);
    }

    /** The last keep alive as the API reports it, or null when none has happened. */
    public JSONObject lastKeepAliveJson() {
        View current = view;
        if (current.keepAliveAt <= 0L || current.keepAliveMethod == null) return null;
        try {
            return new JSONObject()
                    .put("at", current.keepAliveAt)
                    .put("method", current.keepAliveMethod)
                    .put("ok", current.keepAliveOk);
        } catch (JSONException impossible) {
            return null;
        }
    }

    /** Message key of the last refusal or error, or null. */
    public String noteKey() {
        return view.noteKey;
    }

    /** The note's one argument, or null. */
    public String noteArg() {
        return view.noteArg;
    }

    /** True while V2L must not be started again because the owner stopped it. */
    public boolean userStopped() {
        long requested = userStopRequestAt.get();
        if (requested == CLEAR_USER_STOP) return false;
        return requested != 0L || view.userStopped;
    }

    /**
     * The owner stopped V2L, or switched camp mode off: no restart until V2L is seen running
     * again, counted from {@link #NOT_RUNNING_GRACE_MS} after this so a slow stop does not clear
     * it. Never waits for a pass in progress; the pass takes it in before it starts V2L.
     */
    public void noteUserStop(long now) {
        userStopRequestAt.set(now > 0L ? now : 1L);
    }

    /**
     * The owner asked for V2L again (camp mode switched on with the both source): an earlier
     * owner stop no longer holds. Taken in at the next pass, like {@link #noteUserStop}.
     */
    public void clearUserStop() {
        userStopRequestAt.set(CLEAR_USER_STOP);
    }

    /** Keys of the saved items that light up, which wait for the car to come on. */
    private static List<String> heldKeys(State state) {
        List<String> keys = new ArrayList<>();
        for (Item item : Item.values()) {
            if (item.lit && state.saved.containsKey(item)) keys.add(item.key);
        }
        return keys;
    }

    /** Takes in a waiting owner stop, or a waiting clear. */
    private void takeUserStop() {
        long requested = userStopRequestAt.getAndSet(0L);
        if (requested == CLEAR_USER_STOP) {
            state.userStopped = false;
            state.userStoppedAt = 0L;
        } else if (requested != 0L) {
            state.userStopped = true;
            state.userStoppedAt = requested;
        }
    }

    /** Keys of the saved items, in item order. */
    private static List<String> savedKeys(State state) {
        List<String> keys = new ArrayList<>();
        for (Item item : Item.values()) {
            if (state.saved.containsKey(item)) keys.add(item.key);
        }
        return java.util.Collections.unmodifiableList(keys);
    }

    /** One pass of the rules in the class comment, then publishes what the API shows. */
    public synchronized void tick(Port port) {
        long next = LOOP_MS;
        try {
            takeUserStop();
            if (wakeRequested.getAndSet(false)) {
                state.idleSince = 0L;
                state.auxLow = false;
            }
            passAcc = Acc.UNKNOWN;
            passV2lBusy = false;
            passVisit = false;
            pass(port);
            next = nextPass(port.now());
        } finally {
            if (passAcc == Acc.ON) {
                state.carSeenOn = true;
            } else if (passAcc == Acc.OFF) {
                state.carSeenOn = false;
            }
            view = new View(state, next);
        }
    }

    /**
     * How long until the next pass. Every {@link #LOOP_MS} while camp mode is in effect, V2L is
     * running or changing, or something is still to put back with the car on. With the car not
     * on and V2L not running the passes thin out, even with something still to put back: the car
     * coming on runs a pass at once and puts it all back. A car on source waits for Park every
     * {@link #LOOP_MS} with the car on, and every {@link #IDLE_LOOP_MS} otherwise. The V2L
     * source runs every {@link #LOOP_MS} for {@link #IDLE_AFTER_MS} after the last wake, then
     * every {@link #IDLE_LOOP_MS}, and after {@link #LONG_IDLE_AFTER_MS} every
     * {@link #LONG_IDLE_LOOP_MS}; with the car on and nothing to put back its pass reads nothing
     * from the car, and the car switching off runs one at once, so {@link #IDLE_LOOP_MS} is only
     * a backstop. {@link #NO_PASS} with camp mode off, with the 12 V battery low, and during a
     * hidden visit once everything is back: its end wakes camp mode.
     */
    private long nextPass(long now) {
        boolean quiet = passAcc != Acc.ON && !passV2lBusy;
        if (state.engaged || passV2lBusy || (!state.saved.isEmpty() && !quiet)) {
            state.idleSince = 0L;
            return LOOP_MS;
        }
        if (!passEnabled) return NO_PASS;
        if (passVisit) return state.saved.isEmpty() ? NO_PASS : IDLE_LOOP_MS;
        // A car on source waits for Park with the car on; otherwise the car coming on runs a pass.
        if (passSource.carOn()) return passAcc == Acc.ON ? LOOP_MS : IDLE_LOOP_MS;
        if (state.auxLow) return NO_PASS;
        if (passAcc == Acc.ON) {
            state.idleSince = 0L;
            return IDLE_LOOP_MS;
        }
        if (state.idleSince == 0L) state.idleSince = now;
        long idle = now - state.idleSince;
        if (idle < IDLE_AFTER_MS) return LOOP_MS;
        return idle < LONG_IDLE_AFTER_MS ? IDLE_LOOP_MS : LONG_IDLE_LOOP_MS;
    }

    /** The rules themselves; {@link #tick} wraps them. */
    private void pass(Port port) {
        Settings settings = port.settings();
        passEnabled = settings.enabled;
        passSource = settings.source;
        // Switched on again: the note on why it switched itself off is done with.
        if (settings.enabled && (NOTE_CAR_OFF_DISARMED.equals(state.noteKey)
                || NOTE_DISARM_FAILED.equals(state.noteKey))) {
            note(null, null);
        }
        // A new arming may switch the climate off once again.
        if (!settings.enabled) state.climateDone = false;
        if (!settings.enabled && state.saved.isEmpty()) {
            disengage(port, "camp mode is off");
            return;
        }
        LazyLights lights = new LazyLights(port);
        if (port.serviceVisit()) {
            passVisit = true;
            Acc acc = port.acc();
            passAcc = acc;
            if (!state.saved.isEmpty()) {
                port.log("camp: a service visit is on, putting back " + savedKeys(state));
            }
            restoreAll(port, lights, acc, false);
            disengage(port, "a service visit is on");
            return;
        }
        if (!state.saved.isEmpty() && state.source.carOn() != settings.source.carOn()) {
            port.log("camp: power source is now " + settings.source.key + ", putting back "
                    + savedKeys(state));
            Acc acc = port.acc();
            passAcc = acc;
            restoreAll(port, lights, acc, false);
            disengage(port, "the power source changed");
            if (!state.saved.isEmpty()) return;
        }
        if (settings.source.carOn()) {
            socketPass(port, settings, lights);
            return;
        }
        Acc acc = port.acc();
        passAcc = acc;
        if (acc == Acc.ON) {
            if (!state.saved.isEmpty()) {
                port.log("camp: the car is on, putting back " + savedKeys(state));
            }
            restoreAll(port, lights, Acc.ON, false);
            disengage(port, "the car is on");
            state.notRunningSince = 0L;
            state.auxLow = false;
            if (NOTE_AUX_LOW.equals(state.noteKey)) note(null, null);
            return;
        }
        if (!settings.enabled) {
            port.log("camp: camp mode is off, putting back " + savedKeys(state));
            restoreAll(port, lights, acc, false);
            disengage(port, "camp mode is off");
            return;
        }
        long now = port.now();
        V2l v2l = track(port.readV2l(), now);
        if (auxLow(port, acc, v2l)) return;
        if (acc == Acc.OFF) v2l = keepAlive(port, settings, v2l, now);
        passV2lBusy = v2l.busy();
        if (v2l.running()) {
            if (acc == Acc.OFF) engage(port, settings, lights, acc);
        } else if (state.notRunningSince != 0L
                && port.now() - state.notRunningSince >= NOT_RUNNING_GRACE_MS) {
            if (state.engaged && !state.saved.isEmpty()) {
                List<String> held = heldKeys(state);
                port.log("camp: V2L stopped, putting back " + savedKeys(state)
                        + (held.isEmpty() ? "" : ", " + held + " stay off until the car is on"));
            }
            restoreAll(port, lights, acc, true);
            disengage(port, "V2L stopped");
        }
    }

    /**
     * V2L source: with V2L not running and camp mode not in effect, a 12 V battery below
     * {@link #MIN_AUX_VOLTS} ends the passes, so a parked car is not read again until it comes on
     * or the owner wakes camp mode. That holds with something still to put back too, once the
     * car reads off: the car coming on puts it back. While V2L runs the car keeps the 12 V
     * battery charged itself, so it is not looked at then. A battery that cannot be read stops
     * nothing: the idle passes are far apart already.
     */
    private boolean auxLow(Port port, Acc acc, V2l v2l) {
        boolean idle = !state.engaged && !v2l.busy()
                && (state.saved.isEmpty() || acc == Acc.OFF);
        Double volts = idle ? port.auxVolts() : null;
        if (volts == null || volts >= MIN_AUX_VOLTS) {
            state.auxLow = false;
            if (NOTE_AUX_LOW.equals(state.noteKey)) note(null, null);
            return false;
        }
        if (!state.auxLow) {
            port.log("camp: the 12 V battery is at " + Math.round(volts * 10d) / 10d
                    + " V with V2L not running, no more passes until the car comes on");
        }
        state.auxLow = true;
        note(NOTE_AUX_LOW, null);
        return true;
    }

    // ── Socket source ───────────────────────────────────────────────────

    /**
     * The socket and both sources' rules: camp mode only while the car is on and confirmed in
     * Park and stationary. Anything else puts everything back at once: out of Park, moving, the
     * car off, camp mode off, or an ignition or Park reading that cannot be confirmed. The car
     * confirmed off also switches camp mode itself off. The both source then looks after V2L too.
     */
    private void socketPass(Port port, Settings settings, LazyLights lights) {
        Acc acc = port.acc();
        passAcc = acc;
        if (!settings.enabled) {
            if (!state.saved.isEmpty()) {
                port.log("camp: camp mode is off, putting back " + savedKeys(state));
            }
            restoreAll(port, lights, acc, false);
            disengage(port, "camp mode is off");
            return;
        }
        if (acc == Acc.OFF) {
            if (!state.saved.isEmpty()) {
                port.log("camp: the car is off, putting back " + savedKeys(state));
            }
            restoreAll(port, lights, acc, false);
            disengage(port, "the car is off");
            disarm(port, settings);
            return;
        }
        Parked parked = port.parked();
        if (acc != Acc.ON || parked != Parked.YES) {
            // Not confirmed on and in Park: everything goes back now, never after a wait. A
            // reading that cannot be confirmed counts the same as the car leaving Park.
            boolean left = parked == Parked.NO;
            String why = left ? "the car left Park" : "Park is not confirmed";
            if (!state.saved.isEmpty()) {
                port.log("camp: " + why + ", putting back " + savedKeys(state));
            }
            if (!left) {
                note(NOTE_PARK_UNKNOWN, null);
            } else if (NOTE_PARK_UNKNOWN.equals(state.noteKey)) {
                note(null, null);
            }
            restoreAll(port, lights, acc, false);
            disengage(port, why);
            return;
        }
        long now = port.now();
        if (NOTE_PARK_UNKNOWN.equals(state.noteKey)) note(null, null);
        checkFloor(port, settings);
        if (!engage(port, settings, lights, acc)) return;
        if (settings.source == Source.BOTH) bothV2l(port, settings, now);
    }

    /**
     * Car on sources, car confirmed off: camp mode switches itself off, so a later remote climate
     * start in Park finds it off and the owner arms it again with the car on. Tried again every
     * pass until the save takes.
     */
    private void disarm(Port port, Settings settings) {
        state.floorAlerted = false;
        state.climateDone = false;
        if (port.disarm()) {
            port.log("camp: the car is off, camp mode switched itself off (" + settings.source.key
                    + ")");
            note(NOTE_CAR_OFF_DISARMED, null);
        } else {
            port.log("camp: the car is off, but camp mode could not switch itself off");
            note(NOTE_DISARM_FAILED, null);
        }
    }

    /**
     * Both source, car on in Park: V2L is started once this Park session when it is off, then
     * kept going by the keep alive. Once looked at, V2L that stops is left stopped with a note,
     * until the next Park. Never after the owner stopped it, never without the adapter plugged
     * in, never below the battery floor, and an unknown or changing V2L reading waits.
     */
    private void bothV2l(Port port, Settings settings, long now) {
        V2l v2l = track(port.readV2l(), now);
        if (v2l.running()) {
            state.v2lStartTried = true;
            if (NOTE_BOTH_V2L_OFF.equals(state.noteKey)) note(null, null);
            keepAlive(port, settings, v2l, now);
            return;
        }
        if (v2l.state != V2L_OFF) return;
        if (state.v2lStartTried) {
            v2l = keepAlive(port, settings, v2l, now);
            if (!v2l.running() && state.noteKey == null) note(NOTE_BOTH_V2L_OFF, null);
            return;
        }
        takeUserStop();
        if (state.userStopped) {
            state.v2lStartTried = true;
            port.log("camp: V2L was stopped by the owner, not starting it");
            note(NOTE_BOTH_V2L_OFF, null);
            return;
        }
        if (!Boolean.TRUE.equals(v2l.adapterConnected)) {
            note(NOTE_ADAPTER_UNKNOWN, null);
            return;
        }
        if (socRefused(port, settings)) return;
        state.v2lStartTried = true;
        port.log("camp: the car is in Park, starting V2L");
        V2l started = restart(port, now, false);
        if (!started.running()) note(NOTE_BOTH_V2L_OFF, null);
    }

    /**
     * Socket source: below the floor, a note and one alert. The alert arms again once the battery
     * is {@link #FLOOR_ALERT_RESET_POINTS} above the floor. An unknown battery says nothing.
     */
    private void checkFloor(Port port, Settings settings) {
        Double soc = port.socPercent();
        if (soc == null) return;
        if (soc < settings.minSocPercent) {
            note(NOTE_SOCKET_SOC_LOW, String.valueOf(settings.minSocPercent));
            if (!state.floorAlerted) {
                state.floorAlerted = true;
                int percent = (int) Math.round(soc);
                port.log("camp: battery " + percent + "% is below the floor of "
                        + settings.minSocPercent + "%");
                port.alertBatteryFloor(settings.minSocPercent, percent);
            }
        } else if (soc >= settings.minSocPercent + FLOOR_ALERT_RESET_POINTS) {
            state.floorAlerted = false;
            if (NOTE_SOCKET_SOC_LOW.equals(state.noteKey)) note(null, null);
        }
    }

    // ── Running state ───────────────────────────────────────────────────

    /** Notes when V2L started and stopped, and the time left while it runs. */
    private V2l track(V2l v2l, long now) {
        if (v2l.running()) {
            state.notRunningSince = 0L;
            state.restartAttempts = 0;
            if (state.userStopped && now - state.userStoppedAt >= NOT_RUNNING_GRACE_MS) {
                state.userStopped = false;
            }
            if (v2l.remainingMs != null) {
                state.lastRemainingMs = v2l.remainingMs;
                state.lastRemainingAt = now;
            }
        } else if (v2l.stopped() && state.notRunningSince == 0L) {
            state.notRunningSince = now;
        }
        return v2l;
    }

    /** Session over: the next V2L run looks at every item again. */
    private void disengage(Port port, String why) {
        if (state.engaged) port.log("camp: camp mode no longer in effect (" + why + ")");
        state.engaged = false;
        state.handled.clear();
        state.v2lStartTried = false;
    }

    // ── Lights ──────────────────────────────────────────────────────────

    /**
     * Switches off each chosen item that is on, once per session; puts back unchosen ones. Each
     * item is saved, and the state written, before its switch off is sent: a daemon that dies
     * mid pass, or a switch off that timed out but took, still gets it put back, and putting back
     * skips what reads as on. The climate is looked at once per arming. A car on source checks
     * Park again before each switch off, as each write can take seconds on DiLink 5: once Park is
     * no longer confirmed, everything goes back from a fresh reading, camp mode disengages and
     * this returns false.
     */
    private boolean engage(Port port, Settings settings, LazyLights lights, Acc acc) {
        if (!state.engaged) {
            state.engaged = true;
            port.log(settings.source.carOn()
                    ? "camp: the car is on in Park, camp mode in effect (" + settings.source.key + ")"
                    : "camp: V2L is running with the car off, camp mode in effect");
        }
        state.source = settings.source;
        for (Item item : Item.values()) {
            if (!item.wanted(settings)) {
                if (state.saved.containsKey(item)) restore(port, lights, item, acc);
                state.handled.remove(item);
                continue;
            }
            if (state.handled.contains(item)) continue;
            if (item == Item.CLIMATE && state.climateDone) continue;
            Boolean on = lights.get().isOn(item);
            if (on == null) continue;
            state.handled.add(item);
            if (!on) {
                if (item == Item.CLIMATE) state.climateDone = true;
                continue;
            }
            if (settings.source.carOn() && !confirmedInPark(port)) {
                port.log("camp: Park is no longer confirmed while switching off, putting back "
                        + savedKeys(state));
                restoreAll(port, new LazyLights(port), port.acc(), false);
                disengage(port, "Park is no longer confirmed");
                return false;
            }
            if (item == Item.CLIMATE) state.climateDone = true;
            int prior = item == Item.HEADLIGHTS ? lights.get().headlightMode : 1;
            state.saved.put(item, prior);
            port.persist();
            boolean switched = item == Item.HEADLIGHTS
                    ? port.setHeadlightMode(HEADLIGHT_OFF) : port.setItem(item, false);
            if (switched) {
                port.log("camp: switched off " + item.key
                        + (item == Item.HEADLIGHTS ? " (selector was " + modeName(prior) + ")" : ""));
            } else {
                note(NOTE_SWITCH_OFF_FAILED, null);
                port.log("camp: could not switch off " + item.key
                        + ", kept in case it took; putting back checks it");
            }
        }
        return true;
    }

    /** Car on sources: the car confirmed on and in Park right now. */
    private static boolean confirmedInPark(Port port) {
        return port.acc() == Acc.ON && port.parked() == Parked.YES;
    }

    /**
     * Puts back every saved item. With {@code holdLit}, what lights up ({@link Item#lit}) stays
     * off until the car comes on.
     */
    private void restoreAll(Port port, LazyLights lights, Acc acc, boolean holdLit) {
        for (Item item : Item.values()) {
            if (!state.saved.containsKey(item) || (holdLit && item.lit)) continue;
            restore(port, lights, item, acc);
        }
    }

    /**
     * Puts one item back as it was. Something already put back by someone else is left alone.
     * The headlight selector goes back to its saved position, or AUTO when that is unknown, and
     * stays saved until a reading with the car on shows it is not off: a write the car took with
     * the car off is no proof it holds. A selector that cannot be read is left until the car is
     * on, and then taken on the write, as there is nothing else to go by.
     */
    private void restore(Port port, LazyLights lights, Item item, Acc acc) {
        if (item == Item.CLIMATE) {
            state.saved.remove(item);
            port.log("camp: climate left off");
            return;
        }
        Integer prior = state.saved.get(item);
        boolean done;
        if (item == Item.HEADLIGHTS) {
            int mode = lights.get().headlightMode;
            if (mode != UNKNOWN && mode != HEADLIGHT_OFF) {
                if (acc == Acc.ON) {
                    state.saved.remove(item);
                    port.log("camp: headlight selector reads " + modeName(mode)
                            + " with the car on, put back");
                }
                return;
            }
            if (mode == UNKNOWN && acc != Acc.ON) return;
            int target = restoreMode(prior != null ? prior : UNKNOWN);
            if (port.setHeadlightMode(target)) {
                if (mode == UNKNOWN) {
                    state.saved.remove(item);
                    port.log("camp: headlight selector back to " + modeName(target)
                            + " (it cannot be read)");
                } else {
                    port.log("camp: headlight selector back to " + modeName(target)
                            + ", kept until a reading with the car on shows it");
                }
                return;
            }
            done = false;
        } else {
            if (Boolean.TRUE.equals(lights.get().isOn(item))) {
                state.saved.remove(item);
                port.log("camp: " + item.key + " already back on, left alone");
                return;
            }
            done = port.setItem(item, true);
            if (done) port.log("camp: switched " + item.key + " back on");
        }
        if (done) {
            state.saved.remove(item);
        } else {
            note(NOTE_RESTORE_FAILED, null);
            port.log("camp: could not put back " + item.key + ", trying again next pass");
        }
    }

    /** The saved selector position to put back; AUTO when it was not known. */
    static int restoreMode(int saved) {
        return saved == HEADLIGHT_AUTO || saved == HEADLIGHT_PARKING || saved == HEADLIGHT_LOW_BEAM
                ? saved : HEADLIGHT_AUTO;
    }

    // ── Keep alive ──────────────────────────────────────────────────────

    /**
     * A stop and start near the end of the car's timer, which the car answers with a fresh five
     * hours; or a start when the timer ran out unseen. The car ignores a longer timer, so this is
     * the only keep alive.
     */
    private V2l keepAlive(Port port, Settings settings, V2l v2l, long now) {
        if (!settings.keepV2lOn) return v2l;
        if (v2l.running() && v2l.remainingMs != null) {
            if (v2l.remainingMs > RESTART_AT_MS) return v2l;
            if (socRefused(port, settings)) return v2l;
            port.log("camp: V2L has " + minutes(v2l.remainingMs) + " min left, restarting it");
            return restart(port, now, true);
        }
        if (v2l.state == V2L_OFF && ranOutBetweenPasses(now)) {
            takeUserStop();
            if (state.userStopped) return v2l;
            if (!Boolean.TRUE.equals(v2l.adapterConnected)) {
                note(NOTE_ADAPTER_UNKNOWN, null);
                return v2l;
            }
            if (socRefused(port, settings)) return v2l;
            if (state.restartAttempts >= MAX_RESTART_ATTEMPTS) {
                note(NOTE_RESTART_LIMIT, null);
                return v2l;
            }
            port.log("camp: V2L ran out its timer, starting it again");
            return restart(port, now, false);
        }
        return v2l;
    }

    /** True when the last time left seen was nearly nothing, and recently. */
    private boolean ranOutBetweenPasses(long now) {
        return state.lastRemainingMs >= 0L && state.lastRemainingMs <= RAN_OUT_MS
                && now - state.lastRemainingAt <= RAN_OUT_RECENT_MS;
    }

    /** Below the battery floor, or no battery reading: leave V2L to stop. */
    private boolean socRefused(Port port, Settings settings) {
        Double soc = port.socPercent();
        if (soc == null) {
            note(NOTE_SOC_UNKNOWN, null);
            return true;
        }
        if (soc < settings.minSocPercent) {
            note(NOTE_SOC_LOW, String.valueOf(settings.minSocPercent));
            return true;
        }
        return false;
    }

    /** Stop (when asked), wait for off, start, wait for running. Records the outcome. */
    private V2l restart(Port port, long now, boolean stopFirst) {
        state.restartAttempts++;
        if (stopFirst) {
            watchParkWhileBusy(port);
            V2l stopped = port.stopV2l() ? waitFor(port, V2L_OFF) : port.readV2l();
            if (stopped.state != V2L_OFF) {
                recordKeepAlive(now, METHOD_RESTART, false);
                note(NOTE_RESTART_FAILED, null);
                port.log("camp: V2L did not stop for the restart");
                return stopped;
            }
        }
        watchParkWhileBusy(port);
        // The owner may have stopped V2L while camp mode was cycling it.
        takeUserStop();
        if (state.userStopped) {
            port.log("camp: V2L stopped by the owner during the restart, left off");
            return port.readV2l();
        }
        V2l started = port.startV2l() ? waitFor(port, V2L_RUNNING) : port.readV2l();
        boolean ok = started.running();
        recordKeepAlive(now, METHOD_RESTART, ok);
        if (ok) {
            state.notRunningSince = 0L;
            state.restartAttempts = 0;
            if (started.remainingMs != null) {
                state.lastRemainingMs = started.remainingMs;
                state.lastRemainingAt = port.now();
            }
            port.log("camp: V2L running again"
                    + (started.remainingMs != null ? ", " + minutes(started.remainingMs)
                    + " min left" : ""));
        } else {
            note(NOTE_RESTART_FAILED, null);
            port.log("camp: V2L did not come back on (state " + started.state + ")");
        }
        return started;
    }

    /**
     * Polls until V2L reads {@code wanted} or {@link #WAIT_MS} passes; the last reading. A car on
     * source keeps watching Park between polls, as this wait holds up every other pass.
     */
    private V2l waitFor(Port port, int wanted) {
        long deadline = port.now() + WAIT_MS;
        V2l reading = port.readV2l();
        while (reading.state != wanted && port.now() < deadline) {
            watchParkWhileBusy(port);
            port.sleep(POLL_MS);
            reading = port.readV2l();
        }
        return reading;
    }

    /**
     * Car on sources, during a V2L restart: that can hold a pass for about half a minute, with
     * no other pass and no Park check able to run. So the restart itself looks at Park before
     * each command and between polls, and puts everything back the moment the car is not
     * confirmed on and in Park.
     */
    private void watchParkWhileBusy(Port port) {
        if (!state.source.carOn() || state.saved.isEmpty()) return;
        Acc acc = port.acc();
        if (acc == Acc.ON && port.parked() == Parked.YES) return;
        port.log("camp: Park is no longer confirmed during the V2L restart, putting back "
                + savedKeys(state));
        restoreAll(port, new LazyLights(port), acc, false);
    }

    /** Records a keep alive; a good one clears the note. */
    private void recordKeepAlive(long now, String method, boolean ok) {
        state.keepAliveAt = now;
        state.keepAliveMethod = method;
        state.keepAliveOk = ok;
        if (ok) {
            state.noteKey = null;
            state.noteArg = null;
        }
    }

    /** Keeps the last refusal or error for the API. */
    private void note(String key, String arg) {
        state.noteKey = key;
        state.noteArg = arg;
    }

    // ── Log helpers ─────────────────────────────────────────────────────

    /** Whole minutes, for the log. */
    private static long minutes(long millis) {
        return millis / 60_000L;
    }

    /** The selector position in words, for the log. */
    private static String modeName(int mode) {
        switch (mode) {
            case HEADLIGHT_OFF: return "off";
            case HEADLIGHT_AUTO: return "auto";
            case HEADLIGHT_PARKING: return "parking";
            case HEADLIGHT_LOW_BEAM: return "low beam";
            default: return "unknown";
        }
    }

    /** Reads the lights at most once a pass, and only when something needs them. */
    private static final class LazyLights {
        private final Port port;
        private Lights value;

        /** Reads nothing until asked. */
        LazyLights(Port port) {
            this.port = port;
        }

        /** The lights, read on first use in this pass. */
        Lights get() {
            if (value == null) {
                Lights read = port.readLights();
                value = read != null ? read : Lights.unknown();
            }
            return value;
        }
    }
}
