package com.overdrive.rails.widgets;

/** Names and numbers of core's "widgets" rails extension ({@link IRailsWidgets}). */
public final class WidgetsContract {
    private WidgetsContract() {}

    /** The extension's RailsExtensions name. */
    public static final String EXTENSION = "widgets";

    /**
     * This contract's version; sections and actions are only ever added. 2 (lv2-weather): the weather section
     * (WidgetsState.SECTION_WEATHER) and {@link #INTEREST_WEATHER}. 3 (lv2-aqi): {@link #INTEREST_AIR}. 4: the dashcam
     * recording (WidgetsState.SECTION_RECORDING, {@link #ACTION_RECORDING_MODE}, {@link #ACTION_STATUS_OVERLAY}).
     * 5 (lv2-widgetkeys): the Widget Builder readings the launcher's own vehicle model lacks
     * (WidgetsState.SECTION_SIGNALS), asked for by group ({@link #INTEREST_SIGNALS}). 6 (lv2-power):
     * {@link #INTEREST_POWER}. 7 (lv2-conn): the home's Connections dropdown, which switches the head unit's radios
     * through core ({@link #ACTION_RADIO}) and shows the joined Wi-Fi network core names for it
     * (WidgetsState.SECTION_CONNECTIONS, {@link #INTEREST_CONNECTIONS}). 8 (car values): the Home's Car value and Car
     * control tiles: the car values core reads asked for by key (IRailsWidgets.setValueKeys, WidgetsState.SECTION_VALUES),
     * this car's controls (IRailsWidgets.controlsJson) and their run (IRailsWidgets.runControl). 9 (audiosrc): the car's
     * audio sources and the one playing (WidgetsState.SECTION_AUDIO, {@link #INTEREST_AUDIO}, {@link #INTEREST_AUDIO_PICKER})
     * and the switch between them ({@link #ACTION_AUDIO_SOURCE}). 10 (updnotice): the newer OverDrive release core offers
     * for the home's update notice and its install's progress (WidgetsState.SECTION_UPDATE), and the install itself
     * ({@link #ACTION_UPDATE}). 11 (climate-vents): {@link #INTEREST_AIR_VENTS}. 12 (lights): {@link #INTEREST_LIGHTS}.
     */
    public static final int VERSION = 12;

    // ── Interest: what the launcher shows, so core reads those parts more often ──────────────────────────────────
    /** The charging screen is up: the session's figures every few seconds. */
    public static final int INTEREST_CHARGING = 1;
    /** A trip card is up. */
    public static final int INTEREST_TRIP = 1 << 1;
    /**
     * lv2-weather: a weather card is in sight. Only then does core refresh the forecast for the home (every 20 min, or
     * after a 5 km move); a head unit that is idle, or parked overnight with the card out of sight, asks nothing for it.
     */
    public static final int INTEREST_WEATHER = 1 << 2;
    /**
     * lv2-aqi: with {@link #INTEREST_WEATHER}, the weather card shows the air quality (the owner hasn't hidden it), so
     * core refreshes that too, hourly. Without it core asks Open-Meteo for no air quality for the card. A client older
     * than version 3 never sends it: its weather card always showed the air quality ({@link #interestOf}).
     */
    public static final int INTEREST_AIR = 1 << 3;

    /**
     * lv2-aqi: what a client that attached with {@code clientVersion} asks for with {@code interest}: as sent, except
     * that a client older than version 3, which can't send {@link #INTEREST_AIR}, gets the air quality with its weather.
     */
    public static int interestOf(int clientVersion, int interest) {
        if (clientVersion < 3 && (interest & INTEREST_WEATHER) != 0) return interest | INTEREST_AIR;
        return interest;
    }

    // ── lv2-widgetkeys: Widget Builder readings the launcher can't make itself (version 5) ───────────────────────
    // A launcher's Widget Builder widgets read the builder's catalog (CustomSignals). The launcher fills most of it from
    // its own vehicle snapshot; these groups only core reads. A launcher asks for a group while a widget on screen
    // reads one of its keys, and core then sends the group in WidgetsState.SECTION_SIGNALS with the values the builder's
    // /api/widgets/values gives them. Nothing is read for a group no one asks for. An older core ignores the bits.

    /**
     * The pedals and the motors' speeds (accel_pct, brake_pct, motor_front_rpm, motor_rear_rpm): core reads them once
     * a second, with the live sample only while the car drives forward, as the builder's values.
     */
    public static final int INTEREST_SIGNALS_PEDALS = 1 << 4;
    /** RoadSense's hazard ahead: hazard_ahead, hazard_type, hazard_m, hazard_sev, hazard_count. */
    public static final int INTEREST_SIGNALS_ROAD = 1 << 5;
    /** The altitude and the road's grade while driving: altitude_m, grade_pct. */
    public static final int INTEREST_SIGNALS_TERRAIN = 1 << 6;
    /** Every INTEREST_SIGNALS_* group. */
    public static final int INTEREST_SIGNALS = INTEREST_SIGNALS_PEDALS | INTEREST_SIGNALS_ROAD | INTEREST_SIGNALS_TERRAIN;

    /**
     * lv2-power (version 6): a card that shows the car's power is in sight (the Power or Drive card, or a Widget Builder
     * widget that reads "power"). While the car is on, core then reads the drive power for the vehicle snapshot's
     * packPowerKw twice a second, sharing a reading the cluster feed or core's own widgets just made; otherwise the
     * snapshot keeps the 5 s telemetry poll's. An older core ignores it.
     */
    public static final int INTEREST_POWER = 1 << 7;

    /**
     * lv2-conn (version 7): the home's Connections dropdown is open. Core then reads the joined Wi-Fi network's name and
     * signal every couple of seconds for WidgetsState.SECTION_CONNECTIONS (Android names a network only to an app that
     * holds the location permission, which the launcher doesn't); otherwise it reads none. An older core ignores it.
     */
    public static final int INTEREST_CONNECTIONS = 1 << 8;

    /**
     * audiosrc (version 9): a Music card is in sight. Core then follows the car's audio source (its players' sessions and
     * BYD's own media mode, by their callbacks) and sends WidgetsState.SECTION_AUDIO when it changes; with no one asking
     * (and no cluster music element), it follows nothing. An older core ignores it.
     */
    public static final int INTEREST_AUDIO = 1 << 9;

    /**
     * audiosrc (version 9): the source picker is open. With {@link #INTEREST_AUDIO}, core reads again at once what can
     * play (a phone over Bluetooth, CarPlay or Android Auto, a USB drive, the music apps installed), and again whenever
     * a source changes while it stays open. An older core ignores it.
     */
    public static final int INTEREST_AUDIO_PICKER = 1 << 10;

    /**
     * climate-vents (version 11): a climate panel is open on a car that may have electric front vents. While the car is
     * on, core then reads the vents (whether the car has them, each side's mode, each vent's direction) into the vehicle
     * snapshot's CLIMATE section every couple of seconds, and again after a vent command; otherwise it reads none. An
     * older core ignores it.
     */
    public static final int INTEREST_AIR_VENTS = 1 << 11;

    /**
     * lights (version 12): the Lights panel is open. Core then reads the head unit's light switches (the headlight
     * switch, the rear fog lamp, the daytime lights) into the vehicle snapshot's LAMPS section every second, and again
     * after a light command; otherwise it reads none. An older core ignores it.
     */
    public static final int INTEREST_LIGHTS = 1 << 12;

    // the catalog's keys of each group, in the order WidgetsState carries them
    private static final String[] PEDAL_KEYS = {"accel_pct", "brake_pct", "motor_front_rpm", "motor_rear_rpm"};
    private static final String[] ROAD_KEYS = {"hazard_ahead", "hazard_type", "hazard_m", "hazard_sev", "hazard_count"};
    private static final String[] TERRAIN_KEYS = {"altitude_m", "grade_pct"};
    private static final String[] NO_KEYS = new String[0];

    /** The INTEREST_SIGNALS_* group that carries the builder's catalog key {@code key}; 0 for one the launcher reads itself. */
    public static int signalGroup(String key) {
        if (key == null) return 0;
        for (int g = INTEREST_SIGNALS_PEDALS; g <= INTEREST_SIGNALS_TERRAIN; g <<= 1) {
            for (String k : keysOf(g)) if (k.equals(key)) return g;
        }
        return 0;
    }

    /** The keys of {@code group} (one INTEREST_SIGNALS_* bit), none for anything else; not to be changed. */
    static String[] keysOf(int group) {
        switch (group) {
            case INTEREST_SIGNALS_PEDALS: return PEDAL_KEYS;
            case INTEREST_SIGNALS_ROAD: return ROAD_KEYS;
            case INTEREST_SIGNALS_TERRAIN: return TERRAIN_KEYS;
            default: return NO_KEYS;
        }
    }

    // ── Car values and Car controls (version 8) ──────────────────────────────────────────────────────────────────
    // A Home tile shows one car value (the launcher's catalog key, glasskit CarSignals) or carries one vehicle control
    // (CarControls). The launcher computes the values its own car feed has; for the others it tells core the keys the
    // Home shows now (IRailsWidgets.setValueKeys, none while it is hidden), and core reads only those, once each however
    // many tiles show them, and sends what changed (WidgetsState.SECTION_VALUES). A control costs nothing until it runs.

    /** The most car value keys one launcher asks core to read at once; the rest are ignored. */
    public static final int VALUE_KEYS_MAX = 32;

    /** The longest key or control id: a letter, then 1..48 of lowercase letters, digits, {@code _} and {@code .}. */
    public static final int KEY_MAX = 49;

    /**
     * Whether {@code key} can name a car value or a control (a layout's wire {@code value:<key>}, {@code control:<id>}):
     * {@code ^[a-z][a-z0-9_.]{1,48}$}.
     */
    public static boolean validKey(String key) {
        if (key == null || key.length() < 2 || key.length() > KEY_MAX) return false;
        char first = key.charAt(0);
        if (first < 'a' || first > 'z') return false;
        for (int i = 1; i < key.length(); i++) {
            char c = key.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '.')) return false;
        }
        return true;
    }

    /**
     * What core takes of a launcher's {@code keys}: the valid ones ({@link #validKey}), each once, in the order sent, at
     * most {@link #VALUE_KEYS_MAX}. Never null.
     */
    public static String[] valueKeysOf(String[] keys) {
        if (keys == null || keys.length == 0) return NO_KEYS;
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String k : keys) {
            if (out.size() >= VALUE_KEYS_MAX) break;
            if (validKey(k)) out.add(k);
        }
        return out.toArray(new String[0]);
    }

    /** {@link IRailsWidgets}.runControl's arg for a toggle: on (locks, opens, starts) or off. */
    public static final int CONTROL_ON = 1, CONTROL_OFF = 0;

    // ── Actions (IRailsWidgets.act) ──────────────────────────────────────────────────────────────────────────────
    /** Runs automation {@code text} (a shortcut key; {@code arg} its slot). */
    public static final int ACTION_RUN_SHORTCUT = 1;
    /** Moves the seat to saved position {@code text}. */
    public static final int ACTION_APPLY_SEAT = 2;
    /** Sets the charge limit to {@code arg} percent. */
    public static final int ACTION_CHARGE_TARGET = 3;
    /** Battery pre-heating on ({@code arg} 1) or off (0). */
    public static final int ACTION_BATTERY_WARM = 4;
    /** Sentry armed ({@code arg} 1) or not (0). */
    public static final int ACTION_SENTRY = 5;
    /** Read the departure schedules again now (the owner just changed them elsewhere). */
    public static final int ACTION_REFRESH = 6;
    /**
     * lv2-fixmisc: puts automation {@code text} (its id) in shortcut key {@code arg} (0..2) where the glass widgets keep
     * their keys; an empty {@code text} clears the key.
     */
    public static final int ACTION_SET_SHORTCUT = 7;
    /**
     * Sets core's recording mode to {@code text}, one of the REC_MODE_* names ({@link #REC_MODE_NONE} stops recording),
     * as the floating status pill's mode chips and {@code POST /api/recording/mode} do. CONFIRMED once core reads the
     * mode back. Version 4.
     */
    public static final int ACTION_RECORDING_MODE = 8;
    /**
     * Shows ({@code arg} 1) or hides (0) a segment of core's floating status pill over other apps: {@code text} names
     * Settings → Status overlay's switch ({@link #OVERLAY_CAMERA}, {@link #OVERLAY_REPLAY} or {@link #OVERLAY_TRIP}),
     * as {@code POST /api/settings/status-overlay} takes it. CONFIRMED once the saved setting reads back. Version 4.
     */
    public static final int ACTION_STATUS_OVERLAY = 9;
    /**
     * lv2-conn: turns one of the head unit's radios on ({@code arg} 1) or off (0): {@code text} is {@link #RADIO_WIFI},
     * {@link #RADIO_BLUETOOTH} or {@link #RADIO_DATA}, switched as automations and key mappings switch them (the Wi-Fi
     * and mobile-data keep-alives follow, so an "off" isn't turned straight back on). CONFIRMED once the radio reads back
     * as asked. Version 7; WidgetsState.connRadios says which radios a core switches.
     */
    public static final int ACTION_RADIO = 10;
    /**
     * audiosrc: plays audio source {@code text} (an AudioSources id) with {@code arg} {@link #AUDIO_PLAY}. CONFIRMED once
     * core reads that source playing (the car's own sources as BYD's media mode, a player by its session); REVERTED with
     * CommandResult.REASON_UNSUPPORTED when core can't start it without its screen (an app with no session yet: the
     * launcher opens it), REASON_BLOCKED when it can't play now (WidgetsState.audioReady), REASON_TIMEOUT when it never
     * read as playing. With {@link #AUDIO_PAUSE}, {@link #AUDIO_NEXT} or {@link #AUDIO_PREVIOUS} it is the current
     * source's own transport (BYD's media centre's for its sources: the radio's next station), CONFIRMED once sent.
     * Version 9.
     */
    public static final int ACTION_AUDIO_SOURCE = 11;
    /** audiosrc: {@link #ACTION_AUDIO_SOURCE}'s arg: play it (switch to it), pause, next, previous. */
    public static final int AUDIO_PLAY = 0, AUDIO_PAUSE = 1, AUDIO_NEXT = 2, AUDIO_PREVIOUS = 3;
    /**
     * updnotice: installs the OverDrive release WidgetsState.updateVersion offers, {@code text} that version (arg 0), the
     * way the main app's Update button does it (core downloads, verifies and installs it, then starts again as the new
     * version). Only while the car is parked and that version is still the one core offers. CONFIRMED once the install
     * is under way (or one already was: its progress follows in WidgetsState.SECTION_UPDATE); REVERTED with
     * CommandResult.REASON_BLOCKED while not parked, REASON_INVALID for another version, REASON_FAILED when it couldn't
     * start (WidgetsState.updateMessage then says why). Version 10.
     */
    public static final int ACTION_UPDATE = 12;

    // ── updnotice: the update offer (version 10) ─────────────────────────────────────────────────────────────────
    /** The longest line of what's new, and the longest message, sent in WidgetsState.SECTION_UPDATE. */
    public static final int UPDATE_LINE_MAX = 96;
    public static final int UPDATE_MESSAGE_MAX = 160;

    /** Whether {@code version} can be an offered release's: 1..4 numbers of 1..4 digits, dotted ("73.1"). */
    public static boolean validUpdateVersion(String version) {
        if (version == null || version.isEmpty() || version.length() > 19) return false;
        int parts = 1;
        int digits = 0;
        for (int i = 0; i < version.length(); i++) {
            char c = version.charAt(i);
            if (c == '.') {
                if (digits == 0 || ++parts > 4) return false;
                digits = 0;
            } else if (c >= '0' && c <= '9') {
                if (++digits > 4) return false;
            } else {
                return false;
            }
        }
        return digits > 0;
    }

    /**
     * {@code s} as one plain line of at most {@code max} characters: spaces, tabs, line breaks and control characters
     * become single spaces, the ends are trimmed, and a longer one ends in "…"; null for nothing left.
     */
    public static String updateText(String s, int max) {
        if (s == null || max < 1) return null;
        StringBuilder b = new StringBuilder(Math.min(s.length(), max + 1));
        boolean gap = false;
        for (int i = 0; i < s.length() && b.length() <= max; i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                gap = b.length() > 0;
                continue;
            }
            if (gap) {
                b.append(' ');
                gap = false;
            }
            b.append(c);
        }
        if (b.length() == 0) return null;
        if (b.length() <= max) return b.toString();
        int cut = max - 1;
        if (Character.isHighSurrogate(b.charAt(cut - 1))) cut--; // never half a pair
        while (cut > 0 && b.charAt(cut - 1) == ' ') cut--;
        return b.substring(0, cut) + "…";
    }

    // ── The head unit's radios (version 7) ───────────────────────────────────────────────────────────────────────
    /** {@link #ACTION_RADIO}'s radios, by the names core's radio actions use. */
    public static final String RADIO_WIFI = "wifi";
    public static final String RADIO_BLUETOOTH = "bluetooth";
    public static final String RADIO_DATA = "data";

    /** WidgetsState.connRadios's bits: the radios {@link #ACTION_RADIO} switches on this core. */
    public static final int RADIO_BIT_WIFI = 1, RADIO_BIT_BLUETOOTH = 1 << 1, RADIO_BIT_DATA = 1 << 2;

    /** Whether {@code radio} is one of {@link #ACTION_RADIO}'s radios ({@code RADIO_*}). */
    public static boolean validRadio(String radio) {
        return radioBit(radio) != 0;
    }

    /** The RADIO_BIT_* of {@code radio} (a {@code RADIO_*} name); 0 for anything else. */
    public static int radioBit(String radio) {
        if (RADIO_WIFI.equals(radio)) return RADIO_BIT_WIFI;
        if (RADIO_BLUETOOTH.equals(radio)) return RADIO_BIT_BLUETOOTH;
        if (RADIO_DATA.equals(radio)) return RADIO_BIT_DATA;
        return 0;
    }

    // ── The dashcam recording (version 4) ────────────────────────────────────────────────────────────────────────
    /** Core's recording modes, by the names its own API uses (WidgetsState.recMode). */
    public static final String REC_MODE_NONE = "NONE";
    /** Records whenever the car is on. */
    public static final String REC_MODE_CONTINUOUS = "CONTINUOUS";
    /** Records while driving: in D, S, M or N. */
    public static final String REC_MODE_DRIVE = "DRIVE_MODE";
    /** A low-power ring while the car is on, recording when the radar sees something close. */
    public static final String REC_MODE_PROXIMITY = "PROXIMITY_GUARD";

    /** Settings → Status overlay's switches, by their keys in core's statusOverlay settings. */
    public static final String OVERLAY_CAMERA = "cameraVisible";
    public static final String OVERLAY_REPLAY = "replayVisible";
    public static final String OVERLAY_TRIP = "tripVisible";

    /** Whether {@code mode} is one of core's recording modes ({@code REC_MODE_*}). */
    public static boolean validRecordingMode(String mode) {
        return REC_MODE_NONE.equals(mode) || REC_MODE_CONTINUOUS.equals(mode) || REC_MODE_DRIVE.equals(mode)
                || REC_MODE_PROXIMITY.equals(mode);
    }

    /** Whether {@code key} names one of Settings → Status overlay's switches ({@code OVERLAY_*}). */
    public static boolean validOverlaySwitch(String key) {
        return OVERLAY_CAMERA.equals(key) || OVERLAY_REPLAY.equals(key) || OVERLAY_TRIP.equals(key);
    }

    // ── lv2-sentry: the Sentry card's still (IRailsWidgets.sentryStill) ────────────────────────────────────────────
    /** The width core makes a Sentry still at, at most: about a card's width. */
    public static final int STILL_MAX_WIDTH = 480;

    /** Whether {@code id} can name a Sentry event: a recording id, 32 lowercase hex characters, never a path. */
    public static boolean validEventId(String id) {
        if (id == null || id.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = id.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) return false;
        }
        return true;
    }

    /** A short English name of an ACTION_*, for logs. */
    public static String actionName(int action) {
        switch (action) {
            case ACTION_RUN_SHORTCUT: return "shortcut";
            case ACTION_APPLY_SEAT: return "seat-position";
            case ACTION_CHARGE_TARGET: return "charge-target";
            case ACTION_BATTERY_WARM: return "battery-warm";
            case ACTION_SENTRY: return "sentry";
            case ACTION_REFRESH: return "refresh";
            case ACTION_SET_SHORTCUT: return "set-shortcut";
            case ACTION_RECORDING_MODE: return "recording-mode";
            case ACTION_STATUS_OVERLAY: return "status-overlay";
            case ACTION_RADIO: return "radio";
            case ACTION_AUDIO_SOURCE: return "audio-source";
            case ACTION_UPDATE: return "update";
            default: return "action-" + action;
        }
    }
}
