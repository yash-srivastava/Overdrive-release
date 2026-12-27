package com.overdrive.rails.widgets;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * What the launcher's home widgets need beyond the vehicle snapshot, in sections ({@code SECTION_*}): the last or live
 * trip, the charging session, the next departure, the learned range, destinations, the shortcut keys, the seat
 * positions, the weather, the dashcam recording, the Widget Builder readings the launcher asked for, the head unit's
 * connections (the radios core switches, the joined Wi-Fi network while the Connections dropdown is open) and the car's
 * audio sources (audiosrc: what can play and which one plays, while a Music card is in sight), and the newer OverDrive
 * release core offers for the home's update notice with its install's progress (updnotice). Core sends only
 * the sections that changed ({@link #changed}), a few times a minute at most (the readings: once a second at most,
 * while asked for); a client merges them with {@link #copyFrom}.
 *
 * <p>Unknown values: ints are {@link #UNKNOWN}, floats NaN, times 0, strings null. Yes/no fields hold {@link #YES},
 * {@link #NO} or {@link #UNKNOWN}. Nothing is guessed. Wire format: a header (seq, atMs, changed), then one
 * size-prefixed section per bit of {@code changed}, in bit order; fields are only ever appended to a section.
 */
public final class WidgetsState implements Parcelable {
    public static final int UNKNOWN = Integer.MIN_VALUE;
    public static final int NO = 0;
    public static final int YES = 1;

    public static final int SECTION_TRIP = 1;
    public static final int SECTION_CHARGE = 1 << 1;
    public static final int SECTION_DEPART = 1 << 2;
    public static final int SECTION_RANGE = 1 << 3;
    public static final int SECTION_PLACES = 1 << 4;
    public static final int SECTION_SHORTCUTS = 1 << 5;
    public static final int SECTION_SEATS = 1 << 6;
    /**
     * lv2-weather: core's forecast for where the car is (WidgetsContract.VERSION 2). An older core never sends it, so
     * a newer launcher keeps {@link #weatherStatus} UNKNOWN; an older launcher skips it by its size prefix.
     */
    public static final int SECTION_WEATHER = 1 << 7;
    /**
     * Core's dashcam recording (WidgetsContract.VERSION 4): its recording mode, what that mode does now, and Settings →
     * Status overlay's switches for the floating status pill. An older core never sends it, so a newer launcher keeps
     * {@link #recMode} null and {@link #recStatus} UNKNOWN; an older launcher skips it by its size prefix.
     */
    public static final int SECTION_RECORDING = 1 << 8;
    /**
     * lv2-widgetkeys: Widget Builder readings the launcher's own vehicle model lacks (WidgetsContract.VERSION 5): the
     * WidgetsContract.INTEREST_SIGNALS_* groups the launcher asks for, keyed as the builder's catalog, each with the
     * value core's builder values give it. An older core never sends it, so a newer launcher has no such reading (as
     * before it); an older launcher skips it by its size prefix.
     */
    public static final int SECTION_SIGNALS = 1 << 9;
    /**
     * lv2-conn: the head unit's connections for the home's Connections dropdown (WidgetsContract.VERSION 7): the radios
     * core switches (WidgetsContract.ACTION_RADIO) and, while the dropdown is open (WidgetsContract.INTEREST_CONNECTIONS),
     * the joined Wi-Fi network's name and signal. An older core never sends it, so a newer launcher keeps
     * {@link #connRadios} 0 (nothing to switch through core) and no network name; an older launcher skips it by its size
     * prefix.
     */
    public static final int SECTION_CONNECTIONS = 1 << 10;
    /**
     * Car values (WidgetsContract.VERSION 8): the readings of the catalog keys the launcher asked core for
     * (IRailsWidgets.setValueKeys), as changes: {@link #valuesFlags} {@link #VALUES_FULL} for the whole set (what isn't in
     * it is no longer read), else only the keys whose reading changed since the last; a client applies them with
     * {@link #valuesInto}. It also carries {@link #valuesControls}. Never kept on disk by a client. An older core never
     * sends it; an older launcher skips it by its size prefix.
     */
    public static final int SECTION_VALUES = 1 << 11;
    /**
     * audiosrc: the car's audio sources (WidgetsContract.VERSION 9), from core's one audio-source model: every source this
     * head unit has ({@link #audioCount} of the {@code audio*} arrays, in the order a picker lists them), whether each
     * can play now, the one playing or last played, and what it tunes. Sent while a launcher shows a Music card
     * (WidgetsContract.INTEREST_AUDIO). An older core never sends it, so a newer launcher keeps {@link #audioCount} 0 (no
     * picker, the card as before); an older launcher skips it by its size prefix.
     */
    public static final int SECTION_AUDIO = 1 << 12;
    /**
     * updnotice: the newer OverDrive release core offers for the home's update notice (WidgetsContract.VERSION 10): its
     * version, up to {@link #UPDATE_LINES} lines of what's new and their hash, while core may offer it (an official
     * Braveheart core with automatic updates off, not in public mode or a hidden Service Mode visit); and, with it, the
     * install's progress while one runs or has just failed (WidgetsContract.ACTION_UPDATE). An older core never sends it,
     * so a newer launcher keeps {@link #updateVersion} null (no notice); an older launcher skips it by its size prefix.
     */
    public static final int SECTION_UPDATE = 1 << 13;
    public static final int SECTION_COUNT = 14;
    public static final int SECTIONS_ALL = (1 << SECTION_COUNT) - 1;

    public static final int SPARK_MAX = 32;
    public static final int CURVE_MAX = 48;
    public static final int PLACES_MAX = 8;
    public static final int SHORTCUTS = 3;
    public static final int SEATS_MAX = 6;
    /** lv2-weather: hourly steps core sends from the hour that holds now (a card shows about 12), and days. */
    public static final int WEATHER_HOURS_MAX = 24;
    public static final int WEATHER_DAYS = 2;

    /** tripSparkKind: what the sparkline shows. */
    public static final int SPARK_NONE = 0, SPARK_SPEED = 1;
    /** placeKind. */
    public static final int PLACE_RECENT = 0, PLACE_HOME = 1, PLACE_WORK = 2, PLACE_SAVED = 3;
    /** shortcutFlags bits. */
    public static final int SHORTCUT_MISSING = 1, SHORTCUT_OFF = 1 << 1;
    /**
     * seatsBlockReason when no saved position can be applied because the car only reads its seat geometry; the
     * positions listed are then the read-only ones. Lowercase like the daemon's own codes, so an older launcher
     * shows its generic hint.
     */
    public static final String SEATS_GEOMETRY_READ_ONLY = "geometry_read_only";
    /** lv2-units: distanceUnit and temperatureUnit values. */
    public static final String UNIT_KM = "km", UNIT_MI = "mi", UNIT_C = "C", UNIT_F = "F";
    /**
     * lv2-weather: weatherStatus. READY: a forecast is here (weatherAtMs says how old); NO_LOCATION: none, and no
     * position to ask for; LOADING: the first is on its way; UNAVAILABLE: fetches fail (offline) and none is cached.
     */
    public static final int WEATHER_READY = 1, WEATHER_NO_LOCATION = 2, WEATHER_LOADING = 3, WEATHER_UNAVAILABLE = 4;
    /**
     * recStatus: what the recording mode does now, by the floating status pill's rules. OFF: no mode is set; RECORDING:
     * a recording is being written; ARMED: Proximity Guard waits for the radar; STANDBY: a mode is set and nothing is
     * due now (Drive mode in P or R, or the car is off); FAULT: it should be recording and isn't.
     */
    public static final int REC_OFF = 0, REC_RECORDING = 1, REC_ARMED = 2, REC_STANDBY = 3, REC_FAULT = 4;
    /** lv2-widgetkeys: the readings one SIGNALS section holds at most (every group's keys fit). */
    public static final int SIGNALS_MAX = 16;
    /**
     * lv2-widgetkeys: signalKind. NONE: no reading (null to a widget); NUMBER: {@link #signalValue}; YES_NO:
     * {@link #signalValue} 1 or 0; TEXT: {@link #signalText}.
     */
    public static final int SIGNAL_NONE = 0, SIGNAL_NUMBER = 1, SIGNAL_YES_NO = 2, SIGNAL_TEXT = 3;
    /** Car values: the readings one VALUES section holds at most (every key a launcher may ask for). */
    public static final int VALUES_MAX = WidgetsContract.VALUE_KEYS_MAX;
    /** Car values: {@link #valuesFlags}: the section holds the whole set of asked keys, not changes. */
    public static final int VALUES_FULL = 1;
    /** Car values: the longest text reading sent (a network's or a place's name). */
    public static final int VALUE_TEXT_MAX = 64;
    /** audiosrc: the sources one AUDIO section holds at most. */
    public static final int AUDIO_MAX = AudioSources.MAX;
    /** updnotice: the lines of what's new one UPDATE section holds at most. */
    public static final int UPDATE_LINES = 3;
    /**
     * updnotice: updatePhase. IDLE: no install runs; QUEUED, DOWNLOADING, VERIFYING: on its way; INSTALLING: core stops
     * its services and installs (it goes away, and comes back as the new version); FAILED: it stopped, and
     * {@link #updateMessage} says why.
     */
    public static final int UPDATE_IDLE = 0, UPDATE_QUEUED = 1, UPDATE_DOWNLOADING = 2, UPDATE_VERIFYING = 3,
            UPDATE_INSTALLING = 4, UPDATE_FAILED = 5;

    // ── Header ───────────────────────────────────────────────────────────────────────────────────────────────────
    public long seq;
    public long atMs;
    public int changed;

    // ── TRIP: the live trip while one runs, else the latest finished one ─────────────────────────────────────────
    public int tripLive;
    public long tripStartMs;
    /** 0 while live. */
    public long tripEndMs;
    public float tripKm;
    public int tripMinutes;
    /** Net energy used. */
    public float tripKwh;
    public int tripWhPerKm;
    public float tripAvgKmh;
    public int tripTopKmh;
    public float tripCost;
    @Nullable public String tripCurrency;
    /** The trip's own driving score, 1..100. */
    public int tripScore;
    public int tripSocStart;
    public int tripSocEnd;
    public int tripSparkKind;
    public final float[] tripSpark = new float[SPARK_MAX];
    public int tripSparkCount;
    /**
     * Appended to TRIP (#2749): the car's usual consumption, which the trip's own is judged by ("Heavy"), as the trip
     * widget does; UNKNOWN with too few trips yet, or from an older core.
     */
    public int tripUsualWhPerKm;
    /**
     * Appended to TRIP (#2749): YES when a hybrid's engine ran, so the electric figures cover only part of the way; NO
     * for an electric trip; UNKNOWN when it wasn't captured, or from an older core.
     */
    public int tripEngine;

    // ── CHARGE: the open charging session ────────────────────────────────────────────────────────────────────────
    public int chargeActive;
    public int chargePlugged;
    public int chargeDc;
    public long chargeStartMs;
    public float chargeAddedKwh;
    public float chargePeakKw;
    public int chargeAddedKm;
    public float chargeCost;
    @Nullable public String chargeCurrency;
    public float chargePricePerKwh;
    public int chargeMinutesLeft;
    public int chargeBatteryTempC;
    /** The place's name, when core's geocoder has one. */
    @Nullable public String chargeSite;
    /** The charge limit core can set, and whether this car lets it. */
    public int chargeTargetPct;
    public int chargeTargetSupported;
    public int batteryHeating;
    /** Session power so far, kW, oldest first. */
    public final float[] chargeCurve = new float[CURVE_MAX];
    public int chargeCurveCount;

    // ── DEPART: the next scheduled departure and the charge schedule ─────────────────────────────────────────────
    public int departScheduled;
    /** Wall-clock ms of the next departure (a climate booking), or 0. */
    public long departAtMs;
    public float departCabinC;
    public int departBatteryWarm;
    public int chargeScheduleEnabled;
    /** Minutes after midnight; chargeEndMin UNKNOWN with chargeToFull YES charges to full. */
    public int chargeStartMin;
    public int chargeEndMin;
    public int chargeToFull;

    // ── RANGE: OverDrive's learned range at the owner's driving ──────────────────────────────────────────────────
    public int calibratedKm;
    /** lv2-fixmisc: the tyre-pressure unit OverDrive shows ("kpa", "psi" or "bar"), or null; appended to RANGE. */
    @Nullable public String tyrePressureUnit;
    /**
     * lv2-units (appended to RANGE): the unit OverDrive shows distances and speeds in, {@link #UNIT_KM} or
     * {@link #UNIT_MI} (its Trips setting, tripAnalytics.distanceUnit); null from an older core: km.
     */
    @Nullable public String distanceUnit;
    /**
     * lv2-units (appended to RANGE): the car's own temperature display unit, {@link #UNIT_C} or {@link #UNIT_F}, as
     * core reads it off the climate; null while the car hasn't said (or from an older core): keep the last, else °C.
     */
    @Nullable public String temperatureUnit;

    // ── PLACES ───────────────────────────────────────────────────────────────────────────────────────────────────
    public int placeCount;
    public final String[] placeName = new String[PLACES_MAX];
    public final String[] placeDetail = new String[PLACES_MAX];
    public final int[] placeKind = new int[PLACES_MAX];
    /** A navigation query: "lat,lng" or an address. */
    public final String[] placeQuery = new String[PLACES_MAX];
    /** The owner's named place the car is in now ("Home"), or null. */
    @Nullable public String hereName;

    // ── SHORTCUTS: the glass shortcut keys ───────────────────────────────────────────────────────────────────────
    public final String[] shortcutId = new String[SHORTCUTS];
    public final String[] shortcutName = new String[SHORTCUTS];
    public final String[] shortcutGlyph = new String[SHORTCUTS];
    public final int[] shortcutFlags = new int[SHORTCUTS];

    // ── SEATS: saved seat positions ──────────────────────────────────────────────────────────────────────────────
    public int seatCount;
    public final String[] seatId = new String[SEATS_MAX];
    public final String[] seatName = new String[SEATS_MAX];
    public int seatsBlocked;
    @Nullable public String seatsBlockReason;

    // ── WEATHER (lv2-weather): Open-Meteo's forecast for the car's position, as core last fetched it ────────────────
    /** WEATHER_* or UNKNOWN (a core without weather). */
    public int weatherStatus;
    /** Wall-clock ms core fetched it; 0 for none. */
    public long weatherAtMs;
    /** Now: °C, feels-like °C, km/h, mm in the last interval, the UV index. */
    public float weatherTempC, weatherFeelsC, weatherWindKmh, weatherPrecipMm, weatherUv;
    /** The WMO weather code (0..99). */
    public int weatherCode;
    public int weatherIsDay;
    /** Where the wind blows from, degrees 0..359. */
    public int weatherWindDeg;
    public int weatherHumidityPct;
    public int weatherCloudPct;
    public int weatherVisibilityM;
    /** The place's UTC offset in minutes: its local days and hours. */
    public int weatherUtcOffsetMin;
    /** Today and tomorrow by the place's calendar: local midnight, high, low, UV, sunrise, sunset (0: none that day). */
    public int weatherDayCount;
    public final long[] weatherDayAtMs = new long[WEATHER_DAYS];
    public final float[] weatherHighC = new float[WEATHER_DAYS];
    public final float[] weatherLowC = new float[WEATHER_DAYS];
    public final float[] weatherUvMax = new float[WEATHER_DAYS];
    public final long[] weatherSunriseMs = new long[WEATHER_DAYS];
    public final long[] weatherSunsetMs = new long[WEATHER_DAYS];
    public final int[] weatherDayCode = new int[WEATHER_DAYS];
    public final int[] weatherDayPrecipPct = new int[WEATHER_DAYS];
    /** Hourly from the hour holding now (or the cache's first): start, °C, code, rain chance %, YES by day. */
    public int weatherHourCount;
    public final long[] weatherHourAtMs = new long[WEATHER_HOURS_MAX];
    public final float[] weatherHourTempC = new float[WEATHER_HOURS_MAX];
    public final int[] weatherHourCode = new int[WEATHER_HOURS_MAX];
    public final int[] weatherHourPrecipPct = new int[WEATHER_HOURS_MAX];
    public final int[] weatherHourIsDay = new int[WEATHER_HOURS_MAX];
    /** Air quality: when fetched (0: none), PM2.5 µg/m³, the US and European AQI. */
    public long airAtMs;
    public float airPm25;
    public int airUsAqi, airEuAqi;
    /** The place's name from OverDrive's own geocoder (the owner's zone, or a cached town), or null. */
    @Nullable public String weatherPlace;

    // ── RECORDING: core's dashcam recording, as its floating status pill shows and sets it ───────────────────────
    /** The recording mode (WidgetsContract.REC_MODE_*; REC_MODE_NONE is off), or null when core can't say. */
    @Nullable public String recMode;
    /** REC_* or UNKNOWN. */
    public int recStatus;
    /**
     * Settings → Status overlay: YES while the floating pill over other apps shows its camera (REC, with the microphone
     * and clip), clip and trip segments; NO when the owner switched one off; UNKNOWN when core can't say.
     */
    public int overlayCamera, overlayReplay, overlayTrip;

    // ── SIGNALS (lv2-widgetkeys): Widget Builder readings for the home's custom widgets ──────────────────────────
    /** The readings sent: [0, signalCount) of the arrays below, the asked groups' keys in WidgetsContract's order. */
    public int signalCount;
    /** A key of the builder's catalog ("accel_pct"). */
    public final String[] signalKey = new String[SIGNALS_MAX];
    /** SIGNAL_*. */
    public final int[] signalKind = new int[SIGNALS_MAX];
    /** A NUMBER's value, a YES_NO's 1 or 0; NaN otherwise. */
    public final double[] signalValue = new double[SIGNALS_MAX];
    /** A TEXT's text; null otherwise. */
    public final String[] signalText = new String[SIGNALS_MAX];

    // ── CONNECTIONS (lv2-conn): the head unit's radios, for the home's Connections dropdown ──────────────────────
    /** The radios WidgetsContract.ACTION_RADIO switches on this core (WidgetsContract.RADIO_BIT_*); 0 for none. */
    public int connRadios;
    /** The joined Wi-Fi network's name, as core reads it; null while not joined, hidden, or not asked for. */
    @Nullable public String wifiSsid;
    /** The joined Wi-Fi network's signal, 0..100 %, or UNKNOWN. */
    public int wifiSignalPct;

    // ── VALUES (car values, version 8): the Home's Car value tiles' readings that only core has ────────────────
    /** {@link #VALUES_FULL}, or 0 for changes only. */
    public int valuesFlags;
    /** Moves when this car's controls may have changed (IRailsWidgets.controlsJson): ask again. 0 from an older core. */
    public int valuesControls;
    /** The readings sent: [0, valueCount) of the arrays below. */
    public int valueCount;
    /** A catalog key ("door_driver"). */
    public final String[] valueKey = new String[VALUES_MAX];
    /** SIGNAL_*: NONE is no reading now (the tile shows a dash). */
    public final int[] valueKind = new int[VALUES_MAX];
    /** A NUMBER's value, a YES_NO's 1 or 0; NaN otherwise. */
    public final double[] valueNumber = new double[VALUES_MAX];
    /** A TEXT's text (an option's word, a name); null otherwise. */
    public final String[] valueText = new String[VALUES_MAX];

    // ── AUDIO (audiosrc, version 9): the car's audio sources ─────────────────────────────────────────────────────
    /** The sources sent: [0, audioCount) of the arrays below, in the order a picker lists them. */
    public int audioCount;
    /** An AudioSources id ("radio", "app:<package>"). */
    public final String[] audioId = new String[AUDIO_MAX];
    /** Its AudioSources kind. */
    public final String[] audioKind = new String[AUDIO_MAX];
    /** An app's name; null for the car's own kinds, which the launcher names itself. */
    public final String[] audioLabel = new String[AUDIO_MAX];
    /** The app that plays it (BYD's media centre for its own kinds), or null. */
    public final String[] audioPkg = new String[AUDIO_MAX];
    /** AudioSources.READY, or why it can't play now (AudioSources.NO_*). */
    public final int[] audioReady = new int[AUDIO_MAX];
    /** The source playing, else the one that last played; null for none. */
    @Nullable public String audioCurrent;
    /** Whether {@link #audioCurrent} plays now: YES, NO or UNKNOWN. */
    public int audioPlaying;
    /** What the current source tunes or plays, as the car names it ("FM 101.3", a DAB station); null for none. */
    @Nullable public String audioDetail;
    /** AudioSources.FLAG_*. */
    public int audioFlags;

    // ── UPDATE (updnotice, version 10): the newer OverDrive release core offers, and its install ──────────────────
    /** The version offered ("73.1"; WidgetsContract.validUpdateVersion), or null: nothing to offer. */
    @Nullable public String updateVersion;
    /** A hash of {@link #updateLines} (the release notes' highlights); 0 with none. */
    public int updateNotes;
    /** The lines sent: [0, updateLineCount) of {@link #updateLines}. */
    public int updateLineCount;
    /** What's new, one plain line each (at most WidgetsContract.UPDATE_LINE_MAX characters). */
    public final String[] updateLines = new String[UPDATE_LINES];
    /** The install's UPDATE_* phase. */
    public int updatePhase;
    /** While downloading: 0..100; UNKNOWN otherwise. */
    public int updatePercent;
    /** Core's words for the phase (its updater's messages, in OverDrive's language), or why it failed; null for none. */
    @Nullable public String updateMessage;

    public WidgetsState() {
        reset(SECTIONS_ALL);
    }

    /** Sets the fields of {@code sections} unknown. */
    public void reset(int sections) {
        if ((sections & SECTION_TRIP) != 0) {
            tripLive = UNKNOWN; tripStartMs = 0L; tripEndMs = 0L; tripKm = Float.NaN; tripMinutes = UNKNOWN;
            tripKwh = Float.NaN; tripWhPerKm = UNKNOWN; tripAvgKmh = Float.NaN; tripTopKmh = UNKNOWN;
            tripCost = Float.NaN; tripCurrency = null; tripScore = UNKNOWN; tripSocStart = UNKNOWN; tripSocEnd = UNKNOWN;
            tripSparkKind = SPARK_NONE; tripSparkCount = 0; tripUsualWhPerKm = UNKNOWN; tripEngine = UNKNOWN;
        }
        if ((sections & SECTION_CHARGE) != 0) {
            chargeActive = UNKNOWN; chargePlugged = UNKNOWN; chargeDc = UNKNOWN; chargeStartMs = 0L;
            chargeAddedKwh = Float.NaN; chargePeakKw = Float.NaN; chargeAddedKm = UNKNOWN; chargeCost = Float.NaN;
            chargeCurrency = null; chargePricePerKwh = Float.NaN; chargeMinutesLeft = UNKNOWN; chargeBatteryTempC = UNKNOWN;
            chargeSite = null; chargeTargetPct = UNKNOWN; chargeTargetSupported = UNKNOWN; batteryHeating = UNKNOWN;
            chargeCurveCount = 0;
        }
        if ((sections & SECTION_DEPART) != 0) {
            departScheduled = UNKNOWN; departAtMs = 0L; departCabinC = Float.NaN; departBatteryWarm = UNKNOWN;
            chargeScheduleEnabled = UNKNOWN; chargeStartMin = UNKNOWN; chargeEndMin = UNKNOWN; chargeToFull = UNKNOWN;
        }
        if ((sections & SECTION_RANGE) != 0) {
            calibratedKm = UNKNOWN;
            tyrePressureUnit = null;
            distanceUnit = null; temperatureUnit = null; // lv2-units
        }
        if ((sections & SECTION_PLACES) != 0) {
            placeCount = 0;
            Arrays.fill(placeName, null); Arrays.fill(placeDetail, null); Arrays.fill(placeQuery, null);
            Arrays.fill(placeKind, PLACE_RECENT);
            hereName = null;
        }
        if ((sections & SECTION_SHORTCUTS) != 0) {
            Arrays.fill(shortcutId, null); Arrays.fill(shortcutName, null); Arrays.fill(shortcutGlyph, null);
            Arrays.fill(shortcutFlags, 0);
        }
        if ((sections & SECTION_SEATS) != 0) {
            seatCount = 0; Arrays.fill(seatId, null); Arrays.fill(seatName, null);
            seatsBlocked = UNKNOWN; seatsBlockReason = null;
        }
        if ((sections & SECTION_WEATHER) != 0) {
            weatherStatus = UNKNOWN; weatherAtMs = 0L;
            weatherTempC = Float.NaN; weatherFeelsC = Float.NaN; weatherWindKmh = Float.NaN; weatherPrecipMm = Float.NaN;
            weatherUv = Float.NaN; weatherCode = UNKNOWN; weatherIsDay = UNKNOWN; weatherWindDeg = UNKNOWN;
            weatherHumidityPct = UNKNOWN; weatherCloudPct = UNKNOWN; weatherVisibilityM = UNKNOWN; weatherUtcOffsetMin = 0;
            weatherDayCount = 0;
            Arrays.fill(weatherDayAtMs, 0L); Arrays.fill(weatherHighC, Float.NaN); Arrays.fill(weatherLowC, Float.NaN);
            Arrays.fill(weatherUvMax, Float.NaN); Arrays.fill(weatherSunriseMs, 0L); Arrays.fill(weatherSunsetMs, 0L);
            Arrays.fill(weatherDayCode, UNKNOWN); Arrays.fill(weatherDayPrecipPct, UNKNOWN);
            weatherHourCount = 0;
            Arrays.fill(weatherHourAtMs, 0L); Arrays.fill(weatherHourTempC, Float.NaN); Arrays.fill(weatherHourCode, UNKNOWN);
            Arrays.fill(weatherHourPrecipPct, UNKNOWN); Arrays.fill(weatherHourIsDay, UNKNOWN);
            airAtMs = 0L; airPm25 = Float.NaN; airUsAqi = UNKNOWN; airEuAqi = UNKNOWN;
            weatherPlace = null;
        }
        if ((sections & SECTION_RECORDING) != 0) {
            recMode = null; recStatus = UNKNOWN;
            overlayCamera = UNKNOWN; overlayReplay = UNKNOWN; overlayTrip = UNKNOWN;
        }
        if ((sections & SECTION_SIGNALS) != 0) {
            signalCount = 0;
            Arrays.fill(signalKey, null); Arrays.fill(signalKind, SIGNAL_NONE);
            Arrays.fill(signalValue, Double.NaN); Arrays.fill(signalText, null);
        }
        if ((sections & SECTION_CONNECTIONS) != 0) {
            connRadios = 0; wifiSsid = null; wifiSignalPct = UNKNOWN;
        }
        if ((sections & SECTION_VALUES) != 0) {
            valuesFlags = 0; valuesControls = 0; valueCount = 0;
            Arrays.fill(valueKey, null); Arrays.fill(valueKind, SIGNAL_NONE);
            Arrays.fill(valueNumber, Double.NaN); Arrays.fill(valueText, null);
        }
        if ((sections & SECTION_AUDIO) != 0) {
            audioCount = 0;
            Arrays.fill(audioId, null); Arrays.fill(audioKind, null); Arrays.fill(audioLabel, null);
            Arrays.fill(audioPkg, null); Arrays.fill(audioReady, AudioSources.READY);
            audioCurrent = null; audioPlaying = UNKNOWN; audioDetail = null; audioFlags = 0;
        }
        if ((sections & SECTION_UPDATE) != 0) {
            updateVersion = null; updateNotes = 0; updateLineCount = 0; Arrays.fill(updateLines, null);
            updatePhase = UPDATE_IDLE; updatePercent = UNKNOWN; updateMessage = null;
        }
    }

    /** Copies the fields of {@code sections} from {@code o}; the header is left alone. */
    public void copyFrom(@NonNull WidgetsState o, int sections) {
        if ((sections & SECTION_TRIP) != 0) {
            tripLive = o.tripLive; tripStartMs = o.tripStartMs; tripEndMs = o.tripEndMs; tripKm = o.tripKm;
            tripMinutes = o.tripMinutes; tripKwh = o.tripKwh; tripWhPerKm = o.tripWhPerKm; tripAvgKmh = o.tripAvgKmh;
            tripTopKmh = o.tripTopKmh; tripCost = o.tripCost; tripCurrency = o.tripCurrency; tripScore = o.tripScore;
            tripSocStart = o.tripSocStart; tripSocEnd = o.tripSocEnd; tripSparkKind = o.tripSparkKind;
            tripSparkCount = o.tripSparkCount;
            System.arraycopy(o.tripSpark, 0, tripSpark, 0, SPARK_MAX);
            tripUsualWhPerKm = o.tripUsualWhPerKm; tripEngine = o.tripEngine;
        }
        if ((sections & SECTION_CHARGE) != 0) {
            chargeActive = o.chargeActive; chargePlugged = o.chargePlugged; chargeDc = o.chargeDc;
            chargeStartMs = o.chargeStartMs; chargeAddedKwh = o.chargeAddedKwh; chargePeakKw = o.chargePeakKw;
            chargeAddedKm = o.chargeAddedKm; chargeCost = o.chargeCost; chargeCurrency = o.chargeCurrency;
            chargePricePerKwh = o.chargePricePerKwh; chargeMinutesLeft = o.chargeMinutesLeft;
            chargeBatteryTempC = o.chargeBatteryTempC; chargeSite = o.chargeSite; chargeTargetPct = o.chargeTargetPct;
            chargeTargetSupported = o.chargeTargetSupported; batteryHeating = o.batteryHeating;
            chargeCurveCount = o.chargeCurveCount;
            System.arraycopy(o.chargeCurve, 0, chargeCurve, 0, CURVE_MAX);
        }
        if ((sections & SECTION_DEPART) != 0) {
            departScheduled = o.departScheduled; departAtMs = o.departAtMs; departCabinC = o.departCabinC;
            departBatteryWarm = o.departBatteryWarm; chargeScheduleEnabled = o.chargeScheduleEnabled;
            chargeStartMin = o.chargeStartMin; chargeEndMin = o.chargeEndMin; chargeToFull = o.chargeToFull;
        }
        if ((sections & SECTION_RANGE) != 0) {
            calibratedKm = o.calibratedKm;
            tyrePressureUnit = o.tyrePressureUnit;
            distanceUnit = o.distanceUnit; temperatureUnit = o.temperatureUnit; // lv2-units
        }
        if ((sections & SECTION_PLACES) != 0) {
            placeCount = o.placeCount;
            System.arraycopy(o.placeName, 0, placeName, 0, PLACES_MAX);
            System.arraycopy(o.placeDetail, 0, placeDetail, 0, PLACES_MAX);
            System.arraycopy(o.placeKind, 0, placeKind, 0, PLACES_MAX);
            System.arraycopy(o.placeQuery, 0, placeQuery, 0, PLACES_MAX);
            hereName = o.hereName;
        }
        if ((sections & SECTION_SHORTCUTS) != 0) {
            System.arraycopy(o.shortcutId, 0, shortcutId, 0, SHORTCUTS);
            System.arraycopy(o.shortcutName, 0, shortcutName, 0, SHORTCUTS);
            System.arraycopy(o.shortcutGlyph, 0, shortcutGlyph, 0, SHORTCUTS);
            System.arraycopy(o.shortcutFlags, 0, shortcutFlags, 0, SHORTCUTS);
        }
        if ((sections & SECTION_SEATS) != 0) {
            seatCount = o.seatCount;
            System.arraycopy(o.seatId, 0, seatId, 0, SEATS_MAX);
            System.arraycopy(o.seatName, 0, seatName, 0, SEATS_MAX);
            seatsBlocked = o.seatsBlocked; seatsBlockReason = o.seatsBlockReason;
        }
        if ((sections & SECTION_WEATHER) != 0) {
            weatherStatus = o.weatherStatus; weatherAtMs = o.weatherAtMs;
            weatherTempC = o.weatherTempC; weatherFeelsC = o.weatherFeelsC; weatherWindKmh = o.weatherWindKmh;
            weatherPrecipMm = o.weatherPrecipMm; weatherUv = o.weatherUv; weatherCode = o.weatherCode;
            weatherIsDay = o.weatherIsDay; weatherWindDeg = o.weatherWindDeg; weatherHumidityPct = o.weatherHumidityPct;
            weatherCloudPct = o.weatherCloudPct; weatherVisibilityM = o.weatherVisibilityM;
            weatherUtcOffsetMin = o.weatherUtcOffsetMin;
            weatherDayCount = o.weatherDayCount;
            System.arraycopy(o.weatherDayAtMs, 0, weatherDayAtMs, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherHighC, 0, weatherHighC, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherLowC, 0, weatherLowC, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherUvMax, 0, weatherUvMax, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherSunriseMs, 0, weatherSunriseMs, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherSunsetMs, 0, weatherSunsetMs, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherDayCode, 0, weatherDayCode, 0, WEATHER_DAYS);
            System.arraycopy(o.weatherDayPrecipPct, 0, weatherDayPrecipPct, 0, WEATHER_DAYS);
            weatherHourCount = o.weatherHourCount;
            System.arraycopy(o.weatherHourAtMs, 0, weatherHourAtMs, 0, WEATHER_HOURS_MAX);
            System.arraycopy(o.weatherHourTempC, 0, weatherHourTempC, 0, WEATHER_HOURS_MAX);
            System.arraycopy(o.weatherHourCode, 0, weatherHourCode, 0, WEATHER_HOURS_MAX);
            System.arraycopy(o.weatherHourPrecipPct, 0, weatherHourPrecipPct, 0, WEATHER_HOURS_MAX);
            System.arraycopy(o.weatherHourIsDay, 0, weatherHourIsDay, 0, WEATHER_HOURS_MAX);
            airAtMs = o.airAtMs; airPm25 = o.airPm25; airUsAqi = o.airUsAqi; airEuAqi = o.airEuAqi;
            weatherPlace = o.weatherPlace;
        }
        if ((sections & SECTION_RECORDING) != 0) {
            recMode = o.recMode; recStatus = o.recStatus;
            overlayCamera = o.overlayCamera; overlayReplay = o.overlayReplay; overlayTrip = o.overlayTrip;
        }
        if ((sections & SECTION_SIGNALS) != 0) {
            signalCount = o.signalCount;
            System.arraycopy(o.signalKey, 0, signalKey, 0, SIGNALS_MAX);
            System.arraycopy(o.signalKind, 0, signalKind, 0, SIGNALS_MAX);
            System.arraycopy(o.signalValue, 0, signalValue, 0, SIGNALS_MAX);
            System.arraycopy(o.signalText, 0, signalText, 0, SIGNALS_MAX);
        }
        if ((sections & SECTION_CONNECTIONS) != 0) {
            connRadios = o.connRadios; wifiSsid = o.wifiSsid; wifiSignalPct = o.wifiSignalPct;
        }
        if ((sections & SECTION_VALUES) != 0) {
            valuesFlags = o.valuesFlags; valuesControls = o.valuesControls; valueCount = o.valueCount;
            System.arraycopy(o.valueKey, 0, valueKey, 0, VALUES_MAX);
            System.arraycopy(o.valueKind, 0, valueKind, 0, VALUES_MAX);
            System.arraycopy(o.valueNumber, 0, valueNumber, 0, VALUES_MAX);
            System.arraycopy(o.valueText, 0, valueText, 0, VALUES_MAX);
        }
        if ((sections & SECTION_AUDIO) != 0) {
            audioCount = o.audioCount;
            System.arraycopy(o.audioId, 0, audioId, 0, AUDIO_MAX);
            System.arraycopy(o.audioKind, 0, audioKind, 0, AUDIO_MAX);
            System.arraycopy(o.audioLabel, 0, audioLabel, 0, AUDIO_MAX);
            System.arraycopy(o.audioPkg, 0, audioPkg, 0, AUDIO_MAX);
            System.arraycopy(o.audioReady, 0, audioReady, 0, AUDIO_MAX);
            audioCurrent = o.audioCurrent; audioPlaying = o.audioPlaying; audioDetail = o.audioDetail;
            audioFlags = o.audioFlags;
        }
        if ((sections & SECTION_UPDATE) != 0) {
            updateVersion = o.updateVersion; updateNotes = o.updateNotes; updateLineCount = o.updateLineCount;
            System.arraycopy(o.updateLines, 0, updateLines, 0, UPDATE_LINES);
            updatePhase = o.updatePhase; updatePercent = o.updatePercent; updateMessage = o.updateMessage;
        }
    }

    /** The sections whose fields differ from {@code o}. */
    public int differingSections(@NonNull WidgetsState o) {
        int mask = 0;
        if (tripLive != o.tripLive || tripStartMs != o.tripStartMs || tripEndMs != o.tripEndMs || !same(tripKm, o.tripKm)
                || tripMinutes != o.tripMinutes || !same(tripKwh, o.tripKwh) || tripWhPerKm != o.tripWhPerKm
                || !same(tripAvgKmh, o.tripAvgKmh) || tripTopKmh != o.tripTopKmh || !same(tripCost, o.tripCost)
                || !Objects.equals(tripCurrency, o.tripCurrency) || tripScore != o.tripScore
                || tripSocStart != o.tripSocStart || tripSocEnd != o.tripSocEnd || tripSparkKind != o.tripSparkKind
                || !same(tripSpark, tripSparkCount, o.tripSpark, o.tripSparkCount)
                || tripUsualWhPerKm != o.tripUsualWhPerKm || tripEngine != o.tripEngine) {
            mask |= SECTION_TRIP;
        }
        if (chargeActive != o.chargeActive || chargePlugged != o.chargePlugged || chargeDc != o.chargeDc
                || chargeStartMs != o.chargeStartMs || !same(chargeAddedKwh, o.chargeAddedKwh)
                || !same(chargePeakKw, o.chargePeakKw) || chargeAddedKm != o.chargeAddedKm || !same(chargeCost, o.chargeCost)
                || !Objects.equals(chargeCurrency, o.chargeCurrency) || !same(chargePricePerKwh, o.chargePricePerKwh)
                || chargeMinutesLeft != o.chargeMinutesLeft || chargeBatteryTempC != o.chargeBatteryTempC
                || !Objects.equals(chargeSite, o.chargeSite) || chargeTargetPct != o.chargeTargetPct
                || chargeTargetSupported != o.chargeTargetSupported || batteryHeating != o.batteryHeating
                || !same(chargeCurve, chargeCurveCount, o.chargeCurve, o.chargeCurveCount)) {
            mask |= SECTION_CHARGE;
        }
        if (departScheduled != o.departScheduled || departAtMs != o.departAtMs || !same(departCabinC, o.departCabinC)
                || departBatteryWarm != o.departBatteryWarm || chargeScheduleEnabled != o.chargeScheduleEnabled
                || chargeStartMin != o.chargeStartMin || chargeEndMin != o.chargeEndMin || chargeToFull != o.chargeToFull) {
            mask |= SECTION_DEPART;
        }
        if (calibratedKm != o.calibratedKm || !Objects.equals(tyrePressureUnit, o.tyrePressureUnit)
                || !Objects.equals(distanceUnit, o.distanceUnit) || !Objects.equals(temperatureUnit, o.temperatureUnit)) {
            mask |= SECTION_RANGE;
        }
        if (placeCount != o.placeCount || !Arrays.equals(placeName, o.placeName) || !Arrays.equals(placeDetail, o.placeDetail)
                || !Arrays.equals(placeKind, o.placeKind) || !Arrays.equals(placeQuery, o.placeQuery)
                || !Objects.equals(hereName, o.hereName)) {
            mask |= SECTION_PLACES;
        }
        if (!Arrays.equals(shortcutId, o.shortcutId) || !Arrays.equals(shortcutName, o.shortcutName)
                || !Arrays.equals(shortcutGlyph, o.shortcutGlyph) || !Arrays.equals(shortcutFlags, o.shortcutFlags)) {
            mask |= SECTION_SHORTCUTS;
        }
        if (seatCount != o.seatCount || !Arrays.equals(seatId, o.seatId) || !Arrays.equals(seatName, o.seatName)
                || seatsBlocked != o.seatsBlocked || !Objects.equals(seatsBlockReason, o.seatsBlockReason)) {
            mask |= SECTION_SEATS;
        }
        if (weatherDiffers(o)) mask |= SECTION_WEATHER;
        if (!Objects.equals(recMode, o.recMode) || recStatus != o.recStatus || overlayCamera != o.overlayCamera
                || overlayReplay != o.overlayReplay || overlayTrip != o.overlayTrip) {
            mask |= SECTION_RECORDING;
        }
        if (signalsDiffer(o)) mask |= SECTION_SIGNALS;
        if (connRadios != o.connRadios || !Objects.equals(wifiSsid, o.wifiSsid) || wifiSignalPct != o.wifiSignalPct) {
            mask |= SECTION_CONNECTIONS;
        }
        if (valuesDiffer(o)) mask |= SECTION_VALUES;
        if (audioCount != o.audioCount || !Arrays.equals(audioId, o.audioId) || !Arrays.equals(audioKind, o.audioKind)
                || !Arrays.equals(audioLabel, o.audioLabel) || !Arrays.equals(audioPkg, o.audioPkg)
                || !Arrays.equals(audioReady, o.audioReady) || !Objects.equals(audioCurrent, o.audioCurrent)
                || audioPlaying != o.audioPlaying || !Objects.equals(audioDetail, o.audioDetail) || audioFlags != o.audioFlags) {
            mask |= SECTION_AUDIO;
        }
        if (!Objects.equals(updateVersion, o.updateVersion) || updateNotes != o.updateNotes
                || updateLineCount != o.updateLineCount || !Arrays.equals(updateLines, o.updateLines)
                || updatePhase != o.updatePhase || updatePercent != o.updatePercent
                || !Objects.equals(updateMessage, o.updateMessage)) {
            mask |= SECTION_UPDATE;
        }
        return mask;
    }

    // ── AUDIO (audiosrc) ─────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Core's side: appends source {@code id} of {@code kind} ({@code label} an app's name, {@code pkg} its player,
     * {@code ready} AudioSources.READY or a NO_*), past those already put since {@code reset(SECTION_AUDIO)}. A source
     * past {@link #AUDIO_MAX}, an invalid id, a kind that isn't the id's or one put twice is left out; returns whether it
     * went in.
     */
    public boolean putAudio(@Nullable String id, @Nullable String kind, @Nullable String label, @Nullable String pkg, int ready) {
        String k = AudioSources.kindOf(id);
        if (audioCount >= AUDIO_MAX || k == null || !k.equals(kind) || audioIndex(id) >= 0) return false;
        int i = audioCount++;
        audioId[i] = id;
        audioKind[i] = kind;
        audioLabel[i] = AudioSources.text(label);
        audioPkg[i] = AudioSources.validPackage(pkg) ? pkg : null;
        audioReady[i] = ready;
        return true;
    }

    /** Where source {@code id} is among the [0, audioCount) sent, or -1. */
    public int audioIndex(@Nullable String id) {
        if (id == null) return -1;
        for (int i = 0; i < Math.min(audioCount, AUDIO_MAX); i++) if (id.equals(audioId[i])) return i;
        return -1;
    }

    private boolean valuesDiffer(WidgetsState o) {
        if (valuesFlags != o.valuesFlags || valuesControls != o.valuesControls || valueCount != o.valueCount) return true;
        for (int i = 0; i < Math.min(valueCount, VALUES_MAX); i++) {
            if (!Objects.equals(valueKey[i], o.valueKey[i]) || valueKind[i] != o.valueKind[i]
                    || Double.doubleToLongBits(valueNumber[i]) != Double.doubleToLongBits(o.valueNumber[i])
                    || !Objects.equals(valueText[i], o.valueText[i])) {
                return true;
            }
        }
        return false;
    }

    // ── VALUES (car values): to and from a reading map ───────────────────────────────────────────────────────────

    /**
     * Core's side: the section anew with {@code values} (catalog key to reading: a Number, a Boolean, text, or null for
     * no reading), the whole set when {@code full}, and the controls' {@code controls} counter. Keys that aren't valid
     * ({@link WidgetsContract#validKey}) and readings past {@link #VALUES_MAX} are left out; a number that isn't finite
     * is no reading; text is cut to {@link #VALUE_TEXT_MAX}.
     */
    public void putValues(@NonNull java.util.Map<String, ?> values, boolean full, int controls) {
        reset(SECTION_VALUES);
        valuesFlags = full ? VALUES_FULL : 0;
        valuesControls = controls;
        for (java.util.Map.Entry<String, ?> e : values.entrySet()) {
            if (valueCount >= VALUES_MAX) break;
            String k = e.getKey();
            if (!WidgetsContract.validKey(k)) continue;
            int i = valueCount++;
            valueKey[i] = k;
            Object v = e.getValue();
            if (v instanceof Boolean) {
                valueKind[i] = SIGNAL_YES_NO;
                valueNumber[i] = (Boolean) v ? 1.0 : 0.0;
            } else if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                if (!Double.isNaN(d) && !Double.isInfinite(d)) { valueKind[i] = SIGNAL_NUMBER; valueNumber[i] = d; }
            } else if (v instanceof CharSequence) {
                String t = v.toString();
                valueKind[i] = SIGNAL_TEXT;
                valueText[i] = t.length() > VALUE_TEXT_MAX ? t.substring(0, VALUE_TEXT_MAX) : t;
            }
        }
    }

    /**
     * The launcher's side: applies this section to {@code into} (catalog key to a Double, a Boolean, text, or null for
     * no reading): the whole set replaces what it held ({@link #VALUES_FULL}), changes are put over it. Returns the
     * number of readings applied.
     */
    public int valuesInto(@NonNull java.util.Map<String, Object> into) {
        if ((valuesFlags & VALUES_FULL) != 0) into.clear();
        int n = Math.min(valueCount, VALUES_MAX);
        for (int i = 0; i < n; i++) {
            String k = valueKey[i];
            if (k == null) continue;
            switch (valueKind[i]) {
                case SIGNAL_NUMBER: into.put(k, valueNumber[i]); break;
                case SIGNAL_YES_NO: into.put(k, valueNumber[i] != 0.0); break;
                case SIGNAL_TEXT: into.put(k, valueText[i]); break;
                default: into.put(k, null); break;
            }
        }
        return n;
    }

    private boolean signalsDiffer(WidgetsState o) {
        if (signalCount != o.signalCount) return true;
        for (int i = 0; i < Math.min(signalCount, SIGNALS_MAX); i++) {
            if (!Objects.equals(signalKey[i], o.signalKey[i]) || signalKind[i] != o.signalKind[i]
                    || Double.doubleToLongBits(signalValue[i]) != Double.doubleToLongBits(o.signalValue[i])
                    || !Objects.equals(signalText[i], o.signalText[i])) {
                return true;
            }
        }
        return false;
    }

    // ── SIGNALS (lv2-widgetkeys): to and from a Widget Builder reading map ──────────────────────────────────────

    /**
     * Core's side: the section anew, with every key of each group in {@code interest} (WidgetsContract.INTEREST_SIGNALS_*)
     * and its value in {@code values}, a Widget Builder reading map (numbers, booleans, text; null or absent is no
     * reading). A number that isn't finite is no reading.
     */
    public void putSignals(@NonNull java.util.Map<String, ?> values, int interest) {
        reset(SECTION_SIGNALS);
        for (int g = WidgetsContract.INTEREST_SIGNALS_PEDALS; g <= WidgetsContract.INTEREST_SIGNALS_TERRAIN; g <<= 1) {
            if ((interest & g) == 0) continue;
            for (String k : WidgetsContract.keysOf(g)) putSignal(k, values.get(k));
        }
    }

    private void putSignal(String key, @Nullable Object v) {
        if (signalCount >= SIGNALS_MAX) return;
        int i = signalCount++;
        signalKey[i] = key;
        signalKind[i] = SIGNAL_NONE;
        signalValue[i] = Double.NaN;
        signalText[i] = null;
        if (v instanceof Boolean) {
            signalKind[i] = SIGNAL_YES_NO;
            signalValue[i] = (Boolean) v ? 1.0 : 0.0;
        } else if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) { signalKind[i] = SIGNAL_NUMBER; signalValue[i] = d; }
        } else if (v instanceof String) {
            signalKind[i] = SIGNAL_TEXT;
            signalText[i] = (String) v;
        }
    }

    /**
     * The launcher's side: puts the readings of the groups in {@code interest} into {@code into}, a Widget Builder
     * reading map, for each key it doesn't hold yet (the launcher's own readings stay): a Double, a Boolean, text, or
     * null for no reading.
     */
    public void signalsInto(@NonNull java.util.Map<String, Object> into, int interest) {
        for (int i = 0; i < Math.min(signalCount, SIGNALS_MAX); i++) {
            String k = signalKey[i];
            if (k == null || (WidgetsContract.signalGroup(k) & interest) == 0 || into.containsKey(k)) continue;
            switch (signalKind[i]) {
                case SIGNAL_NUMBER: into.put(k, signalValue[i]); break;
                case SIGNAL_YES_NO: into.put(k, signalValue[i] != 0.0); break;
                case SIGNAL_TEXT: into.put(k, signalText[i]); break;
                default: into.put(k, null); break;
            }
        }
    }

    private boolean weatherDiffers(WidgetsState o) {
        if (weatherStatus != o.weatherStatus || weatherAtMs != o.weatherAtMs || !same(weatherTempC, o.weatherTempC)
                || !same(weatherFeelsC, o.weatherFeelsC) || !same(weatherWindKmh, o.weatherWindKmh)
                || !same(weatherPrecipMm, o.weatherPrecipMm) || !same(weatherUv, o.weatherUv) || weatherCode != o.weatherCode
                || weatherIsDay != o.weatherIsDay || weatherWindDeg != o.weatherWindDeg
                || weatherHumidityPct != o.weatherHumidityPct || weatherCloudPct != o.weatherCloudPct
                || weatherVisibilityM != o.weatherVisibilityM || weatherUtcOffsetMin != o.weatherUtcOffsetMin
                || weatherDayCount != o.weatherDayCount || weatherHourCount != o.weatherHourCount
                || airAtMs != o.airAtMs || !same(airPm25, o.airPm25) || airUsAqi != o.airUsAqi || airEuAqi != o.airEuAqi
                || !Objects.equals(weatherPlace, o.weatherPlace)) {
            return true;
        }
        for (int i = 0; i < Math.min(weatherDayCount, WEATHER_DAYS); i++) {
            if (weatherDayAtMs[i] != o.weatherDayAtMs[i] || !same(weatherHighC[i], o.weatherHighC[i])
                    || !same(weatherLowC[i], o.weatherLowC[i]) || !same(weatherUvMax[i], o.weatherUvMax[i])
                    || weatherSunriseMs[i] != o.weatherSunriseMs[i] || weatherSunsetMs[i] != o.weatherSunsetMs[i]
                    || weatherDayCode[i] != o.weatherDayCode[i] || weatherDayPrecipPct[i] != o.weatherDayPrecipPct[i]) {
                return true;
            }
        }
        for (int i = 0; i < Math.min(weatherHourCount, WEATHER_HOURS_MAX); i++) {
            if (weatherHourAtMs[i] != o.weatherHourAtMs[i] || !same(weatherHourTempC[i], o.weatherHourTempC[i])
                    || weatherHourCode[i] != o.weatherHourCode[i] || weatherHourPrecipPct[i] != o.weatherHourPrecipPct[i]
                    || weatherHourIsDay[i] != o.weatherHourIsDay[i]) {
                return true;
            }
        }
        return false;
    }

    // ── Parcel ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int sections = changed & SECTIONS_ALL;
        p.writeLong(seq);
        p.writeLong(atMs);
        p.writeInt(sections);
        for (int bit = 0; bit < SECTION_COUNT; bit++) {
            int s = 1 << bit;
            if ((sections & s) == 0) continue;
            int start = WidgetParcels.begin(p);
            writeSection(p, s);
            WidgetParcels.end(p, start);
        }
    }

    private void writeSection(Parcel p, int s) {
        switch (s) {
            case SECTION_TRIP:
                p.writeInt(tripLive); p.writeLong(tripStartMs); p.writeLong(tripEndMs); p.writeFloat(tripKm);
                p.writeInt(tripMinutes); p.writeFloat(tripKwh); p.writeInt(tripWhPerKm); p.writeFloat(tripAvgKmh);
                p.writeInt(tripTopKmh); p.writeFloat(tripCost); p.writeString(tripCurrency); p.writeInt(tripScore);
                p.writeInt(tripSocStart); p.writeInt(tripSocEnd); p.writeInt(tripSparkKind);
                WidgetParcels.writeFloats(p, tripSpark, tripSparkCount);
                p.writeInt(tripUsualWhPerKm); p.writeInt(tripEngine);
                break;
            case SECTION_CHARGE:
                p.writeInt(chargeActive); p.writeInt(chargePlugged); p.writeInt(chargeDc); p.writeLong(chargeStartMs);
                p.writeFloat(chargeAddedKwh); p.writeFloat(chargePeakKw); p.writeInt(chargeAddedKm);
                p.writeFloat(chargeCost); p.writeString(chargeCurrency); p.writeFloat(chargePricePerKwh);
                p.writeInt(chargeMinutesLeft); p.writeInt(chargeBatteryTempC); p.writeString(chargeSite);
                p.writeInt(chargeTargetPct); p.writeInt(chargeTargetSupported); p.writeInt(batteryHeating);
                WidgetParcels.writeFloats(p, chargeCurve, chargeCurveCount);
                break;
            case SECTION_DEPART:
                p.writeInt(departScheduled); p.writeLong(departAtMs); p.writeFloat(departCabinC);
                p.writeInt(departBatteryWarm); p.writeInt(chargeScheduleEnabled); p.writeInt(chargeStartMin);
                p.writeInt(chargeEndMin); p.writeInt(chargeToFull);
                break;
            case SECTION_RANGE:
                p.writeInt(calibratedKm);
                p.writeString(tyrePressureUnit);
                p.writeString(distanceUnit); p.writeString(temperatureUnit); // lv2-units: appended
                break;
            case SECTION_PLACES: {
                int n = Math.min(placeCount, PLACES_MAX);
                p.writeInt(n);
                for (int i = 0; i < n; i++) {
                    p.writeString(placeName[i]); p.writeString(placeDetail[i]); p.writeInt(placeKind[i]);
                    p.writeString(placeQuery[i]);
                }
                p.writeString(hereName);
                break;
            }
            case SECTION_SHORTCUTS:
                for (int i = 0; i < SHORTCUTS; i++) {
                    p.writeString(shortcutId[i]); p.writeString(shortcutName[i]); p.writeString(shortcutGlyph[i]);
                    p.writeInt(shortcutFlags[i]);
                }
                break;
            case SECTION_SEATS: {
                int n = Math.min(seatCount, SEATS_MAX);
                p.writeInt(n);
                for (int i = 0; i < n; i++) { p.writeString(seatId[i]); p.writeString(seatName[i]); }
                p.writeInt(seatsBlocked); p.writeString(seatsBlockReason);
                break;
            }
            case SECTION_WEATHER: {
                // lv2-weather. Fields are only ever appended at the section's end (never inside a day or an hour).
                p.writeInt(weatherStatus); p.writeLong(weatherAtMs);
                p.writeFloat(weatherTempC); p.writeFloat(weatherFeelsC); p.writeFloat(weatherWindKmh);
                p.writeFloat(weatherPrecipMm); p.writeFloat(weatherUv);
                p.writeInt(weatherCode); p.writeInt(weatherIsDay); p.writeInt(weatherWindDeg); p.writeInt(weatherHumidityPct);
                p.writeInt(weatherCloudPct); p.writeInt(weatherVisibilityM); p.writeInt(weatherUtcOffsetMin);
                int days = Math.max(0, Math.min(weatherDayCount, WEATHER_DAYS));
                p.writeInt(days);
                for (int i = 0; i < days; i++) {
                    p.writeLong(weatherDayAtMs[i]); p.writeFloat(weatherHighC[i]); p.writeFloat(weatherLowC[i]);
                    p.writeFloat(weatherUvMax[i]); p.writeLong(weatherSunriseMs[i]); p.writeLong(weatherSunsetMs[i]);
                    p.writeInt(weatherDayCode[i]); p.writeInt(weatherDayPrecipPct[i]);
                }
                int hours = Math.max(0, Math.min(weatherHourCount, WEATHER_HOURS_MAX));
                p.writeInt(hours);
                for (int i = 0; i < hours; i++) {
                    p.writeLong(weatherHourAtMs[i]); p.writeFloat(weatherHourTempC[i]); p.writeInt(weatherHourCode[i]);
                    p.writeInt(weatherHourPrecipPct[i]); p.writeInt(weatherHourIsDay[i]);
                }
                p.writeLong(airAtMs); p.writeFloat(airPm25); p.writeInt(airUsAqi); p.writeInt(airEuAqi);
                p.writeString(weatherPlace);
                break;
            }
            case SECTION_RECORDING:
                p.writeString(recMode); p.writeInt(recStatus);
                p.writeInt(overlayCamera); p.writeInt(overlayReplay); p.writeInt(overlayTrip);
                break;
            case SECTION_SIGNALS: {
                // lv2-widgetkeys. A reading's fields are fixed; new fields go at the section's end, after them all.
                int n = Math.max(0, Math.min(signalCount, SIGNALS_MAX));
                p.writeInt(n);
                for (int i = 0; i < n; i++) {
                    p.writeString(signalKey[i]); p.writeInt(signalKind[i]);
                    // a double's 8 bytes, as Parcel.writeDouble lays them
                    p.writeLong(Double.doubleToRawLongBits(signalValue[i])); p.writeString(signalText[i]);
                }
                break;
            }
            case SECTION_CONNECTIONS: // lv2-conn
                p.writeInt(connRadios); p.writeString(wifiSsid); p.writeInt(wifiSignalPct);
                break;
            case SECTION_VALUES: {
                // car values. A reading's fields are fixed; new fields go at the section's end, after them all.
                p.writeInt(valuesFlags); p.writeInt(valuesControls);
                int n = Math.max(0, Math.min(valueCount, VALUES_MAX));
                p.writeInt(n);
                for (int i = 0; i < n; i++) {
                    p.writeString(valueKey[i]); p.writeInt(valueKind[i]);
                    p.writeLong(Double.doubleToRawLongBits(valueNumber[i])); p.writeString(valueText[i]);
                }
                break;
            }
            case SECTION_AUDIO: {
                // audiosrc. A source's fields are fixed; new fields go at the section's end, after them all.
                int n = Math.max(0, Math.min(audioCount, AUDIO_MAX));
                p.writeInt(n);
                for (int i = 0; i < n; i++) {
                    p.writeString(audioId[i]); p.writeString(audioKind[i]); p.writeString(audioLabel[i]);
                    p.writeString(audioPkg[i]); p.writeInt(audioReady[i]);
                }
                p.writeString(audioCurrent); p.writeInt(audioPlaying); p.writeString(audioDetail); p.writeInt(audioFlags);
                break;
            }
            case SECTION_UPDATE: {
                // updnotice. The lines are a count and that many strings; new fields go at the section's end.
                p.writeString(updateVersion); p.writeInt(updateNotes);
                int n = Math.max(0, Math.min(updateLineCount, UPDATE_LINES));
                p.writeInt(n);
                for (int i = 0; i < n; i++) p.writeString(updateLines[i]);
                p.writeInt(updatePhase); p.writeInt(updatePercent); p.writeString(updateMessage);
                break;
            }
            default:
                break;
        }
    }

    private void readFrom(Parcel p) {
        seq = p.readLong();
        atMs = p.readLong();
        int sections = p.readInt();
        int known = 0;
        for (int bit = 0; bit < 32; bit++) {
            int s = 1 << bit;
            if ((sections & s) == 0) continue;
            int end = WidgetParcels.open(p);
            if (bit < SECTION_COUNT) {
                readSection(p, s, end);
                known |= s;
            }
            WidgetParcels.close(p, end);
        }
        changed = known;
    }

    private void readSection(Parcel p, int s, int end) {
        final int u = UNKNOWN;
        final float n = Float.NaN;
        switch (s) {
            case SECTION_TRIP:
                tripLive = WidgetParcels.readInt(p, end, u); tripStartMs = WidgetParcels.readLong(p, end, 0L);
                tripEndMs = WidgetParcels.readLong(p, end, 0L); tripKm = WidgetParcels.readFloat(p, end, n);
                tripMinutes = WidgetParcels.readInt(p, end, u); tripKwh = WidgetParcels.readFloat(p, end, n);
                tripWhPerKm = WidgetParcels.readInt(p, end, u); tripAvgKmh = WidgetParcels.readFloat(p, end, n);
                tripTopKmh = WidgetParcels.readInt(p, end, u); tripCost = WidgetParcels.readFloat(p, end, n);
                tripCurrency = WidgetParcels.readString(p, end); tripScore = WidgetParcels.readInt(p, end, u);
                tripSocStart = WidgetParcels.readInt(p, end, u); tripSocEnd = WidgetParcels.readInt(p, end, u);
                tripSparkKind = WidgetParcels.readInt(p, end, SPARK_NONE);
                tripSparkCount = WidgetParcels.readFloats(p, end, tripSpark);
                tripUsualWhPerKm = WidgetParcels.readInt(p, end, u); tripEngine = WidgetParcels.readInt(p, end, u);
                break;
            case SECTION_CHARGE:
                chargeActive = WidgetParcels.readInt(p, end, u); chargePlugged = WidgetParcels.readInt(p, end, u);
                chargeDc = WidgetParcels.readInt(p, end, u); chargeStartMs = WidgetParcels.readLong(p, end, 0L);
                chargeAddedKwh = WidgetParcels.readFloat(p, end, n); chargePeakKw = WidgetParcels.readFloat(p, end, n);
                chargeAddedKm = WidgetParcels.readInt(p, end, u); chargeCost = WidgetParcels.readFloat(p, end, n);
                chargeCurrency = WidgetParcels.readString(p, end); chargePricePerKwh = WidgetParcels.readFloat(p, end, n);
                chargeMinutesLeft = WidgetParcels.readInt(p, end, u); chargeBatteryTempC = WidgetParcels.readInt(p, end, u);
                chargeSite = WidgetParcels.readString(p, end); chargeTargetPct = WidgetParcels.readInt(p, end, u);
                chargeTargetSupported = WidgetParcels.readInt(p, end, u); batteryHeating = WidgetParcels.readInt(p, end, u);
                chargeCurveCount = WidgetParcels.readFloats(p, end, chargeCurve);
                break;
            case SECTION_DEPART:
                departScheduled = WidgetParcels.readInt(p, end, u); departAtMs = WidgetParcels.readLong(p, end, 0L);
                departCabinC = WidgetParcels.readFloat(p, end, n); departBatteryWarm = WidgetParcels.readInt(p, end, u);
                chargeScheduleEnabled = WidgetParcels.readInt(p, end, u); chargeStartMin = WidgetParcels.readInt(p, end, u);
                chargeEndMin = WidgetParcels.readInt(p, end, u); chargeToFull = WidgetParcels.readInt(p, end, u);
                break;
            case SECTION_RANGE:
                calibratedKm = WidgetParcels.readInt(p, end, u);
                tyrePressureUnit = WidgetParcels.readString(p, end);
                distanceUnit = WidgetParcels.readString(p, end); // lv2-units: appended
                temperatureUnit = WidgetParcels.readString(p, end);
                break;
            case SECTION_PLACES: {
                int count = WidgetParcels.readInt(p, end, 0);
                placeCount = 0;
                for (int i = 0; i < count; i++) {
                    String name = WidgetParcels.readString(p, end);
                    String detail = WidgetParcels.readString(p, end);
                    int kind = WidgetParcels.readInt(p, end, PLACE_RECENT);
                    String query = WidgetParcels.readString(p, end);
                    if (placeCount < PLACES_MAX) {
                        placeName[placeCount] = name; placeDetail[placeCount] = detail;
                        placeKind[placeCount] = kind; placeQuery[placeCount] = query;
                        placeCount++;
                    }
                }
                for (int i = placeCount; i < PLACES_MAX; i++) { placeName[i] = null; placeDetail[i] = null; placeQuery[i] = null; }
                hereName = WidgetParcels.readString(p, end);
                break;
            }
            case SECTION_SHORTCUTS:
                for (int i = 0; i < SHORTCUTS; i++) {
                    shortcutId[i] = WidgetParcels.readString(p, end); shortcutName[i] = WidgetParcels.readString(p, end);
                    shortcutGlyph[i] = WidgetParcels.readString(p, end); shortcutFlags[i] = WidgetParcels.readInt(p, end, 0);
                }
                break;
            case SECTION_SEATS: {
                int count = WidgetParcels.readInt(p, end, 0);
                seatCount = 0;
                for (int i = 0; i < count; i++) {
                    String id = WidgetParcels.readString(p, end);
                    String name = WidgetParcels.readString(p, end);
                    if (seatCount < SEATS_MAX) { seatId[seatCount] = id; seatName[seatCount] = name; seatCount++; }
                }
                for (int i = seatCount; i < SEATS_MAX; i++) { seatId[i] = null; seatName[i] = null; }
                seatsBlocked = WidgetParcels.readInt(p, end, u);
                seatsBlockReason = WidgetParcels.readString(p, end);
                break;
            }
            case SECTION_WEATHER:
                readWeather(p, end);
                break;
            case SECTION_RECORDING:
                recMode = WidgetParcels.readString(p, end); recStatus = WidgetParcels.readInt(p, end, u);
                overlayCamera = WidgetParcels.readInt(p, end, u); overlayReplay = WidgetParcels.readInt(p, end, u);
                overlayTrip = WidgetParcels.readInt(p, end, u);
                break;
            case SECTION_SIGNALS:
                readSignals(p, end);
                break;
            case SECTION_CONNECTIONS: // lv2-conn
                connRadios = WidgetParcels.readInt(p, end, 0); wifiSsid = WidgetParcels.readString(p, end);
                wifiSignalPct = WidgetParcels.readInt(p, end, u);
                break;
            case SECTION_VALUES:
                readValues(p, end);
                break;
            case SECTION_AUDIO:
                readAudio(p, end);
                break;
            case SECTION_UPDATE:
                readUpdate(p, end);
                break;
            default:
                break;
        }
    }

    // audiosrc: the least one source takes on the wire (four null strings and its readiness)
    private static final int AUDIO_MIN_BYTES = 4 * 4 + 4;

    /** audiosrc: what [writeSection] wrote; a count the section can't hold is bounded by its bytes. */
    private void readAudio(Parcel p, int end) {
        reset(SECTION_AUDIO);
        int count = WidgetParcels.readInt(p, end, 0);
        for (int i = 0; i < count && end - p.dataPosition() >= AUDIO_MIN_BYTES; i++) {
            String id = WidgetParcels.readString(p, end);
            String kind = WidgetParcels.readString(p, end);
            String label = WidgetParcels.readString(p, end);
            String pkg = WidgetParcels.readString(p, end);
            int ready = WidgetParcels.readInt(p, end, AudioSources.READY);
            // a kind from a later writer, or a malformed id, is left out
            putAudio(id, kind, label, pkg, ready);
        }
        audioCurrent = WidgetParcels.readString(p, end);
        if (!AudioSources.validId(audioCurrent)) audioCurrent = null;
        audioPlaying = WidgetParcels.readInt(p, end, UNKNOWN);
        audioDetail = AudioSources.text(WidgetParcels.readString(p, end));
        audioFlags = WidgetParcels.readInt(p, end, 0);
    }

    /**
     * updnotice: what [writeSection] wrote, cleaned as the contract says (a version that isn't one is none; lines and the
     * message are one plain line, cut to size); a count the section can't hold is bounded by its bytes.
     */
    private void readUpdate(Parcel p, int end) {
        reset(SECTION_UPDATE);
        String version = WidgetParcels.readString(p, end);
        updateVersion = WidgetsContract.validUpdateVersion(version) ? version : null;
        updateNotes = WidgetParcels.readInt(p, end, 0);
        int count = WidgetParcels.readInt(p, end, 0);
        for (int i = 0; i < count && p.dataPosition() + 4 <= end; i++) {
            String line = WidgetsContract.updateText(WidgetParcels.readString(p, end), WidgetsContract.UPDATE_LINE_MAX);
            if (line != null && updateLineCount < UPDATE_LINES) updateLines[updateLineCount++] = line;
        }
        int phase = WidgetParcels.readInt(p, end, UPDATE_IDLE);
        updatePhase = phase >= UPDATE_IDLE && phase <= UPDATE_FAILED ? phase : UPDATE_IDLE;
        int percent = WidgetParcels.readInt(p, end, UNKNOWN);
        updatePercent = percent >= 0 && percent <= 100 ? percent : UNKNOWN;
        updateMessage = WidgetsContract.updateText(WidgetParcels.readString(p, end), WidgetsContract.UPDATE_MESSAGE_MAX);
    }

    /** Car values: what [writeSection] wrote; a count the section can't hold is bounded by its bytes. */
    private void readValues(Parcel p, int end) {
        reset(SECTION_VALUES);
        valuesFlags = WidgetParcels.readInt(p, end, 0);
        valuesControls = WidgetParcels.readInt(p, end, 0);
        int count = WidgetParcels.readInt(p, end, 0);
        for (int i = 0; i < count && end - p.dataPosition() >= SIGNAL_MIN_BYTES; i++) {
            String key = WidgetParcels.readString(p, end);
            int kind = WidgetParcels.readInt(p, end, SIGNAL_NONE);
            double value = Double.longBitsToDouble(WidgetParcels.readLong(p, end, Double.doubleToRawLongBits(Double.NaN)));
            String text = WidgetParcels.readString(p, end);
            if (key == null || valueCount >= VALUES_MAX) continue;
            int k = valueCount++;
            valueKey[k] = key;
            // a kind from a later writer is no reading here
            valueKind[k] = kind == SIGNAL_NUMBER || kind == SIGNAL_YES_NO || kind == SIGNAL_TEXT ? kind : SIGNAL_NONE;
            valueNumber[k] = valueKind[k] == SIGNAL_NUMBER || valueKind[k] == SIGNAL_YES_NO ? value : Double.NaN;
            valueText[k] = valueKind[k] == SIGNAL_TEXT ? text : null;
        }
    }

    // lv2-widgetkeys: the least one reading takes on the wire (two null strings, its kind and its value)
    private static final int SIGNAL_MIN_BYTES = 4 + 4 + 8 + 4;

    /** lv2-widgetkeys: what [writeSection] wrote; a count the section can't hold is bounded by its bytes. */
    private void readSignals(Parcel p, int end) {
        reset(SECTION_SIGNALS);
        int count = WidgetParcels.readInt(p, end, 0);
        for (int i = 0; i < count && end - p.dataPosition() >= SIGNAL_MIN_BYTES; i++) {
            String key = WidgetParcels.readString(p, end);
            int kind = WidgetParcels.readInt(p, end, SIGNAL_NONE);
            double value = Double.longBitsToDouble(WidgetParcels.readLong(p, end, Double.doubleToRawLongBits(Double.NaN)));
            String text = WidgetParcels.readString(p, end);
            if (key == null || signalCount >= SIGNALS_MAX) continue;
            int k = signalCount++;
            signalKey[k] = key;
            // a kind from a later writer is no reading here
            signalKind[k] = kind == SIGNAL_NUMBER || kind == SIGNAL_YES_NO || kind == SIGNAL_TEXT ? kind : SIGNAL_NONE;
            signalValue[k] = signalKind[k] == SIGNAL_NUMBER || signalKind[k] == SIGNAL_YES_NO ? value : Double.NaN;
            signalText[k] = signalKind[k] == SIGNAL_TEXT ? text : null;
        }
    }

    // lv2-weather: a day and an hour on the wire (their fields are fixed; new ones go at the section's end)
    private static final int WEATHER_DAY_BYTES = 8 + 4 + 4 + 4 + 8 + 8 + 4 + 4;
    private static final int WEATHER_HOUR_BYTES = 8 + 4 + 4 + 4 + 4;

    /** lv2-weather: what [writeSection] wrote; a shorter (older) section leaves the rest unknown. */
    private void readWeather(Parcel p, int end) {
        final int u = UNKNOWN;
        final float n = Float.NaN;
        reset(SECTION_WEATHER);
        weatherStatus = WidgetParcels.readInt(p, end, u); weatherAtMs = WidgetParcels.readLong(p, end, 0L);
        weatherTempC = WidgetParcels.readFloat(p, end, n); weatherFeelsC = WidgetParcels.readFloat(p, end, n);
        weatherWindKmh = WidgetParcels.readFloat(p, end, n); weatherPrecipMm = WidgetParcels.readFloat(p, end, n);
        weatherUv = WidgetParcels.readFloat(p, end, n);
        weatherCode = WidgetParcels.readInt(p, end, u); weatherIsDay = WidgetParcels.readInt(p, end, u);
        weatherWindDeg = WidgetParcels.readInt(p, end, u); weatherHumidityPct = WidgetParcels.readInt(p, end, u);
        weatherCloudPct = WidgetParcels.readInt(p, end, u); weatherVisibilityM = WidgetParcels.readInt(p, end, u);
        weatherUtcOffsetMin = WidgetParcels.readInt(p, end, 0);
        int days = WidgetParcels.readInt(p, end, 0);
        weatherDayCount = 0;
        for (int i = 0; i < days && end - p.dataPosition() >= WEATHER_DAY_BYTES; i++) {
            long at = WidgetParcels.readLong(p, end, 0L);
            float high = WidgetParcels.readFloat(p, end, n), low = WidgetParcels.readFloat(p, end, n);
            float uv = WidgetParcels.readFloat(p, end, n);
            long rise = WidgetParcels.readLong(p, end, 0L), set = WidgetParcels.readLong(p, end, 0L);
            int code = WidgetParcels.readInt(p, end, u), precip = WidgetParcels.readInt(p, end, u);
            if (weatherDayCount < WEATHER_DAYS) {
                int k = weatherDayCount++;
                weatherDayAtMs[k] = at; weatherHighC[k] = high; weatherLowC[k] = low; weatherUvMax[k] = uv;
                weatherSunriseMs[k] = rise; weatherSunsetMs[k] = set; weatherDayCode[k] = code; weatherDayPrecipPct[k] = precip;
            }
        }
        int hours = WidgetParcels.readInt(p, end, 0);
        weatherHourCount = 0;
        for (int i = 0; i < hours && end - p.dataPosition() >= WEATHER_HOUR_BYTES; i++) {
            long at = WidgetParcels.readLong(p, end, 0L);
            float temp = WidgetParcels.readFloat(p, end, n);
            int code = WidgetParcels.readInt(p, end, u), precip = WidgetParcels.readInt(p, end, u);
            int day = WidgetParcels.readInt(p, end, u);
            if (weatherHourCount < WEATHER_HOURS_MAX) {
                int k = weatherHourCount++;
                weatherHourAtMs[k] = at; weatherHourTempC[k] = temp; weatherHourCode[k] = code;
                weatherHourPrecipPct[k] = precip; weatherHourIsDay[k] = day;
            }
        }
        airAtMs = WidgetParcels.readLong(p, end, 0L); airPm25 = WidgetParcels.readFloat(p, end, n);
        airUsAqi = WidgetParcels.readInt(p, end, u); airEuAqi = WidgetParcels.readInt(p, end, u);
        weatherPlace = WidgetParcels.readString(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<WidgetsState> CREATOR = new Creator<WidgetsState>() {
        @Override
        public WidgetsState createFromParcel(Parcel in) {
            WidgetsState s = new WidgetsState();
            s.readFrom(in);
            return s;
        }

        @Override
        public WidgetsState[] newArray(int size) {
            return new WidgetsState[size];
        }
    };

    private static boolean same(float a, float b) {
        return Float.floatToIntBits(a) == Float.floatToIntBits(b);
    }

    private static boolean same(float[] a, int an, float[] b, int bn) {
        if (an != bn) return false;
        for (int i = 0; i < an; i++) if (!same(a[i], b[i])) return false;
        return true;
    }

    @NonNull
    @Override
    public String toString() {
        return "WidgetsState{seq=" + seq + " changed=0x" + Integer.toHexString(changed) + " trip=" + tripKm + "km live="
                + tripLive + " charge=" + chargeActive + " " + chargeAddedKwh + "kWh depart=" + departAtMs + " range="
                + calibratedKm + " places=" + placeCount + " seats=" + seatCount + " weather=" + weatherStatus + "/"
                + weatherCode + " rec=" + recMode + "/" + recStatus + " signals=" + signalCount + " radios=" + connRadios + " values=" + valueCount + " audio=" + audioCount
                + " update=" + updateVersion + "/" + updatePhase + "}";
    }
}
