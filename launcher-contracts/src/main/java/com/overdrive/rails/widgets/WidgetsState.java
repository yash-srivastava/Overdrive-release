package com.overdrive.rails.widgets;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * What the launcher's home widgets need beyond the vehicle snapshot, in sections ({@code SECTION_*}): the last or live
 * trip, the charging session, the next departure, the learned range, destinations, the shortcut keys and the seat
 * positions. Core sends only the sections that changed ({@link #changed}), a few times a minute at most; a client
 * merges them with {@link #copyFrom}.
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
    public static final int SECTION_COUNT = 7;
    public static final int SECTIONS_ALL = (1 << SECTION_COUNT) - 1;

    public static final int SPARK_MAX = 32;
    public static final int CURVE_MAX = 48;
    public static final int PLACES_MAX = 8;
    public static final int SHORTCUTS = 3;
    public static final int SEATS_MAX = 6;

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

    public WidgetsState() {
        reset(SECTIONS_ALL);
    }

    /** Sets the fields of {@code sections} unknown. */
    public void reset(int sections) {
        if ((sections & SECTION_TRIP) != 0) {
            tripLive = UNKNOWN; tripStartMs = 0L; tripEndMs = 0L; tripKm = Float.NaN; tripMinutes = UNKNOWN;
            tripKwh = Float.NaN; tripWhPerKm = UNKNOWN; tripAvgKmh = Float.NaN; tripTopKmh = UNKNOWN;
            tripCost = Float.NaN; tripCurrency = null; tripScore = UNKNOWN; tripSocStart = UNKNOWN; tripSocEnd = UNKNOWN;
            tripSparkKind = SPARK_NONE; tripSparkCount = 0;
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
    }

    /** The sections whose fields differ from {@code o}. */
    public int differingSections(@NonNull WidgetsState o) {
        int mask = 0;
        if (tripLive != o.tripLive || tripStartMs != o.tripStartMs || tripEndMs != o.tripEndMs || !same(tripKm, o.tripKm)
                || tripMinutes != o.tripMinutes || !same(tripKwh, o.tripKwh) || tripWhPerKm != o.tripWhPerKm
                || !same(tripAvgKmh, o.tripAvgKmh) || tripTopKmh != o.tripTopKmh || !same(tripCost, o.tripCost)
                || !Objects.equals(tripCurrency, o.tripCurrency) || tripScore != o.tripScore
                || tripSocStart != o.tripSocStart || tripSocEnd != o.tripSocEnd || tripSparkKind != o.tripSparkKind
                || !same(tripSpark, tripSparkCount, o.tripSpark, o.tripSparkCount)) {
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
        return mask;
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
            default:
                break;
        }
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
                + calibratedKm + " places=" + placeCount + " seats=" + seatCount + "}";
    }
}
