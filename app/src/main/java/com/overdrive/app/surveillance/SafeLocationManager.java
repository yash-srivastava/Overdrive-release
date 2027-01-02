package com.overdrive.app.surveillance;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.monitor.GpsMonitor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * SafeLocationManager — Singleton geofence manager.
 *
 * Responsibilities:
 * 1. CRUD for safe location zones (max 10)
 * 2. Haversine distance check against current GPS
 * 3. Zone transition detection (enter/leave) with camera lifecycle control
 * 4. Persistence to config file (cross-UID accessible)
 *
 * GPS Integration:
 * - Called by GpsMonitor.updateFromIpc() on every location update (~2s)
 * - Caches result to avoid redundant Haversine math
 * - On zone transition: enables/disables surveillance via CameraDaemon
 *
 * Thread Safety:
 * - CopyOnWriteArrayList for zone list (reads >> writes)
 * - volatile for cached state
 */
public class SafeLocationManager {

    private static final String TAG = "SafeLocation";
    private static final String CONFIG_FILE = com.overdrive.app.util.ScratchRoot.path("safe_locations.json");
    private static final int MAX_ZONES = 10;
    private static final double EARTH_RADIUS_M = 6_371_000.0;
    // Exit-hysteresis margin (m). Once inside a zone, the car must move beyond
    // radius + this to be considered "left", so GPS jitter can't flap enter/leave at
    // the boundary. Sized to cover typical GPS error, which matters most for small
    // (down to 15m) zones. Entry uses the exact radius (no early trigger).
    private static final int HYSTERESIS_M = 20;

    private static volatile SafeLocationManager instance;

    private final CopyOnWriteArrayList<SafeLocation> zones = new CopyOnWriteArrayList<>();
    // Geometry publication only. Never hold this across file I/O, GPS callbacks,
    // lifecycle recalculation or proximity command locks.
    private final Object geometryLock = new Object();
    private volatile boolean featureEnabled = true;
    // Suppression axis: true only when surveillance should be held off here
    // (feature toggle ON + inside a zone whose own switch is ON). Drives the
    // camera lifecycle. See onLocationUpdate for the two-axis contract.
    private volatile boolean cachedInSafeZone = false;
    // Identity axis: name of the zone the car is inside (ANY zone, regardless of
    // either toggle), or null when outside all. Drives the locationZone automation
    // event, notification labels, and hysteresis tracking.
    private volatile String cachedZoneName = null;
    // The same name, or null inside a zone too large to name the place (SafeLocation.namesPlaces).
    private volatile String cachedPlaceName = null;
    private volatile double cachedDistanceM = Double.MAX_VALUE;

    private SafeLocationManager() {}

    public static SafeLocationManager getInstance() {
        if (instance == null) {
            synchronized (SafeLocationManager.class) {
                if (instance == null) {
                    instance = new SafeLocationManager();
                }
            }
        }
        return instance;
    }

    /** Load zones from config file. Call once at daemon startup. */
    public void init() {
        loadFromFile();
        CameraDaemon.log(TAG + ": Initialized with " + zones.size() + " zones, feature=" + featureEnabled);
    }

    // ========================================================================
    // ZONE CRUD
    // ========================================================================

    public SafeLocation addZone(String name, double lat, double lng, int radiusM) {
        return addZone(new SafeLocation(name, lat, lng, radiusM));
    }

    /** API and IPC retain original coordinate presence instead of parsed defaults. */
    public SafeLocation addZone(JSONObject input) {
        return addZone(SafeLocation.fromNewZoneInput(input));
    }

    private SafeLocation addZone(SafeLocation requested) {
        SafeLocation zone;
        synchronized (geometryLock) {
            if (zones.size() >= MAX_ZONES) zone = null;
            else {
                zone = requested;
                zones.add(zone);
            }
        }
        if (zone == null) {
            CameraDaemon.log(TAG + ": Max zones reached (" + MAX_ZONES + ")");
            return null;
        }
        saveToFile();
        invalidateGeoCacheNear(zone.getLatitude(), zone.getLongitude(), zone.getRadiusMeters());
        // Re-evaluate immediately — maybe we just added a zone we're inside
        reevaluateZone();
        CameraDaemon.log(TAG + ": Added zone '" + zone.getName() + "' at "
                + zone.getLatitude() + "," + zone.getLongitude() + " r=" + zone.getRadiusMeters() + "m");
        return zone;
    }

    public boolean updateZone(String id, JSONObject updates) {
        ZoneSnapshot before = null, after = null;
        synchronized (geometryLock) {
            for (SafeLocation zone : zones) if (zone.getId().equals(id)) {
                before = new ZoneSnapshot(zone);
                if (updates.has("name")) zone.setName(updates.optString("name"));
                zone.applyCoordinateUpdates(updates);
                if (updates.has("radiusM")) zone.setRadiusMeters(updates.optInt("radiusM"));
                if (updates.has("enabled")) zone.setEnabled(updates.optBoolean("enabled"));
                after = new ZoneSnapshot(zone);
                break;
            }
        }
        if (after == null) return false;
        saveToFile();
        invalidateGeoCacheNear(before.latitude, before.longitude, before.radiusMeters);
        invalidateGeoCacheNear(after.latitude, after.longitude, after.radiusMeters);
        reevaluateZone();
        return true;
    }

    public boolean removeZone(String id) {
        ZoneSnapshot removed = null;
        synchronized (geometryLock) {
            for (SafeLocation zone : zones) if (zone.getId().equals(id)) {
                removed = new ZoneSnapshot(zone);
                zones.remove(zone);
                break;
            }
        }
        if (removed == null) return false;
        saveToFile();
        invalidateGeoCacheNear(removed.latitude, removed.longitude, removed.radiusMeters);
        reevaluateZone();
        CameraDaemon.log(TAG + ": Removed zone '" + removed.name + "'");
        return true;
    }

    /**
     * Drop any geocache rows whose centroid is near a SafeLocation we just
     * added/edited/removed so a stale public address can't shadow the new
     * SafeZone label. Direct call: R8 strips invalidateNear when only reflection reaches it.
     */
    private void invalidateGeoCacheNear(double lat, double lng, int radiusM) {
        // Large zones never name places, so no cached name can be shadowed by
        // one — and invalidating a whole city of cache rows would be wasteful.
        if (radiusM > SafeLocation.PLACE_NAME_MAX_RADIUS_METERS) return;
        try {
            com.overdrive.app.geo.GeoCache.getInstance().invalidateNear(lat, lng, radiusM);
        } catch (Throwable ignored) {
            // A cache failure must not fail the zone edit.
        }
    }

    public List<SafeLocation> getZones() {
        return new ArrayList<>(zones);
    }

    /** A complete immutable zone publication for independent action gates. */
    public static final class ZoneSnapshot {
        public final String id, name;
        public final double latitude, longitude;
        public final int radiusMeters;
        public final boolean geometryValid;

        private ZoneSnapshot(SafeLocation zone) {
            id = zone.getId();
            name = zone.getName();
            latitude = zone.getLatitude();
            longitude = zone.getLongitude();
            radiusMeters = zone.getRadiusMeters();
            geometryValid = zone.hasValidProximityGeometry();
        }
    }

    public List<ZoneSnapshot> getGeometrySnapshot() {
        synchronized (geometryLock) {
            List<ZoneSnapshot> snapshot = new ArrayList<>(zones.size());
            for (SafeLocation zone : zones) snapshot.add(new ZoneSnapshot(zone));
            return java.util.Collections.unmodifiableList(snapshot);
        }
    }

    public void setFeatureEnabled(boolean enabled) {
        this.featureEnabled = enabled;
        saveToFile();
        reevaluateZone();
        CameraDaemon.log(TAG + ": Feature " + (enabled ? "enabled" : "disabled"));
    }

    public boolean isFeatureEnabled() { return featureEnabled; }

    // ========================================================================
    // GEOFENCE CHECK — Haversine
    // ========================================================================

    /**
     * Should surveillance be suppressed at the current position? True only when the
     * master feature toggle is ON and the car is inside a zone whose own switch is ON.
     * Uses cached result — updated on every GPS tick via onLocationUpdate(). The
     * redundant featureEnabled guard covers the no-GPS window where a toggle flip
     * can't trigger a recompute (reevaluateZone needs a fix).
     *
     * <p>NOT the same as "is the car at a named location" — use
     * {@link #getCurrentZoneName()} for that; it ignores both toggles.
     */
    public boolean isInSafeZone() {
        return featureEnabled && cachedInSafeZone;
    }

    /**
     * Name of the zone the car is currently inside (any zone, independent of the
     * surveillance feature toggle and the per-zone switch), or null when outside all.
     */
    public String getCurrentZoneName() { return cachedZoneName; }
    /** {@link #getCurrentZoneName()} for "where is the car": null in a zone too large to say. */
    public String getCurrentPlaceName() { return cachedPlaceName; }
    public double getDistanceToNearestZone() { return cachedDistanceM; }

    /**
     * Called by GpsMonitor on every IPC location update (~2s).
     * Performs Haversine check and triggers zone transitions.
     *
     * <p>DECOUPLED AXES — one geometry pass feeds two independent consumers:
     * <ul>
     *   <li><b>Zone identity</b> (which zone is the car in?) — computed over ALL
     *       zones, regardless of the surveillance feature toggle AND the per-zone
     *       enabled switch. Drives the {@code locationZone} automation event,
     *       {@link #getCurrentZoneName()} labels, and status JSON. A zone the user
     *       switched off for camera suppression still names the place the car is
     *       parked, and an automation on that zone must keep firing.</li>
     *   <li><b>Surveillance suppression</b> (should the sentry stay off here?) —
     *       requires the master feature toggle ON and the matched zone's own
     *       enabled switch ON. Only this axis touches the camera lifecycle
     *       (onEntered/LeftSafeZone).</li>
     * </ul>
     */
    public void onLocationUpdate(double lat, double lng) {
        if (zones.isEmpty()) {
            cachedZoneName = null;
            cachedPlaceName = null;
            cachedDistanceM = Double.MAX_VALUE;
            if (cachedInSafeZone) {
                // All zones removed while suppressing here
                cachedInSafeZone = false;
                onLeftSafeZone();
            }
            // No zones = outside every zone. Publish "none" so an automation whose
            // last committed state was a zone name doesn't stay stale forever after
            // the user deletes that zone. Automations.update dedups, so this is free.
            publishLocationEvent(null);
            return;
        }

        String prevZoneName = cachedZoneName;
        double nearestDist = Double.MAX_VALUE;
        for (SafeLocation zone : zones) {
            double dist = haversine(lat, lng, zone.getLatitude(), zone.getLongitude());
            if (dist < nearestDist) nearestDist = dist;
        }

        // Overlapping zones: the SMALLEST matching zone wins, so a whole-city
        // zone added before Home can't hide Home (and its automations). An
        // enabled match still beats a disabled one: suppression needs an
        // enabled zone, and identity prefers it too.
        SafeLocation matchedEnabled = smallestMatchingZone(zones, lat, lng, prevZoneName, true);
        SafeLocation matchedDisabled = smallestMatchingZone(zones, lat, lng, prevZoneName, false);

        SafeLocation current = matchedEnabled != null ? matchedEnabled : matchedDisabled;
        String zoneName = current != null ? current.getName() : null;
        cachedZoneName = zoneName;
        cachedPlaceName = current != null && current.namesPlaces() ? zoneName : null;
        // Inside a zone the distance is the one to that zone, not to a nearer other one.
        cachedDistanceM = matchedEnabled == null ? nearestDist
                : haversine(lat, lng, matchedEnabled.getLatitude(), matchedEnabled.getLongitude());

        // Suppression axis: master toggle AND the matched zone's own switch.
        boolean wasSuppressing = cachedInSafeZone;
        boolean nowSuppressing = featureEnabled && matchedEnabled != null;
        cachedInSafeZone = nowSuppressing;
        if (!wasSuppressing && nowSuppressing) {
            onEnteredSafeZone(zoneName);
        } else if (wasSuppressing && !nowSuppressing) {
            onLeftSafeZone();
        }

        // Identity axis: publish the geofence event for automations on EVERY tick,
        // independent of both toggles. Free/no-op when no automation is enabled.
        publishLocationEvent(zoneName);
    }

    /**
     * Smallest zone (by radius) containing the point, among zones whose own
     * switch is {@code enabled}; null when none match. Ties keep list order.
     *
     * <p>Exit hysteresis: once inside a zone, keep it "inside" until the car
     * is beyond radius + HYSTERESIS_M. This stops GPS jitter (±5-20m) from
     * flapping enter/leave at the boundary — critical now that the radius can
     * be as small as 15m (≤ typical GPS error), which would otherwise churn
     * the camera lifecycle and spam location automations on every ~2s tick.
     * Entry still uses the exact radius, so a zone never triggers early.
     * Keyed off the previously resolved zone name alone — a non-null cached
     * zone name already means "we resolved inside that zone last tick", which
     * is the hysteresis precondition. One shared tracker means toggling
     * either the feature or a zone while parked in the hysteresis annulus
     * can't reset it and spuriously fire a leave.
     */
    static SafeLocation smallestMatchingZone(List<SafeLocation> zones, double lat, double lng,
                                             String prevZoneName, boolean enabled) {
        SafeLocation best = null;
        for (SafeLocation zone : zones) {
            if (zone.isEnabled() != enabled) continue;
            if (best != null && zone.getRadiusMeters() >= best.getRadiusMeters()) continue;
            double dist = haversine(lat, lng, zone.getLatitude(), zone.getLongitude());
            boolean isCurrent = zone.getName() != null && zone.getName().equals(prevZoneName);
            double effectiveRadius = isCurrent
                    ? zone.getRadiusMeters() + HYSTERESIS_M : zone.getRadiusMeters();
            if (dist <= effectiveRadius) best = zone;
        }
        return best;
    }

    /**
     * Publish the current geofence zone to automations. Uses the zone name, or "none"
     * when outside every zone. Called on every location tick, independent of the
     * surveillance feature toggle and the per-zone enabled switch.
     *
     * <p>We deliberately do NOT keep a local "last value" dedup latch here.
     * {@link com.overdrive.app.automation.Automations#update} is the single source of
     * truth: it is a no-op when no automation is enabled, and it commits + fires ONLY
     * on a real value transition (atomic compare-and-set on the shared state map). A
     * local latch in front of it was subtly wrong — it advanced even while update()
     * early-returned on the disabled feature, so the state map never got seeded and the
     * FIRST real transition after a location automation was enabled got swallowed by
     * the null→X seed guard. Re-publishing the same value every tick (exactly what the
     * WiFi/Bluetooth events do) is free — update() dedups — and correct across the
     * disabled→enabled boundary. Best-effort — never let an automation-layer hiccup
     * disturb the surveillance geofence.
     */
    private void publishLocationEvent(String zoneName) {
        String value = zoneName != null ? zoneName : "none";
        try {
            com.overdrive.app.automation.Automations.update(
                    com.overdrive.app.automation.condition.BydEvent.LOCATION_ZONE, value);
        } catch (Throwable ignored) {}
    }

    /** Force re-evaluation with current GPS (after zone add/remove/toggle). */
    private void reevaluateZone() {
        GpsMonitor gps = GpsMonitor.getInstance();
        if (gps.hasLocation()) {
            onLocationUpdate(gps.getLatitude(), gps.getLongitude());
        }
    }

    // ========================================================================
    // ZONE TRANSITIONS — Camera Lifecycle Control
    // ========================================================================

    private void onEnteredSafeZone(String zoneName) {
        CameraDaemon.log(TAG + ": ENTERED safe zone '" + zoneName + "' — suppressing surveillance");
        // Only act when the pipeline is actually in SURVEILLANCE mode. The
        // pipeline is shared with CONTINUOUS / DRIVE_MODE / PROXIMITY_GUARD
        // recording — driving home with ACC ON + CONTINUOUS recording would
        // otherwise have its recording torn down here.
        com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
        if (pipeline != null && pipeline.isSurveillanceMode()) {
            // OEM-PARITY: dilink4 keeps the pipeline alive on safe-zone
            // entry — only flip sentry off. oem has no safe-zone feature
            // but its analogous "pause sentry" logic never closes the
            // AVMCamera. Closing the camera here triggers the same
            // close+reopen race that produces all-zero frames on byd_apa.
            //
            // disableSurveillance() (GpuSurveillancePipeline) only sets
            // sentry.disable() + currentMode=Mode.IDLE; it does not touch
            // the camera handle. The pipeline stays alive; the next
            // safe-zone exit re-arms sentry on the live pipeline.
            // Not CameraDaemon.disableSurveillance(), so the timeline is told here.
            com.overdrive.app.server.timeline.TimelineJournal.safeZone(true);
            pipeline.disableSurveillance();
            boolean dilink4 = false;
            try {
                dilink4 = com.overdrive.app.daemon.CameraDaemon.isDilink4ModeActiveStatic();
            } catch (Throwable ignored) {}
            if (!dilink4) {
                pipeline.stop();
            } else {
                CameraDaemon.log(TAG + ": dilink4 oem-parity — keeping pipeline alive on safe-zone entry");
            }
            CameraDaemon.setSafeZoneSuppressed(true);
        } else {
            // Pipeline is busy with continuous / drive recording, or idle. Just
            // mark the suppression flag so when ACC eventually turns off and
            // would have armed sentry, CameraDaemon's ACC-OFF handler skips it.
            CameraDaemon.setSafeZoneSuppressed(true);
        }
        // OEM Dashcam: surv-axis suppression just changed. The OEM resolver
        // reads SafeLocationManager.isInSafeZone() into survSuppressed, so
        // a recalc will re-evaluate keepWarmSurv / surv=continuous and tear
        // down the pipeline here if surveillance was the only consumer.
        // Recording-axis (rec=continuous/smart) is unaffected by safe zones,
        // matching pano dashcam recording behavior.
        try {
            com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
        } catch (Throwable ignored) {}
    }

    private void onLeftSafeZone() {
        CameraDaemon.log(TAG + ": LEFT safe zone — resuming surveillance");
        if (CameraDaemon.isSafeZoneSuppressed()) {
            CameraDaemon.setSafeZoneSuppressed(false);
            com.overdrive.app.server.timeline.TimelineJournal.safeZone(false);
            // Check persisted config — only restart if user actually wants surveillance
            if (com.overdrive.app.config.UnifiedConfigManager.isSurveillanceEnabled()) {
                CameraDaemon.enableSurveillance();   // fires OEM recalc internally
            }
        }
        // OEM Dashcam: SAME recalc that onEnteredSafeZone does, regardless of
        // whether enableSurveillance fired (it early-returns when ACC is ON or
        // master toggle is off). Symmetric with the entered-zone path so the
        // OEM resolver is guaranteed to re-evaluate inSafeZone on every
        // boundary crossing — driving out of zone with ACC still ON would
        // otherwise leave OEM resolver state stale until the next ACC OFF.
        try {
            com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
        } catch (Throwable ignored) {}
    }

    // ========================================================================
    // HAVERSINE FORMULA
    // ========================================================================

    /**
     * Calculate great-circle distance between two GPS coordinates.
     * @return distance in meters
     */
    public static double haversine(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                 + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                 * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_M * c;
    }

    // ========================================================================
    // PERSISTENCE
    // ========================================================================

    private void saveToFile() {
        try {
            JSONObject root = new JSONObject();
            root.put("enabled", featureEnabled);
            JSONArray arr = new JSONArray();
            synchronized (geometryLock) {
                for (SafeLocation z : zones) arr.put(z.toJson());
            }
            root.put("zones", arr);

            File tmp = new File(CONFIG_FILE + ".tmp");
            try (FileWriter w = new FileWriter(tmp)) {
                w.write(root.toString(2));
            }
            File target = new File(CONFIG_FILE);
            if (!tmp.renameTo(target)) {
                // Fallback: direct write
                try (FileWriter w = new FileWriter(target)) {
                    w.write(root.toString(2));
                }
                tmp.delete();
            }
            target.setReadable(true, false);
            target.setWritable(true, false);
        } catch (Exception e) {
            CameraDaemon.log(TAG + ": Failed to save: " + e.getMessage());
        }
    }

    private void loadFromFile() {
        try {
            File file = new File(CONFIG_FILE);
            if (!file.exists()) return;

            StringBuilder sb = new StringBuilder();
            try (FileReader r = new FileReader(file)) {
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            }

            JSONObject root = new JSONObject(sb.toString());
            featureEnabled = root.optBoolean("enabled", true);
            JSONArray arr = root.optJSONArray("zones");
            if (arr != null) {
                List<SafeLocation> loaded = new ArrayList<>();
                for (int i = 0; i < arr.length() && i < MAX_ZONES; i++) {
                    loaded.add(new SafeLocation(arr.getJSONObject(i)));
                }
                synchronized (geometryLock) {
                    zones.clear();
                    zones.addAll(loaded);
                }
            }
        } catch (Exception e) {
            CameraDaemon.log(TAG + ": Failed to load: " + e.getMessage());
        }
    }

    // ========================================================================
    // STATUS (for API responses)
    // ========================================================================

    public JSONObject getStatusJson() {
        JSONObject json = new JSONObject();
        try {
            json.put("featureEnabled", featureEnabled);
            json.put("inSafeZone", cachedInSafeZone);
            json.put("currentZone", cachedZoneName);
            json.put("nearestDistanceM", Math.round(cachedDistanceM));
            json.put("zoneCount", zones.size());

            GpsMonitor gps = GpsMonitor.getInstance();
            GpsMonitor.GpsFixSnapshot fix = gps.getFixSnapshot();
            json.put("hasGps", fix.hasLocation());
            if (fix.hasLocation()) {
                json.put("lat", fix.latitude);
                json.put("lng", fix.longitude);
                json.put("accuracy", fix.accuracy);
                long fixAgeMs = GpsMonitor.fixAgeMs(fix);
                json.put("gpsFixAgeMs", fixAgeMs >= 0L ? fixAgeMs : JSONObject.NULL);
            }

            JSONArray arr = new JSONArray();
            for (SafeLocation z : zones) arr.put(z.toJson());
            json.put("zones", arr);
        } catch (Exception ignored) {}
        return json;
    }
}
