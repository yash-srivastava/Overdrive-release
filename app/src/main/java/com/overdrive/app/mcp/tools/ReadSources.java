package com.overdrive.app.mcp.tools;

import android.os.SystemClock;

import com.overdrive.app.BuildConfig;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.condition.BydEvent;
import com.overdrive.app.automation.condition.EventCondition;
import com.overdrive.app.automation.value.Value;
import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.camera.OemDashcamPipeline;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.geo.GeoCache;
import com.overdrive.app.geo.PlaceResult;
import com.overdrive.app.monitor.AccMonitor;
import com.overdrive.app.monitor.BatteryMonitor;
import com.overdrive.app.monitor.GpsMonitor;
import com.overdrive.app.mqtt.MqttConnectionManager;
import com.overdrive.app.notifications.NotificationStore;
import com.overdrive.app.parking.ParkingController;
import com.overdrive.app.parking.ParkingSession;
import com.overdrive.app.recording.RecordingModeManager;
import com.overdrive.app.server.DaemonsApiHandler;
import com.overdrive.app.server.LocaleManager;
import com.overdrive.app.server.McpInternalApi;
import com.overdrive.app.server.Messages;
import com.overdrive.app.server.RecordingsIndex;
import com.overdrive.app.storage.StorageManager;
import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.app.surveillance.GpuSurveillancePipeline;
import com.overdrive.app.surveillance.SafeLocationManager;
import com.overdrive.app.surveillance.SurveillanceEngineGpu;
import com.overdrive.app.telenav.SavedPlaceLookup;
import com.overdrive.app.trips.TripAnalyticsManager;
import com.overdrive.app.trips.TripApiHandler;
import com.overdrive.app.trips.TripConfig;
import com.overdrive.app.trips.TripDatabase;
import com.overdrive.app.trips.TripRecord;
import com.overdrive.app.ui.model.ParkedShutdown;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The daemon reads behind the read tools (CameraDaemon process). Cached, in-process state only:
 * no network, nothing that wakes the car. Every method answers null/defaults instead of throwing.
 */
final class ReadSources {

    /** The one route the read tools run in-process (tunnel table; URLs are dropped by ReadMap). */
    private static final Set<String> DAEMONS_ROUTE = ReadFormat.keys("GET /api/daemons");

    private static final Object CPU_LOCK = new Object();
    private static long[] lastCpu;
    private static long lastCpuAtMs;

    private ReadSources() {}

    // ==================== vehicle ====================

    static MqttConnectionManager.AgentTelemetry telemetry() {
        try {
            MqttConnectionManager m = CameraDaemon.getMqttConnectionManager();
            return m == null ? null : m.getAgentTelemetry();
        } catch (Throwable t) {
            return null;
        }
    }

    /** get_vehicle_status from the Home Assistant telemetry snapshot; null without vehicle data. */
    static JSONObject vehicleStatus(long nowMs, ZoneId zone) {
        MqttConnectionManager.AgentTelemetry t = telemetry();
        return t == null ? null
                : ReadVehicleMap.status(t.payload, t.doorStates, t.lockUnconfirmed, nowMs, zone);
    }

    /** TRUE switched on, FALSE off, null while not known. */
    static Boolean carOn() {
        try {
            if (AccMonitor.isAccStateAuthoritative()) return AccMonitor.isAccOn();
            Boolean off = CameraDaemon.admittedAccOffHint();
            return off == null ? null : !off;
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== location ====================

    static ReadVehicleMap.Fix fix() {
        try {
            GpsMonitor.GpsFixSnapshot s = GpsMonitor.getInstance().getFixSnapshot();
            if (s == null || !s.hasLocation()) return null;
            ReadVehicleMap.Fix f = new ReadVehicleMap.Fix();
            f.lat = s.latitude;
            f.lon = s.longitude;
            f.speedMps = s.speed;
            f.headingDeg = s.heading;
            f.accuracyM = s.accuracy;
            f.fixTimeUtcMs = s.fixTimeUtc;
            f.lastUpdateMs = s.lastUpdate;
            f.fixAgeMs = GpsMonitor.fixAgeMs(s);
            f.fromCache = s.loadedFromCache;
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Start of this park: the open parking session, else the car's last switch-off this run.
     * 0 when unknown, or when the head unit's clock wasn't set (a 2009 date is no answer).
     */
    static long parkedSinceMs(long nowMs) {
        try {
            ParkingController c = CameraDaemon.getParkingController();
            ParkingSession s = c == null ? null : c.currentSession();
            if (s != null && s.isOpen() && s.clockTrusted()) return s.startedMs;
        } catch (Throwable ignored) {
        }
        try {
            if (nowMs >= ParkingSession.CLOCK_FLOOR_MS
                    && Boolean.TRUE.equals(CameraDaemon.admittedAccOffHint())) {
                long edge = CameraDaemon.admittedAccOffEdgeElapsedMs();
                long ago = SystemClock.elapsedRealtime() - edge;
                if (edge > 0L && ago >= 0L) return nowMs - ago;
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    /** District, city and country of a geocode already cached for this spot; never a lookup. */
    static String area(double lat, double lon) {
        try {
            GeoCache cache = GeoCache.getInstance();
            if (cache.size() <= 0) return null;
            PlaceResult p = cache.get(lat, lon, LocaleManager.get());
            if (p == null) return null;
            List<String> parts = new ArrayList<>();
            if (p.district != null && !p.district.isEmpty()) parts.add(p.district);
            if (p.city != null && !p.city.isEmpty() && !p.city.equals(p.district)) parts.add(p.city);
            if (parts.isEmpty()) return null;
            if (p.country != null && !p.country.isEmpty() && !parts.contains(p.country)) {
                parts.add(p.country);
            }
            return String.join(", ", parts);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * The owner's saved places, from the same lookup set_destination(place) resolves names with
     * (the car's named places, then the map's Home, Work and favourites). Points stay in the car.
     */
    static List<ReadVehicleMap.Place> savedPlaces() {
        List<String> names = new ArrayList<>();
        List<double[]> coords = new ArrayList<>();
        try {
            for (SavedPlaceLookup.Place p : SavedPlaceLookup.all()) {
                if (p == null) continue;
                names.add(p.name);
                coords.add(new double[] {p.lat, p.lng});
            }
        } catch (Throwable ignored) {
        }
        return ReadVehicleMap.places(names, coords);
    }

    // ==================== Sentry and recordings ====================

    static ReadMap.Sentry sentry() {
        ReadMap.Sentry s = new ReadMap.Sentry();
        try {
            s.enabled = UnifiedConfigManager.isSurveillanceEnabled();
        } catch (Throwable ignored) {
        }
        try {
            s.armMode = UnifiedConfigManager.getSurveillanceArmMode();
        } catch (Throwable ignored) {
        }
        Boolean on = carOn();
        s.carOff = on == null ? null : !on;
        try {
            s.lowBatteryCutoff = ParkedShutdown.isSocCutoffLatched();
        } catch (Throwable ignored) {
        }
        try {
            s.vehicleOnOnly = UnifiedConfigManager.isVehicleOnOnlyMode();
        } catch (Throwable ignored) {
        }
        try {
            JSONObject b = BatteryMonitor.getBatteryInfo();
            s.battery12vLow = b != null && b.optBoolean("available", false)
                    && "LOW".equals(b.optString("level", ""));
        } catch (Throwable ignored) {
        }
        try {
            s.parkedBlocked = CameraDaemon.isByd100fParkedSentryBlocked();
        } catch (Throwable ignored) {
        }
        try {
            SafeLocationManager m = SafeLocationManager.getInstance();
            s.inSafeZone = CameraDaemon.isSafeZoneSuppressed() || m.isInSafeZone();
            s.safeZoneName = m.getCurrentZoneName();
        } catch (Throwable ignored) {
        }
        try {
            s.outsideSchedule = !UnifiedConfigManager.getSurveillanceSchedule().isActiveNow();
        } catch (Throwable ignored) {
        }
        try {
            GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
            SurveillanceEngineGpu e = p == null ? null : p.getSentry();
            s.pipelineRunning = p != null && p.isRunning();
            s.surveillanceMode = p != null && p.isSurveillanceMode();
            s.sentryActive = e != null && e.isActive();
            s.recording = e != null && e.isRecording();
        } catch (Throwable ignored) {
        }
        try {
            s.intent = CameraDaemon.isSurveillanceEnabled();
        } catch (Throwable ignored) {
        }
        s.locked = lastLockReading();
        List<JSONObject> last = eventRows(null, 1, false);
        if (last != null && !last.isEmpty()) s.lastEvent = last.get(0);
        try {
            RecordingsIndex idx = RecordingsIndex.getInstance();
            if (idx.isAvailable()) {
                RecordingsIndex.Stats st = idx.queryStats();
                s.eventsToday = st.sentryToday + st.proximityToday;
            }
        } catch (Throwable ignored) {
        }
        return s;
    }

    /**
     * The last definite lock reading the daemon published (the parked lock gate and the lock
     * polls all feed the automation engine's lock state); null when it has none or it expired.
     */
    private static Boolean lastLockReading() {
        try {
            Value v = Automations.getStateValue(BydEvent.LOCK);
            String word = v == null ? null : v.toString();
            if ("locked".equalsIgnoreCase(word)) return Boolean.TRUE;
            if ("unlocked".equalsIgnoreCase(word)) return Boolean.FALSE;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Sentry and Proximity events newest first, at or after {@code fromMs} when given; null when
     * the recordings index can't answer (an empty list would read as "no events").
     */
    static List<JSONObject> eventRows(Long fromMs, int limit, boolean withSpans) {
        try {
            RecordingsIndex idx = RecordingsIndex.getInstance();
            if (!idx.isAvailable()) return null;
            RecordingsIndex.Filter f = new RecordingsIndex.Filter();
            f.types = new LinkedHashSet<>(Arrays.asList(ReadMap.KIND_SENTRY, ReadMap.KIND_PROXIMITY));
            if (fromMs != null) f.fromMs = fromMs;
            // Events mode adds each event's span (its duration) from the timeline.
            f.groupEvents = withSpans;
            return idx.queryRecordings(f, Math.max(1, limit), 0);
        } catch (Throwable t) {
            return null;
        }
    }

    static ReadMap.Recording recording() {
        ReadMap.Recording r = new ReadMap.Recording();
        try {
            RecordingModeManager rmm = CameraDaemon.getRecordingModeManager();
            if (rmm != null) {
                r.dashcamMode = rmm.getCurrentMode().name();
                r.modeActive = rmm.isModeActive();
                r.wedged = rmm.isRecordingWedged();
            }
        } catch (Throwable ignored) {
        }
        try {
            GpuSurveillancePipeline p = CameraDaemon.getGpuPipeline();
            SurveillanceEngineGpu e = p == null ? null : p.getSentry();
            r.pipelineRecording = p != null && p.isRecording();
            r.surveillanceMode = p != null && p.isSurveillanceMode();
            r.sentryRecording = e != null && e.isRecording();
        } catch (Throwable ignored) {
        }
        try {
            r.sentryEnabled = UnifiedConfigManager.isSurveillanceEnabled();
        } catch (Throwable ignored) {
        }
        try {
            OemDashcamPipeline oem = CameraDaemon.getOemDashcamPipeline();
            if (oem != null && oem.isRunning()) r.windshieldRecording = oem.isRecording();
        } catch (Throwable ignored) {
        }
        try {
            StorageManager sm = StorageManager.getInstance();
            File dir = sm.getRecordingsDir();
            if (dir != null && RemovableStorageFs.exists(dir)) {
                r.freeBytes = RemovableStorageFs.getFreeSpace(dir);
                r.totalBytes = RemovableStorageFs.getTotalSpace(dir);
                r.medium = sm.classifyStorageForPath(dir.getAbsolutePath());
            }
        } catch (Throwable ignored) {
        }
        try {
            RecordingsIndex idx = RecordingsIndex.getInstance();
            if (idx.isAvailable()) {
                RecordingsIndex.Stats st = idx.queryStats();
                r.dashcamClips = st.normalCount;
                r.sentryClips = st.sentryCount;
                r.proximityClips = st.proximityCount;
                r.replayClips = st.replayCount;
                r.clipsToday = st.totalToday();
                List<JSONObject> newest = idx.queryRecordings(new RecordingsIndex.Filter(), 1, 0);
                if (!newest.isEmpty()) r.newestMs = newest.get(0).optLong("timestamp", 0L);
                r.oldestMs = oldestClipMs(idx);
                RecordingsIndex.WarmupSnapshot w = idx.warmupState();
                r.indexWarming = w != null && !w.complete && w.total > 0;
                r.indexAvailable = true;
            }
        } catch (Throwable ignored) {
        }
        return r;
    }

    /** The oldest clip: the last row of the oldest date (the date list is memoized by the index). */
    private static long oldestClipMs(RecordingsIndex idx) {
        String oldest = null;
        for (RecordingsIndex.DateBucket b : idx.queryDates()) {
            if (b.date != null && b.count > 0 && (oldest == null || b.date.compareTo(oldest) < 0)) {
                oldest = b.date;
            }
        }
        if (oldest == null) return 0L;
        RecordingsIndex.Filter day = new RecordingsIndex.Filter();
        day.date = oldest;
        int n = idx.queryCount(day);
        if (n <= 0) return 0L;
        List<JSONObject> rows = idx.queryRecordings(day, 1, n - 1);
        return rows.isEmpty() ? 0L : rows.get(0).optLong("timestamp", 0L);
    }

    // ==================== notifications ====================

    /**
     * Rows at or after {@code fromMs} with one of {@code severities}, newest first, up to
     * {@code limit} per severity; null when the log isn't open.
     */
    static List<JSONObject> notificationRows(long fromMs, List<String> severities, int limit) {
        try {
            NotificationStore st = NotificationStore.getInstance();
            if (!st.isReady()) return null;
            List<JSONObject> rows = new ArrayList<>();
            if (severities.size() >= 3) {
                addAll(rows, st.listWithCount(fromMs, Long.MAX_VALUE, null, null, limit, 0).items);
            } else {
                for (String sev : severities) {
                    addAll(rows, st.listWithCount(fromMs, Long.MAX_VALUE, null, sev, limit, 0).items);
                }
            }
            return rows;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void addAll(List<JSONObject> out, JSONArray items) {
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o != null) out.add(o);
        }
    }

    // ==================== automations ====================

    static JSONObject automations(ZoneId zone) {
        try {
            // English trigger names (and unnamed fallbacks): the model reads them, not the car's screen.
            return Messages.withLocale("en", () -> {
                JSONObject stored = Automations.toJson();
                // run_automation's own policy, so agentCanRun and a run never disagree.
                return ReadMap.automations(Automations.listForPicker(null), stored,
                        ReadSources::triggerLabel,
                        id -> ControlAutomationPolicy.agentMayRun(id, stored.optJSONObject(id)),
                        Automations.isServiceModeDisabled(), zone);
            });
        } catch (Throwable t) {
            return null;
        }
    }

    private static String triggerLabel(String type) {
        try {
            EventCondition c = Automations.getCondition(type);
            return c == null || c.getLabel() == null ? null : c.getLabel().getLabel();
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== trips ====================

    /** Newest finished trips first; null when the trip store isn't open. */
    static List<ReadMap.Trip> trips(int limit) {
        try {
            TripAnalyticsManager m = CameraDaemon.getTripAnalyticsManager();
            TripDatabase db = m == null ? null : m.getDatabase();
            if (db == null || !db.isAvailable()) return null;
            TripConfig cfg = m.getConfig();
            List<ReadMap.Trip> out = new ArrayList<>();
            for (TripRecord r : db.getTripsWithoutMoments(3650, limit, 0)) {
                if (r == null) continue;
                try {
                    TripApiHandler.enrichTripEnergy(r, cfg);
                } catch (Throwable ignored) {
                }
                ReadMap.Trip t = new ReadMap.Trip();
                t.startMs = r.startTime;
                t.endMs = r.endTime;
                t.distanceKm = r.distanceKm;
                t.durationSec = r.durationSeconds;
                t.energyKwh = r.getResolvedEnergyKwh();
                t.kwhPerKm = r.energyPerKm;
                t.avgSpeedKmh = r.avgSpeedKmh;
                t.socStart = r.socStart;
                t.socEnd = r.socEnd;
                t.fuelLitres = r.litresUsed;
                t.startLat = r.startLat;
                t.startLon = r.startLon;
                t.endLat = r.endLat;
                t.endLon = r.endLon;
                out.add(t);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== health ====================

    static ReadMap.Health health(String link, long nowMs) {
        ReadMap.Health h = new ReadMap.Health();
        h.versionName = BuildConfig.VERSION_NAME;
        h.versionCode = BuildConfig.VERSION_CODE;
        h.channel = BuildConfig.UPDATE_CHANNEL;
        try {
            h.versionLabel = com.overdrive.app.updater.AppUpdater.getDisplayVersionFromFile();
        } catch (Throwable ignored) {
        }
        try {
            h.headUnitUptimeSec = SystemClock.elapsedRealtime() / 1000L;
        } catch (Throwable ignored) {
        }
        h.serviceUptimeSec = ReadProc.processUptimeSec(read("/proc/self/stat", 2048),
                read("/proc/uptime", 128));
        cpu(h);
        long[] mem = ReadProc.memInfoKb(read("/proc/meminfo", 8192));
        if (mem != null) {
            h.memTotalKb = mem[0];
            h.memAvailableKb = mem[1];
        }
        Runtime rt = Runtime.getRuntime();
        h.heapUsedBytes = rt.totalMemory() - rt.freeMemory();
        try {
            StorageManager sm = StorageManager.getInstance();
            File dir = sm.getRecordingsDir();
            if (dir != null && RemovableStorageFs.exists(dir)) {
                h.recFreeBytes = RemovableStorageFs.getFreeSpace(dir);
                h.recTotalBytes = RemovableStorageFs.getTotalSpace(dir);
                h.recMedium = sm.classifyStorageForPath(dir.getAbsolutePath());
            }
        } catch (Throwable ignored) {
        }
        try {
            File data = new File(ScratchRoot.dir());
            h.dataFreeBytes = data.getUsableSpace();
            h.dataTotalBytes = data.getTotalSpace();
        } catch (Throwable ignored) {
        }
        h.daemons = daemons();
        h.link = link;
        h.accOn = carOn();
        try {
            BydDataCollector c = BydDataCollector.getInstance();
            BydVehicleData d = c.isInitialized() ? c.getData() : null;
            h.vehicleDataReady = d != null;
            if (d != null && d.timestamp > 0L) h.vehicleDataAgeSec = ReadFormat.ageSec(d.timestamp, nowMs);
        } catch (Throwable ignored) {
        }
        ReadVehicleMap.Fix f = fix();
        if (f != null && f.fixAgeMs >= 0) h.gpsFixAgeSec = f.fixAgeMs / 1000L;
        return h;
    }

    /** A tunnel host's fixed-public-host verdict (cached by the daemons API; never blocks). */
    static Boolean stableHost(String host) {
        try {
            return DaemonsApiHandler.stablePublicHostState(host);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject daemons() {
        try {
            McpInternalApi.Response r = McpInternalApi.call(DAEMONS_ROUTE, "GET", "/api/daemons", null);
            return r == null || r.status != 200 ? null : r.json();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * CPU busy share since this tool's previous sample (up to 15 min back), else over a 200 ms
     * sample taken now; load average and core count alongside.
     */
    private static void cpu(ReadMap.Health h) {
        try {
            h.cores = Runtime.getRuntime().availableProcessors();
            h.loadAvg1m = ReadProc.loadAvg1(read("/proc/loadavg", 128));
            long[] cur = ReadProc.cpuTicks(read("/proc/stat", 1024));
            long curAt = SystemClock.elapsedRealtime();
            long[] prev;
            long prevAt;
            synchronized (CPU_LOCK) {
                prev = lastCpu;
                prevAt = lastCpuAtMs;
            }
            if (cur == null) return;
            if (prev == null || curAt - prevAt < 1000L || curAt - prevAt > 15 * 60_000L) {
                prev = cur;
                prevAt = curAt;
                Thread.sleep(200L);
                cur = ReadProc.cpuTicks(read("/proc/stat", 1024));
                curAt = SystemClock.elapsedRealtime();
                if (cur == null) return;
            }
            synchronized (CPU_LOCK) {
                lastCpu = cur;
                lastCpuAtMs = curAt;
            }
            double busy = ReadProc.busyPercent(prev, cur);
            if (!Double.isNaN(busy)) {
                h.cpuBusyPercent = busy;
                h.cpuWindowSec = (curAt - prevAt) / 1000.0;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    /** The first {@code max} bytes of a small file (a /proc entry), or null. */
    private static String read(String path, int max) {
        try (InputStream in = new FileInputStream(path)) {
            byte[] buf = new byte[max];
            int n = 0;
            while (n < max) {
                int r = in.read(buf, n, max - n);
                if (r < 0) break;
                n += r;
            }
            return new String(buf, 0, n, StandardCharsets.US_ASCII);
        } catch (Throwable t) {
            return null;
        }
    }
}
