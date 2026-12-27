package com.overdrive.app.rails.widgets;

import com.overdrive.app.byd.BodyworkSeatProbe;
import com.overdrive.app.byd.PositionStore;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

import static com.overdrive.rails.widgets.WidgetsState.NO;
import static com.overdrive.rails.widgets.WidgetsState.UNKNOWN;
import static com.overdrive.rails.widgets.WidgetsState.YES;

/**
 * Reads the widgets extension's sections from core's own stores, each the way the app's pages read it (the trip and
 * charging tables, the charge and climate schedules, the learned range, the owner's zones, the shortcut keys and the
 * seat positions). Fail soft: a section that can't be read keeps its unknowns; nothing is ever guessed. Runs on the
 * extension's worker thread; some reads take the stores' own locks or touch the cloud, never the main thread.
 */
final class WidgetsSources {
    private final DaemonLogger log;

    // the trip whose speed profile the sparkline shows, read once per trip
    private long sparkTripId = Long.MIN_VALUE;
    private final float[] spark = new float[WidgetsState.SPARK_MAX];
    private int sparkCount;

    // the running session's power, one sample per CURVE_STEP_MS
    private long curveSession = -1L;
    private long curveAt;
    private final float[] curve = new float[WidgetsState.CURVE_MAX];
    private int curveCount;

    // climate bookings come from the cloud: kept between (rare) reads
    private long bookingAtMs;
    private float bookingTempC = Float.NaN;
    private boolean bookingKnown;

    WidgetsSources(DaemonLogger log) {
        this.log = log;
    }

    // ── TRIP ─────────────────────────────────────────────────────────────────────────────────────────────────────

    void trip(WidgetsState out) {
        com.overdrive.app.trips.TripAnalyticsManager tam = com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
        if (tam == null) {
            out.reset(WidgetsState.SECTION_TRIP);
            return;
        }
        com.overdrive.app.trips.TripRecord live = null;
        try {
            // priced, as the launcher summary reads it: the plain snapshot has no cost until the trip is saved
            live = tam.getPricedLiveTripSnapshot();
        } catch (Throwable ignored) {
            // no live trip
        }
        com.overdrive.app.trips.TripRecord trip = live;
        if (trip == null) {
            com.overdrive.app.trips.TripRecord ended = null;
            try {
                ended = tam.getLastEndedSnapshot();
            } catch (Throwable ignored) {
                // none in memory
            }
            com.overdrive.app.trips.TripRecord stored = null;
            try {
                com.overdrive.app.trips.TripDatabase db = tam.getDatabase();
                List<com.overdrive.app.trips.TripRecord> recent = db != null ? db.getTripsWithoutMoments(365, 1, 0) : null;
                if (recent != null && !recent.isEmpty()) {
                    stored = recent.get(0);
                    com.overdrive.app.trips.TripApiHandler.enrichTripEnergy(stored, tam.getConfig());
                    if (stored.tripCost > 0 && (stored.currency == null || stored.currency.isEmpty()) && tam.getConfig() != null) {
                        stored.currency = tam.getConfig().getCurrency();
                    }
                }
            } catch (Throwable t) {
                warnOnce("trips table", t);
            }
            trip = ended != null && (stored == null || stored.startTime < ended.startTime) ? ended : stored;
        }
        out.reset(WidgetsState.SECTION_TRIP);
        if (trip == null) return;
        out.tripLive = live != null ? YES : NO;
        out.tripStartMs = trip.startTime;
        out.tripEndMs = live != null ? 0L : trip.endTime;
        out.tripKm = finite(trip.distanceKm) && trip.distanceKm >= 0 ? round(trip.distanceKm, 10) : Float.NaN;
        out.tripMinutes = trip.durationSeconds >= 0 ? trip.durationSeconds / 60 : UNKNOWN;
        double kwh = 0;
        try {
            kwh = trip.getResolvedEnergyKwh();
        } catch (Throwable ignored) {
            // no energy figure
        }
        out.tripKwh = kwh > 0 && finite(kwh) ? round(kwh, 10) : Float.NaN;
        out.tripWhPerKm = trip.energyPerKm > 0 && finite(trip.energyPerKm) ? (int) Math.round(trip.energyPerKm * 1000.0) : UNKNOWN;
        out.tripAvgKmh = trip.avgSpeedKmh > 0 ? round(trip.avgSpeedKmh, 10) : Float.NaN;
        out.tripTopKmh = trip.maxSpeedKmh > 0 ? trip.maxSpeedKmh : UNKNOWN;
        out.tripCost = trip.tripCost > 0 && finite(trip.tripCost) ? round(trip.tripCost, 100) : Float.NaN;
        out.tripCurrency = trip.currency != null && !trip.currency.isEmpty() ? trip.currency : null;
        int score = 0;
        try {
            score = trip.getOverallScore();
        } catch (Throwable ignored) {
            // unscored
        }
        out.tripScore = score > 0 ? score : UNKNOWN;
        out.tripSocStart = trip.socStart > 0 ? (int) Math.round(trip.socStart) : UNKNOWN;
        out.tripSocEnd = trip.socEnd > 0 ? (int) Math.round(trip.socEnd) : UNKNOWN;
        // what the card's word for the consumption goes by, as the trip widget's does (#2749)
        Boolean engine = trip.engineRan();
        out.tripEngine = engine == null ? UNKNOWN : engine ? YES : NO;
        try {
            com.overdrive.app.trips.RangeEstimator re = tam.getRangeEstimator();
            Integer usual = re != null ? re.efficiencyBaselineWhPerKm(live != null ? 0L : trip.endTime) : null;
            if (usual != null) out.tripUsualWhPerKm = usual;
        } catch (Throwable t) {
            warnOnce("usual consumption", t);
        }
        // the speed along a finished trip, from its 1 Hz telemetry: read once per trip
        if (live == null && trip.id != sparkTripId) {
            sparkTripId = trip.id;
            sparkCount = readSpark(trip);
        }
        if (live == null && sparkCount >= 2) {
            out.tripSparkKind = WidgetsState.SPARK_SPEED;
            System.arraycopy(spark, 0, out.tripSpark, 0, sparkCount);
            out.tripSparkCount = sparkCount;
        }
    }

    private int readSpark(com.overdrive.app.trips.TripRecord trip) {
        try {
            String path = trip.telemetryFilePath;
            if (path == null || path.isEmpty()) return 0;
            File f = new File(path);
            if (!f.isFile() || f.length() > 8L * 1024 * 1024) return 0;
            List<com.overdrive.app.trips.TelemetrySample> samples = com.overdrive.app.trips.TelemetryStore.readFromFile(f);
            int n = samples != null ? samples.size() : 0;
            if (n < 2) return 0;
            int bins = Math.min(WidgetsState.SPARK_MAX, n);
            for (int b = 0; b < bins; b++) {
                int from = (int) ((long) b * n / bins);
                int to = Math.max(from + 1, (int) ((long) (b + 1) * n / bins));
                double sum = 0;
                for (int i = from; i < to; i++) sum += Math.max(0, samples.get(i).speedKmh);
                spark[b] = (float) (sum / (to - from));
            }
            return bins;
        } catch (Throwable t) {
            warnOnce("trip telemetry", t);
            return 0;
        }
    }

    // ── CHARGE ───────────────────────────────────────────────────────────────────────────────────────────────────

    void charge(WidgetsState out, long nowWall) {
        out.reset(WidgetsState.SECTION_CHARGE);
        boolean active = false;
        boolean plugged = false;
        double kw = Double.NaN;
        try {
            active = com.overdrive.app.monitor.ChargingDetector.getInstance().isCharging();
        } catch (Throwable ignored) {
            // unknown
        }
        try {
            com.overdrive.app.monitor.VehicleDataMonitor vm = com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
            com.overdrive.app.monitor.ChargingStateData cs = vm != null ? vm.getChargingState() : null;
            if (cs != null) {
                // a CV taper is charging, though the fused verdict calls the session finished
                if (!active && cs.isTaperCharging) active = true;
                if (finite(cs.chargingPowerKW) && cs.chargingPowerKW >= 0 && cs.chargingPowerKW <= 500 && !cs.isEstimated) {
                    kw = cs.chargingPowerKW;
                }
            }
        } catch (Throwable ignored) {
            // unknown
        }
        JSONObject row = null;
        try {
            com.overdrive.app.monitor.SocHistoryDatabase db = com.overdrive.app.monitor.SocHistoryDatabase.getInstance();
            if (db != null) {
                com.overdrive.app.charging.ChargingApiHandler.LivePublication live =
                        com.overdrive.app.charging.ChargingApiHandler.readLivePublication(db);
                plugged = live.plugged || live.charging;
                if (!active && live.charging) active = true;
                if (live.timeToFullMin > 0) out.chargeMinutesLeft = live.timeToFullMin;
                if (active) {
                    JSONArray rows = db.getChargingSessionsV2(7, 1, 0);
                    JSONObject r = rows != null ? rows.optJSONObject(0) : null;
                    if (r != null && r.optBoolean("inProgress", false) && (r.optBoolean("chargingNow", false) || live.charging)) row = r;
                    double liveKwh = live.sessionKwh > 0 ? live.sessionKwh : 0;
                    boolean poisoned = row != null && "poisoned".equals(row.optString("powerDataQuality", ""));
                    double rowKwh = positive(row, "energyAdded");
                    if (!poisoned && rowKwh > 0) out.chargeAddedKwh = round(rowKwh, 10);
                    else if (!poisoned && liveKwh > 0) out.chargeAddedKwh = round(liveKwh, 10);
                }
            }
        } catch (Throwable t) {
            warnOnce("charging tables", t);
        }
        out.chargeActive = active ? YES : NO;
        out.chargePlugged = plugged || active ? YES : NO;
        if (row != null) {
            long start = row.optLong("startTime", 0L);
            out.chargeStartMs = start > 0 ? start : 0L;
            double peak = positive(row, "peakPower");
            if (peak > 0) out.chargePeakKw = round(peak, 10);
            double range = positive(row, "rangeGained");
            if (range > 0) out.chargeAddedKm = (int) Math.round(range);
            double cost = positive(row, "cost");
            if (cost > 0) out.chargeCost = round(cost, 100);
            String currency = row.isNull("currency") ? "" : row.optString("currency", "");
            out.chargeCurrency = currency.isEmpty() ? null : currency;
            double rate = positive(row, "electricityRate");
            if (rate > 0) out.chargePricePerKwh = round(rate, 1000);
            if (out.chargeMinutesLeft == UNKNOWN && row.optInt("timeToFullMin", -1) > 0) out.chargeMinutesLeft = row.optInt("timeToFullMin");
            int temp = row.optInt("tempHigh", Integer.MIN_VALUE);
            if (temp != Integer.MIN_VALUE && temp > -40 && temp < 90) out.chargeBatteryTempC = temp;
            String place = row.isNull("placeLabel") ? "" : row.optString("placeLabel", "");
            out.chargeSite = place.isEmpty() ? null : place;
            if (row.has("isDc") && !row.isNull("isDc")) out.chargeDc = row.optBoolean("isDc") ? YES : NO;
        }
        // the session's power over time, sampled here: core stores only the peak
        long session = out.chargeStartMs > 0 ? out.chargeStartMs : (active ? curveSession : -1L);
        if (!active) {
            curveSession = -1L;
            curveCount = 0;
        } else {
            if (session != curveSession) {
                curveSession = session;
                curveCount = 0;
                curveAt = 0L;
            }
            if (finite(kw) && kw > 0 && nowWall - curveAt >= CURVE_STEP_MS) {
                curveAt = nowWall;
                if (curveCount == curve.length) {
                    // full: keep every other sample, so the curve keeps covering the whole session
                    for (int i = 0; i < curve.length / 2; i++) curve[i] = curve[i * 2];
                    curveCount = curve.length / 2;
                }
                curve[curveCount++] = (float) kw;
            }
        }
        System.arraycopy(curve, 0, out.chargeCurve, 0, curveCount);
        out.chargeCurveCount = curveCount;
        try {
            com.overdrive.app.byd.BydDataCollector col = com.overdrive.app.byd.BydDataCollector.getInstance();
            Boolean supported = col.isChargeCapSupported();
            int pct = col.getChargeCapPercent();
            out.chargeTargetSupported = supported == null ? UNKNOWN : supported ? YES : NO;
            out.chargeTargetPct = Boolean.TRUE.equals(supported) && pct >= 50 && pct <= 100 ? pct : UNKNOWN;
        } catch (Throwable ignored) {
            // unknown
        }
        try {
            Boolean heating = com.overdrive.app.server.VehicleControlApiHandler.batteryHeating(
                    com.overdrive.app.byd.BydDataCollector.getInstance().getData(),
                    com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getSnapshot(), nowWall);
            if (heating != null) out.batteryHeating = heating ? YES : NO;
        } catch (Throwable ignored) {
            // unknown
        }
    }

    // ── DEPART ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** The charge schedule from its cache; the climate booking from the cloud only when [readCloud]. */
    void depart(WidgetsState out, boolean readCloud, long nowWall) {
        out.reset(WidgetsState.SECTION_DEPART);
        String vin = null;
        boolean cloud = false;
        try {
            com.overdrive.app.byd.cloud.BydCloudConfig cfg = com.overdrive.app.byd.cloud.BydCloudConfig.fromUnifiedConfig();
            vin = cfg.vin;
            cloud = cfg.isConfigured() && vin != null && !vin.isEmpty();
        } catch (Throwable ignored) {
            // no cloud
        }
        if (cloud) {
            try {
                JSONObject cached = com.overdrive.app.byd.cloud.SmartChargeCache.getSnapshot(vin);
                if (cached.has("enabled") && !cached.isNull("enabled")) {
                    out.chargeScheduleEnabled = cached.optBoolean("enabled") ? YES : NO;
                }
                out.chargeStartMin = hhmm(cached.optString("startChargeTime", ""));
                String end = cached.optString("endChargeTime", "");
                if ("full".equalsIgnoreCase(end)) out.chargeToFull = YES;
                else { out.chargeEndMin = hhmm(end); out.chargeToFull = out.chargeEndMin == UNKNOWN ? UNKNOWN : NO; }
            } catch (Throwable t) {
                warnOnce("charge schedule", t);
            }
            if (readCloud) readBookings(vin, nowWall);
        }
        if (bookingKnown) {
            boolean upcoming = bookingAtMs > nowWall - 60_000L;
            out.departScheduled = upcoming ? YES : NO;
            if (upcoming) {
                out.departAtMs = bookingAtMs;
                out.departCabinC = bookingTempC;
            }
        } else {
            out.departScheduled = cloud ? UNKNOWN : NO;
        }
    }

    /** BYD cloud BOOKINGAIR: the next booking's time and cabin temperature (°C = raw + 14). Network I/O. */
    private void readBookings(String vin, long nowWall) {
        try {
            com.overdrive.app.byd.cloud.BydCloudClient client =
                    com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getSharedClient();
            if (client == null) return;
            JSONObject list = client.fetchClimateBookingList(vin);
            JSONArray info = list != null ? list.optJSONArray("listInfo") : null;
            long best = 0L;
            float temp = Float.NaN;
            for (int i = 0; info != null && i < info.length(); i++) {
                JSONObject b = info.optJSONObject(i);
                if (b == null) continue;
                long s = b.optLong("bookingTime", b.optLong("bookTime", b.optLong("appointmentTime", 0L)));
                long ms = s > 10_000_000_000L ? s : s * 1000L;
                if (ms <= nowWall - 60_000L) continue;
                if (best == 0L || ms < best) {
                    best = ms;
                    int raw = b.optInt("mainSettingTemp", Integer.MIN_VALUE);
                    temp = raw != Integer.MIN_VALUE && raw > 0 && raw < 40 ? raw + 14f : Float.NaN;
                }
            }
            bookingKnown = true;
            bookingAtMs = best;
            bookingTempC = temp;
        } catch (Throwable t) {
            // an asleep car or a network blip: keep what we had
            warnOnce("climate bookings", t);
        }
    }

    // ── RANGE ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** The learned electric range; false while the trip history or the battery reading isn't there yet after a start. */
    boolean range(WidgetsState out) {
        out.reset(WidgetsState.SECTION_RANGE);
        units(out); // lv2-fixmisc, lv2-units
        try {
            com.overdrive.app.trips.TripAnalyticsManager tam = com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
            com.overdrive.app.trips.RangeEstimator re = tam != null ? tam.getRangeEstimator() : null;
            if (re == null) return false;
            com.overdrive.app.byd.BydVehicleData vd = com.overdrive.app.byd.BydDataCollector.getInstance().getData();
            double soc = vd != null ? vd.socPercent : Double.NaN;
            double temp = vd != null && finite(vd.outsideTempC) ? vd.outsideTempC : 20.0;
            if (!finite(soc) || soc <= 0) return false;
            com.overdrive.app.trips.RangeEstimate est = re.estimate(soc, temp, tam.getLiveTripSnapshot());
            if (est != null && finite(est.predictedRangeKm) && est.predictedRangeKm > 0) out.calibratedKm = (int) Math.round(est.predictedRangeKm);
        } catch (Throwable t) {
            warnOnce("range", t);
        }
        return true;
    }

    // lv2-units: the car's temperature unit as last read, kept while the car can't say
    @androidx.annotation.Nullable private String carTemperatureUnit;

    /**
     * lv2-units: the units the launcher shows readings in (in RANGE): OverDrive's own settings and the car's
     * temperature unit. Cheap (the config's cache, the collector's latest data), so the feed reads them every couple
     * of seconds and a change shows at once.
     */
    void units(WidgetsState out) {
        settingsUnits(out);
        try {
            com.overdrive.app.byd.BydVehicleData vd = com.overdrive.app.byd.BydDataCollector.getInstance().getData();
            String unit = vd != null ? temperatureUnit(vd.tempUnit, vd.acSetpointDriver, vd.acSetpointPassenger) : null;
            if (unit != null) carTemperatureUnit = unit;
        } catch (Throwable t) {
            warnOnce("temperature unit", t);
        }
        out.temperatureUnit = carTemperatureUnit;
    }

    /**
     * lv2-units: OverDrive's own units: tyre pressures as its notification settings show them, distances and speeds
     * in its Trips setting's km or miles (tripAnalytics.distanceUnit, which the map and the cluster overlay follow).
     */
    void settingsUnits(WidgetsState out) {
        try {
            JSONObject cfg = com.overdrive.app.config.UnifiedConfigManager.loadConfig();
            out.tyrePressureUnit = com.overdrive.app.config.UnifiedConfigManager.INSTANCE.getTyrePressureUnit(cfg);
            JSONObject trips = cfg.optJSONObject("tripAnalytics");
            out.distanceUnit = trips != null && WidgetsState.UNIT_MI.equals(trips.optString("distanceUnit"))
                    ? WidgetsState.UNIT_MI : WidgetsState.UNIT_KM;
        } catch (Throwable t) {
            warnOnce("units", t);
        }
    }

    /**
     * lv2-units: the car's temperature display unit from its climate, or null when it doesn't say. A setpoint decides
     * on its own: the dial reads 17..33 in Celsius and 64..91 in Fahrenheit, never both. Without one, the unit getter
     * (0 Fahrenheit, else Celsius) counts only for Celsius: a dormant getter also reads 0, so Fahrenheit needs a dial
     * in its band, as Custom Layouts asks too.
     */
    @androidx.annotation.Nullable
    static String temperatureUnit(int unit, int driverSetpoint, int passengerSetpoint) {
        String dial = dialUnit(driverSetpoint);
        if (dial == null) dial = dialUnit(passengerSetpoint);
        if (dial != null) return dial;
        if (unit == com.overdrive.app.byd.BydVehicleData.UNAVAILABLE
                || unit == com.overdrive.app.byd.BydDataCollector.TEMP_UNIT_FAHRENHEIT) {
            return null;
        }
        return WidgetsState.UNIT_C;
    }

    @androidx.annotation.Nullable
    private static String dialUnit(int setpoint) {
        if (setpoint >= com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MIN_C
                && setpoint <= com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MAX_C) {
            return WidgetsState.UNIT_C;
        }
        if (setpoint >= com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MIN_F
                && setpoint <= com.overdrive.app.byd.BydDataCollector.AC_SETPOINT_MAX_F) {
            return WidgetsState.UNIT_F;
        }
        return null;
    }

    // ── PLACES ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** The owner's named zones (OverDrive's safe locations), home and work first, and the one the car is in. */
    void places(WidgetsState out) {
        out.reset(WidgetsState.SECTION_PLACES);
        try {
            com.overdrive.app.surveillance.SafeLocationManager m = com.overdrive.app.surveillance.SafeLocationManager.getInstance();
            List<com.overdrive.app.surveillance.SafeLocation> zones = m.getZones();
            String here = m.isInSafeZone() ? m.getCurrentZoneName() : null;
            out.hereName = here != null && !here.trim().isEmpty() ? here.trim() : null;
            int n = 0;
            for (int pass = 0; pass < 2 && zones != null; pass++) {
                for (com.overdrive.app.surveillance.SafeLocation z : zones) {
                    if (n >= WidgetsState.PLACES_MAX) break;
                    String name = z.getName() != null ? z.getName().trim() : "";
                    if (name.isEmpty()) continue;
                    int kind = kindOf(name);
                    boolean first = kind == WidgetsState.PLACE_HOME || kind == WidgetsState.PLACE_WORK;
                    if ((pass == 0) != first) continue;
                    out.placeName[n] = name;
                    out.placeDetail[n] = null;
                    out.placeKind[n] = kind;
                    out.placeQuery[n] = String.format(Locale.ROOT, "%.6f,%.6f", z.getLatitude(), z.getLongitude());
                    n++;
                }
            }
            out.placeCount = n;
        } catch (Throwable t) {
            warnOnce("places", t);
        }
    }

    // The owner's own zone names, English or French (the French app names a new zone "Domicile").
    private static final String[] HOME_NAMES = {"home", "domicile", "maison"};
    private static final String[] WORK_NAMES = {"work", "travail", "bureau"};

    static int kindOf(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (named(n, HOME_NAMES)) return WidgetsState.PLACE_HOME;
        if (n.equals("office") || named(n, WORK_NAMES)) return WidgetsState.PLACE_WORK;
        return WidgetsState.PLACE_SAVED;
    }

    private static boolean named(String n, String[] words) {
        for (String w : words) if (n.equals(w) || n.startsWith(w + " ")) return true;
        return false;
    }

    // ── SHORTCUTS ────────────────────────────────────────────────────────────────────────────────────────────────

    /** The glass shortcut keys: the owner's three slots, checked against the automations that exist. */
    void shortcuts(WidgetsState out) {
        out.reset(WidgetsState.SECTION_SHORTCUTS);
        try {
            JSONObject cfg = com.overdrive.app.config.UnifiedConfigManager.loadConfig();
            JSONObject gw = cfg != null ? cfg.optJSONObject("glassWidgets") : null;
            JSONArray slots = gw != null ? gw.optJSONArray("shortcuts") : null;
            JSONArray all = com.overdrive.app.automation.Automations.listForShortcuts();
            for (int i = 0; i < WidgetsState.SHORTCUTS; i++) {
                JSONObject s = slots != null ? slots.optJSONObject(i) : null;
                String id = s != null && !s.isNull("id") ? s.optString("id", "") : "";
                if (id.isEmpty()) continue;
                JSONObject a = find(all, id);
                out.shortcutId[i] = id;
                out.shortcutName[i] = a != null ? a.optString("name", s.optString("name", "")) : s.optString("name", "");
                out.shortcutGlyph[i] = a != null && a.has("glyph") ? a.optString("glyph") : s.optString("glyph", "sparkle");
                int flags = 0;
                if (a == null) flags |= WidgetsState.SHORTCUT_MISSING;
                else if ("disabled".equals(a.optString("mode"))) flags |= WidgetsState.SHORTCUT_OFF;
                out.shortcutFlags[i] = flags;
            }
        } catch (Throwable t) {
            warnOnce("shortcuts", t);
        }
    }

    private static JSONObject find(JSONArray list, String id) {
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) return o;
        }
        return null;
    }

    // ── SEATS ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Saved seat positions, as the positions page lists them, and whether the seats may move now. */
    void seats(WidgetsState out) {
        out.reset(WidgetsState.SECTION_SEATS);
        try {
            JSONObject o = Http.call(Http.POSITIONS, "GET", "/api/positions", "");
            if (o == null) return;
            JSONArray list = o.optJSONArray("positions");
            // lv2-mainsync: main's overlay rule (GlassWidgetsFeed.seats). Geometry the car can only read is left out,
            // and is listed, as unavailable, only when no other position can be applied.
            boolean geometryReadOnly = o.optBoolean(BodyworkSeatProbe.GEOMETRY_READ_ONLY, false);
            int n = seatSlots(out, list, geometryReadOnly, false);
            boolean unavailable = false;
            if (n == 0) {
                n = seatSlots(out, list, geometryReadOnly, true);
                unavailable = geometryReadOnly || n > 0;
            }
            out.seatCount = n;
            boolean blocked = unavailable || o.optBoolean("movementBlocked", false) || o.optBoolean("positioningBlocked", false);
            out.seatsBlocked = blocked ? YES : NO;
            String reason = o.isNull("movementBlockReason") ? "" : o.optString("movementBlockReason", "");
            out.seatsBlockReason = unavailable ? WidgetsState.SEATS_GEOMETRY_READ_ONLY : reason.isEmpty() ? null : reason;
        } catch (Throwable t) {
            warnOnce("seats", t);
        }
    }

    /** Fills the seat slots with the positions the car can apply, or with those whose geometry it only reads. */
    private static int seatSlots(WidgetsState out, JSONArray list, boolean geometryReadOnly, boolean readOnly) {
        int n = 0;
        for (int i = 0; list != null && i < list.length() && n < WidgetsState.SEATS_MAX; i++) {
            JSONObject p = list.optJSONObject(i);
            if (p == null) continue;
            String id = p.optString("id", "");
            if (id.isEmpty()) continue;
            boolean ro = PositionStore.hasGeometry(p) && (geometryReadOnly || PositionStore.isGeometryReadOnly(p));
            if (ro != readOnly) continue;
            out.seatId[n] = id;
            out.seatName[n] = p.optString("name", id);
            n++;
        }
        return n;
    }

    // ── WEATHER (lv2-weather) ────────────────────────────────────────────────────────────────────────────────────

    /**
     * The weather card's forecast from core's one weather cache ({@link com.overdrive.app.weather.WeatherTemperature}):
     * the current conditions, today and tomorrow, the hours from now and the air quality, with the place's name when
     * OverDrive's own geocoder has one. Memory only; while the card is [shown] it also kicks the cache's refresh
     * (every 20 min, or after a 5 km move), which runs on its own thread, with the air quality hourly only while the
     * card shows it ([withAir], lv2-aqi: the owner hasn't hidden it).
     */
    void weather(WidgetsState out, boolean shown, boolean withAir, long nowWall) {
        out.reset(WidgetsState.SECTION_WEATHER);
        double lat = Double.NaN, lon = Double.NaN;
        boolean located = false;
        try {
            com.overdrive.app.monitor.GpsMonitor.GpsFixSnapshot fix =
                    com.overdrive.app.monitor.GpsMonitor.getInstance().getFixSnapshot();
            if (fix != null && fix.hasLocation()) {
                lat = fix.latitude;
                lon = fix.longitude;
                located = true;
            }
        } catch (Throwable ignored) {
            // no position
        }
        try {
            if (shown && located) com.overdrive.app.weather.WeatherTemperature.refreshForWidget(lat, lon, withAir);
            out.weatherStatus = weatherStatus(com.overdrive.app.weather.WeatherTemperature.widgetStatus(located));
            com.overdrive.app.weather.WeatherForecast f = com.overdrive.app.weather.WeatherTemperature.getCachedForecast();
            if (f == null) return;
            weatherFill(out, f, nowWall);
            com.overdrive.app.weather.WeatherAir a = com.overdrive.app.weather.WeatherTemperature.getCachedAir();
            if (a != null) {
                out.airAtMs = a.fetchedAtMs;
                out.airPm25 = finite(a.pm25) ? round(a.pm25, 10) : Float.NaN;
                out.airUsAqi = a.usAqi == com.overdrive.app.weather.WeatherForecast.NONE ? UNKNOWN : a.usAqi;
                out.airEuAqi = a.euAqi == com.overdrive.app.weather.WeatherForecast.NONE ? UNKNOWN : a.euAqi;
            }
            // the name of where the forecast is for: none while the car is away from it (a refresh is due)
            boolean atForecast = located && near(lat, lon, f.lat, f.lon, com.overdrive.app.weather.WeatherForecast.SAME_PLACE_KM);
            out.weatherPlace = atForecast ? weatherPlace(lat, lon, f.fetchedAtMs, shown, nowWall) : null;
        } catch (Throwable t) {
            warnOnce("weather", t);
        }
    }

    static int weatherStatus(int status) {
        switch (status) {
            case com.overdrive.app.weather.WeatherTemperature.STATUS_READY: return WidgetsState.WEATHER_READY;
            case com.overdrive.app.weather.WeatherTemperature.STATUS_NO_LOCATION: return WidgetsState.WEATHER_NO_LOCATION;
            case com.overdrive.app.weather.WeatherTemperature.STATUS_LOADING: return WidgetsState.WEATHER_LOADING;
            case com.overdrive.app.weather.WeatherTemperature.STATUS_UNAVAILABLE: return WidgetsState.WEATHER_UNAVAILABLE;
            default: return UNKNOWN;
        }
    }

    /** [f] into the weather section: now, the days from today and the hours from the one holding [nowWall]. */
    static void weatherFill(WidgetsState out, com.overdrive.app.weather.WeatherForecast f, long nowWall) {
        final int none = com.overdrive.app.weather.WeatherForecast.NONE;
        out.weatherAtMs = f.fetchedAtMs;
        out.weatherTempC = finite(f.tempC) ? round(f.tempC, 10) : Float.NaN;
        out.weatherFeelsC = finite(f.feelsC) ? round(f.feelsC, 10) : Float.NaN;
        out.weatherWindKmh = finite(f.windKmh) ? round(f.windKmh, 10) : Float.NaN;
        out.weatherPrecipMm = finite(f.precipMm) ? round(f.precipMm, 10) : Float.NaN;
        out.weatherUv = finite(f.uv) ? round(f.uv, 10) : Float.NaN;
        out.weatherCode = f.code == none ? UNKNOWN : f.code;
        out.weatherIsDay = f.isDay == none ? UNKNOWN : f.isDay == 1 ? YES : NO;
        out.weatherWindDeg = f.windDeg == none ? UNKNOWN : f.windDeg;
        out.weatherHumidityPct = f.humidityPct == none ? UNKNOWN : f.humidityPct;
        out.weatherCloudPct = finite(f.cloudPct) ? (int) Math.round(f.cloudPct) : UNKNOWN;
        out.weatherVisibilityM = finite(f.visibilityM) ? (int) Math.min(Integer.MAX_VALUE - 1, Math.round(f.visibilityM)) : UNKNOWN;
        out.weatherUtcOffsetMin = f.utcOffsetSec / 60;
        int d0 = Math.max(0, f.dayIndexAt(nowWall));
        int days = 0;
        for (int i = d0; i < f.dayStartMs.length && days < WidgetsState.WEATHER_DAYS; i++, days++) {
            out.weatherDayAtMs[days] = f.dayStartMs[i];
            out.weatherHighC[days] = f.dayHighC[i];
            out.weatherLowC[days] = f.dayLowC[i];
            out.weatherUvMax[days] = f.dayUvMax[i];
            out.weatherSunriseMs[days] = f.sunriseMs[i];
            out.weatherSunsetMs[days] = f.sunsetMs[i];
            out.weatherDayCode[days] = f.dayCode[i] == none ? UNKNOWN : f.dayCode[i];
            out.weatherDayPrecipPct[days] = f.dayPrecipPct[i] == none ? UNKNOWN : f.dayPrecipPct[i];
        }
        out.weatherDayCount = days;
        int h0 = f.hourIndexAt(nowWall);
        if (h0 < 0) h0 = f.hourAtMs.length > 0 && nowWall < f.hourAtMs[0] ? 0 : f.hourAtMs.length;
        int hours = 0;
        for (int i = h0; i < f.hourAtMs.length && hours < WidgetsState.WEATHER_HOURS_MAX; i++, hours++) {
            out.weatherHourAtMs[hours] = f.hourAtMs[i];
            out.weatherHourTempC[hours] = f.hourTempC[i];
            out.weatherHourCode[hours] = f.hourCode[i] == none ? UNKNOWN : f.hourCode[i];
            out.weatherHourPrecipPct[hours] = f.hourPrecipPct[i] == none ? UNKNOWN : f.hourPrecipPct[i];
            out.weatherHourIsDay[hours] = f.hourIsDay[i] == none ? UNKNOWN : f.hourIsDay[i] == 1 ? YES : NO;
        }
        out.weatherHourCount = hours;
    }

    // the place's name: what the geocoder had at the last check, and one lookup per forecast at most
    private String placeLabel;
    private long placeCheckedAt;
    private double placeLat = Double.NaN, placeLon = Double.NaN;
    private long placeAskedFor;
    private volatile String placeFound;
    private volatile double placeFoundLat = Double.NaN, placeFoundLon = Double.NaN;

    /**
     * The name of where the car is from OverDrive's own geocoder, as its Settings allow it (the recordings' flow): the
     * owner's zone it is in, or a town the cache has. Nothing cached here: one lookup per forecast while the card is
     * in sight, through that same geocoder (its offline tiers first, the online one only when the owner allows it).
     */
    private String weatherPlace(double lat, double lon, long forecastAt, boolean shown, long nowWall) {
        if (nowWall - placeCheckedAt < 60_000L && nowWall >= placeCheckedAt && near(lat, lon, placeLat, placeLon, 0.3)) {
            return placeLabel;
        }
        placeCheckedAt = nowWall;
        placeLat = lat;
        placeLon = lon;
        com.overdrive.app.geo.GeocodingResolver g = com.overdrive.app.geo.GeocodingResolver.getInstance();
        com.overdrive.app.geo.PlaceResult pr = g.resolveCachedOnly(lat, lon);
        String label = pr != null ? placeLabel(pr) : null;
        if (label == null) {
            String found = placeFound;
            if (found != null && near(lat, lon, placeFoundLat, placeFoundLon, 2.0)) label = found;
            // the ask is spent only when the owner's settings let the geocoder answer (not while it is off)
            else if (shown && placeAskedFor != forecastAt
                    && com.overdrive.app.config.UnifiedConfigManager.isGeocodingEnabledForFlow("recording")) {
                placeAskedFor = forecastAt;
                final double askLat = lat, askLon = lon;
                g.resolveAsync(lat, lon, "recording", r -> {
                    String l = placeLabel(r);
                    if (l == null) return;
                    placeFoundLat = askLat;
                    placeFoundLon = askLon;
                    placeFound = l;
                    placeCheckedAt = 0L; // shown on the next read
                });
            }
        }
        placeLabel = label;
        return label;
    }

    static String placeLabel(com.overdrive.app.geo.PlaceResult r) {
        if (r == null) return null;
        String s = r.source == com.overdrive.app.geo.PlaceResult.Source.SAFEZONE ? r.displayName
                : !r.city.isEmpty() ? r.city : !r.district.isEmpty() ? r.district : r.displayName;
        s = s == null ? "" : s.trim();
        if (s.isEmpty()) return null;
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    private static boolean near(double lat1, double lon1, double lat2, double lon2, double km) {
        if (Double.isNaN(lat2) || Double.isNaN(lon2)) return false;
        double dLat = (lat1 - lat2) * 111.32;
        double dLon = (lon1 - lon2) * 111.32 * Math.cos(Math.toRadians(lat1));
        return dLat * dLat + dLon * dLon <= km * km;
    }

    // ── SIGNALS (lv2-widgetkeys) ─────────────────────────────────────────────────────────────────────────────────

    /**
     * The Widget Builder readings of the groups in [interest] (WidgetsContract.INTEREST_SIGNALS_*) for the home's custom
     * widgets, with the values the builder's own /api/widgets/values gives them: its feed, from only the reads those
     * groups need ({@link com.overdrive.app.server.CustomWidgetsApiHandler#homeValues}). No group: an empty section, and
     * nothing is read.
     */
    void signals(WidgetsState out, int interest) {
        out.reset(WidgetsState.SECTION_SIGNALS);
        if ((interest & com.overdrive.rails.widgets.WidgetsContract.INTEREST_SIGNALS) == 0) return;
        try {
            java.util.Map<String, ?> m = com.overdrive.app.server.CustomWidgetsApiHandler.homeValues(
                    (interest & com.overdrive.rails.widgets.WidgetsContract.INTEREST_SIGNALS_PEDALS) != 0,
                    (interest & com.overdrive.rails.widgets.WidgetsContract.INTEREST_SIGNALS_ROAD) != 0,
                    (interest & com.overdrive.rails.widgets.WidgetsContract.INTEREST_SIGNALS_TERRAIN) != 0);
            out.putSignals(m, interest);
        } catch (Throwable t) {
            warnOnce("widget readings", t);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static final long CURVE_STEP_MS = 30_000L;

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static float round(double v, int steps) {
        return (float) (Math.round(v * steps) / (double) steps);
    }

    private static double positive(JSONObject o, String key) {
        if (o == null || !o.has(key) || o.isNull(key)) return 0;
        double v = o.optDouble(key, 0);
        return finite(v) && v > 0 ? v : 0;
    }

    /** "07:40" as minutes after midnight, or UNKNOWN. */
    static int hhmm(String s) {
        if (s == null) return UNKNOWN;
        int c = s.indexOf(':');
        if (c <= 0) return UNKNOWN;
        try {
            int h = Integer.parseInt(s.substring(0, c).trim());
            int m = Integer.parseInt(s.substring(c + 1, Math.min(s.length(), c + 3)).trim());
            return h >= 0 && h < 24 && m >= 0 && m < 60 ? h * 60 + m : UNKNOWN;
        } catch (NumberFormatException e) {
            return UNKNOWN;
        }
    }

    private final java.util.Set<String> warned = new java.util.HashSet<>();

    private void warnOnce(String what, Throwable t) {
        if (warned.size() < 32 && warned.add(what + t.getClass().getName())) log.warn("Widgets: " + what + " unreadable: " + t);
    }

    /** In-process calls to the app's own API handlers, as the rails' command runner makes them. */
    static final class Http {
        static final int VEHICLE = 0, POSITIONS = 1, AUTOMATIONS = 2, SURVEILLANCE = 3;

        /** The reply's HTTP status of the last {@link #call}, per thread. */
        static final ThreadLocal<Integer> status = new ThreadLocal<>();

        static JSONObject call(int handler, String method, String path, String body) throws Exception {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
            switch (handler) {
                case VEHICLE: com.overdrive.app.server.VehicleControlApiHandler.handle(method, path, body, buf); break;
                case POSITIONS: com.overdrive.app.server.PositionsApiHandler.handle(method, path, body, buf); break;
                case AUTOMATIONS: com.overdrive.app.server.AutomationApiHandler.handle(method, path, body, buf); break;
                default: com.overdrive.app.server.SurveillanceApiHandler.handle(method, path, body, buf); break;
            }
            String s = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            int code = 200;
            if (s.startsWith("HTTP/")) {
                int sp = s.indexOf(' ');
                try {
                    code = Integer.parseInt(s.substring(sp + 1, Math.min(s.length(), sp + 4)));
                } catch (Throwable ignored) {
                    code = 200;
                }
            }
            status.set(code);
            int sep = s.indexOf("\r\n\r\n");
            String json = (sep >= 0 ? s.substring(sep + 4) : s).trim();
            if (json.isEmpty() || json.charAt(0) != '{') return null;
            return new JSONObject(json);
        }
    }
}
