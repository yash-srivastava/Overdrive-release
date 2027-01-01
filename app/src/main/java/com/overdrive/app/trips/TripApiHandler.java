package com.overdrive.app.trips;

import com.overdrive.app.diagnostics.WorkTrace;
import static com.overdrive.app.util.AnalyticsQueryParams.parseQueryParams;
import static com.overdrive.app.util.AnalyticsQueryParams.getIntParam;
import static com.overdrive.app.util.AnalyticsQueryParams.getLongParam;

import com.overdrive.app.storage.removable.RemovableStorageFs;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.VehicleDataMonitor;
import com.overdrive.app.server.Messages;
import com.overdrive.app.storage.StorageManager;
import com.overdrive.app.util.AnalyticsResponses;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Standalone handler for /api/trips/* HTTP requests.
 *
 * Processes trip analytics API endpoints and returns JSONObject responses.
 * Called by HttpServer and internal analytics consumers.
 */
public class TripApiHandler {

    private static final DaemonLogger logger = DaemonLogger.getInstance("TripApiHandler");

    private static final Pattern TRIP_ID_PATTERN =
            Pattern.compile("^/api/trips/(\\d+)(?:/(telemetry|similar|rescore|gps))?$");
    private static final Pattern FUEL_FILL_ID_PATTERN = Pattern.compile("^/api/trips/fuel-fills/(\\d{1,18})$");
    private static final int FUEL_FILLS_DEFAULT_LIMIT = 20;
    private static final int FUEL_FILLS_MAX_LIMIT = 200;

    private final TripAnalyticsManager manager;

    // A handler is built per request but the TripConfig is shared: no overlapping re-read and save.
    private static final Object CONFIG_LOCK = new Object();

    public TripApiHandler(TripAnalyticsManager manager) {
        this.manager = manager;
    }

    /**
     * Handle a /api/trips/* request.
     *
     * @param uri    The full request URI (e.g., "/api/trips?days=7", "/api/trips/123/telemetry")
     * @param method HTTP method (GET, POST, DELETE)
     * @param params Query parameters parsed from the URI (may be empty)
     * @param body   Request body (for POST requests), may be null
     * @return JSONObject response with "success" field; error responses include "_status" field
     */
    public JSONObject handleRequest(String uri, String method, Map<String, String> params, String body) {
        try {
            // Strip query string from URI for path matching
            int queryStart = uri.indexOf('?');
            String path = queryStart >= 0 ? uri.substring(0, queryStart) : uri;

            // Parse query params from URI if not provided externally
            if (params == null) {
                params = new HashMap<>();
            }
            if (queryStart >= 0) {
                parseQueryParams(uri.substring(queryStart + 1), params);
            }

            switch (path) {
                case "/api/trips/bootstrap":
                    if ("GET".equals(method)) return handleGetBootstrap();
                    break;
                case "/api/trips/summary":
                    if ("GET".equals(method)) return handleGetSummary(params);
                    break;
                case "/api/trips/dna":
                    if ("GET".equals(method)) return handleGetDna(params);
                    break;
                case "/api/trips/range":
                    if ("GET".equals(method)) return handleGetRange();
                    break;
                case "/api/trips/range/calibration":
                    if ("POST".equals(method)) return handleSetRangeCalibration(body);
                    if ("DELETE".equals(method)) return handleClearRangeCalibration();
                    return errorResponse("Method not allowed", 405);
                case "/api/trips/config":
                    if ("GET".equals(method)) return handleGetConfig();
                    if ("POST".equals(method)) {
                        synchronized (CONFIG_LOCK) {
                            return handlePostConfig(body);
                        }
                    }
                    break;
                case "/api/trips/storage":
                    if ("GET".equals(method)) return handleGetStorage();
                    if ("POST".equals(method)) return handlePostStorage(body);
                    break;
                case "/api/trips/recover":
                    if ("POST".equals(method)) return handleStartRecoverTrips();
                    break;
                case "/api/trips/recover/status":
                    if ("GET".equals(method)) return handleRecoverStatus();
                    break;
                case "/api/trips/current":
                    if ("GET".equals(method)) return handleGetCurrentTrip();
                    break;
                case "/api/trips/fuel-fills":
                    if ("GET".equals(method)) return handleGetFuelFills(params);
                    if ("POST".equals(method)) return handleAddFuelFill(body);
                    return errorResponse("Method not allowed", 405);
                case "/api/trips":
                case "/api/trips/":
                    if ("GET".equals(method)) return handleListTrips(params);
                    break;
                default:
                    Matcher fill = FUEL_FILL_ID_PATTERN.matcher(path);
                    if (fill.matches()) {
                        if (!"DELETE".equals(method)) return errorResponse("Method not allowed", 405);
                        return handleDeleteFuelFill(Long.parseLong(fill.group(1)));
                    }
                    Matcher matcher = TRIP_ID_PATTERN.matcher(path);
                    if (matcher.matches()) return handleTripRoute(matcher, method, params);
            }

            // No matching route
            return errorResponse("Not found", 404);

        } catch (Exception e) {
            logger.error("Error handling request: " + uri, e);
            return errorResponse(Messages.get("errors.trips_internal_error_with_detail", String.valueOf(e.getMessage())), 500);
        }
    }

    /** Dispatch ID routes after checking the verb, database and trip record. */
    private JSONObject handleTripRoute(Matcher matcher, String method, Map<String, String> params) {
        String action = matcher.group(2);
        if (action != null && !("rescore".equals(action) ? "POST" : "GET").equals(method)) {
            return errorResponse("Not found", 404);
        }
        // The bare ID route historically parses the ID even for an unsupported verb.
        long tripId = Long.parseLong(matcher.group(1));
        if (action == null && !"GET".equals(method) && !"DELETE".equals(method)) {
            return errorResponse("Not found", 404);
        }

        TripDatabase db = manager.getDatabase();
        if (db == null) {
            return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        }
        TripRecord trip = db.getTrip(tripId);
        if (trip == null) {
            return errorResponse(Messages.get("errors.trips_not_found"), 404);
        }

        if (action == null) {
            return "GET".equals(method) ? tripResponse(trip, "trip detail") : handleDeleteTrip(db, tripId, trip);
        }
        switch (action) {
            case "telemetry": return handleTelemetry(trip, false, 0);
            case "gps": return handleTelemetry(trip, true, getIntParam(params, "points", 0));
            case "similar": return handleGetSimilarTrips(db, tripId, trip);
            case "rescore": return handleRescoreTrip(db, tripId, trip);
            default: return errorResponse("Not found", 404);
        }
    }

    // ==================== ENDPOINT HANDLERS ====================

    /**
     * GET /api/trips/bootstrap — composite first-paint payload for trips.html.
     *
     * <p>Returns {@code {success, bootstrap: {config, storage, dna, summary,
     * range, trips}}} in a single response by internally invoking the six
     * existing per-section handlers. This saves 6 sequential RTTs on
     * trips.html init; in practice this means the storage card paints in
     * &lt;100ms instead of the 10-20 minute window it took while
     * {@code getTripsSize()} walked the FUSE-mounted SD card. (The DB-backed
     * size accounting fixes the underlying walk; this endpoint cuts the
     * round-trip cost on top.)
     *
     * <p>Inner responses are stripped of {@code success} (the outer wrapper
     * carries it) and {@code _status} (an internal HTTP-status hint, not
     * client data). Other keys are preserved verbatim so the JS-side
     * {@code _applyXPayload} helpers can consume the same shape they get
     * from a direct fetch of each section.
     *
     * <p>If any inner handler errors out, the corresponding section is
     * replaced with {@code {error: "..."}} and the rest of the payload
     * still ships — the JS bootstrap path tolerates missing sections by
     * skipping the matching {@code _apply}.
     *
     * <p>Defaults match the JS loader call sites: {@code days=30} for DNA,
     * {@code days=7} for summary, {@code days=7&limit=20&offset=0} for the
     * trip list (matches {@code TRIPS.pageSize}).
     */
    private JSONObject handleGetBootstrap() {
        JSONObject bootstrap = new JSONObject();
        JSONObject response = new JSONObject();
        try {
            bootstrap.put("config", invokeSectionStripped(this::handleGetConfig));
            bootstrap.put("storage", invokeSectionStripped(this::handleGetStorage));

            Map<String, String> dnaParams = new HashMap<>();
            dnaParams.put("days", "30");
            bootstrap.put("dna", invokeSectionStripped(() -> handleGetDna(dnaParams)));

            Map<String, String> summaryParams = new HashMap<>();
            summaryParams.put("days", "7");
            bootstrap.put("summary", invokeSectionStripped(() -> handleGetSummary(summaryParams)));

            bootstrap.put("range", invokeSectionStripped(this::handleGetRange));

            Map<String, String> tripsParams = new HashMap<>();
            tripsParams.put("days", "7");
            tripsParams.put("limit", "20");
            tripsParams.put("offset", "0");
            bootstrap.put("trips", invokeSectionStripped(() -> handleListTrips(tripsParams)));

            response.put("success", true);
            response.put("bootstrap", bootstrap);
        } catch (Exception e) {
            logger.error("Error building bootstrap response", e);
            // Ensure caller still gets a valid envelope even on partial failure.
            AnalyticsResponses.completeBootstrapFailure(response, bootstrap, e);
        }
        return response;
    }

    private JSONObject invokeSectionStripped(java.util.function.Supplier<JSONObject> handler) {
        JSONObject result = AnalyticsResponses.section(handler, logger::warn);
        if (result != null && result.has("error")) WorkTrace.state(5, false);
        return result;
    }

    /**
     * GET /api/trips — list trips.
     * Query: days (default 7), limit (default 50), offset (default 0).
     *
     * <p>Pagination via offset. A client doing Load More keeps the same
     * {@code days} and increments {@code offset} by the size of the previous
     * response. The server returns up to {@code limit} rows starting at
     * {@code offset}; a short page (length &lt; limit) signals end-of-data.
     */
    private JSONObject handleListTrips(Map<String, String> params) {
        int days = getIntParam(params, "days", 7);
        int limit = getIntParam(params, "limit", 50);
        int offset = getIntParam(params, "offset", 0);
        // Custom date range (epoch ms). When either bound is present we take
        // the explicit-range path; otherwise fall back to the "last N days"
        // window so existing callers (and the day-preset filters) are unchanged.
        long fromMs = getLongParam(params, "from", 0L);
        long toMs = getLongParam(params, "to", 0L);

        TripDatabase db = manager.getDatabase();
        if (db == null) {
            return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        }

        List<TripRecord> trips = (fromMs > 0 || toMs > 0)
                ? db.getTripsBetween(fromMs, toMs, limit, offset)
                : db.getTripsWithoutMoments(days, limit, offset);
        JSONArray tripsArray = new JSONArray();
        for (TripRecord trip : trips) {
            enrichTripEnergy(trip);
            tripsArray.put(trip.toSummaryJson());
        }

        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("trips", tripsArray);
        } catch (Exception e) {
            logger.error("Error building trips list response", e);
        }
        return response;
    }

    // Background-recovery state. The scan can take minutes on a large FUSE SD,
    // so POST /api/trips/recover validates + starts a worker and returns
    // immediately; the UI polls GET /api/trips/recover/status. Single global
    // state is fine — recovery is single-flighted in TripDatabase anyway.
    private static final java.util.concurrent.atomic.AtomicBoolean recoverRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile JSONObject lastRecoverResult = null;   // null until first run completes

    /**
     * POST /api/trips/recover — START a background rebuild of trip rows from
     * surviving {@code <id>.jsonl.gz} telemetry files whose DB row is missing
     * (history lost to the SD-drop reaper bug; the files were never touched).
     * Validates synchronously (fast), then runs the scan off the HTTP thread.
     * Returns {started:true} or {started:false,running:true} if already going.
     */
    private JSONObject handleStartRecoverTrips() {
        final TripDatabase db = manager.getDatabase();
        if (db == null) {
            return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        }

        final com.overdrive.app.storage.StorageManager sm;
        try {
            sm = com.overdrive.app.storage.StorageManager.getInstance();
        } catch (Throwable e) {
            return errorResponse(Messages.get("errors.trips_storage_unavailable"), 500);
        }

        // Configured trips volume is external but not mounted → can't read the
        // files; return the "insert the card" 409 FIRST (don't gate on the dir
        // scan: getAllTripsDirs always includes the internal fallback dir).
        boolean configuredExternalButUnmounted = false;
        try {
            com.overdrive.app.storage.StorageManager.StorageType configured = sm.getTripsStorageType();
            if (configured == com.overdrive.app.storage.StorageManager.StorageType.SD_CARD && !sm.isSdCardAvailable()) {
                configuredExternalButUnmounted = true;
            } else if (configured == com.overdrive.app.storage.StorageManager.StorageType.USB && !sm.isUsbAvailable()) {
                configuredExternalButUnmounted = true;
            }
        } catch (Throwable ignored) {}
        if (configuredExternalButUnmounted) {
            return errorResponse(Messages.get("errors.trips_storage_card_missing"), 409);
        }

        final java.util.List<java.io.File> dirs = new java.util.ArrayList<>();
        try {
            java.util.List<java.io.File> resolved = sm.getAllTripsDirs();
            if (resolved != null) dirs.addAll(resolved);
        } catch (Throwable ignored) {}
        // The in-flight journal lives on internal storage now; a crash leaves
        // its file there, so the manual recover must scan that dir as well.
        try {
            java.io.File journalDir = sm.getTripJournalDir();
            if (journalDir != null && !dirs.contains(journalDir)) dirs.add(journalDir);
        } catch (Throwable ignored) {}
        boolean haveAnyDir = false;
        if (dirs != null) {
            for (java.io.File d : dirs) { if (d != null && RemovableStorageFs.isDirectory(d)) { haveAnyDir = true; break; } }
        }
        if (!haveAnyDir) {
            return errorResponse(Messages.get("errors.trips_storage_unavailable_now"), 409);
        }

        // Single-flight at the handler level too (in addition to TripDatabase's
        // own guard) so we don't spawn a redundant worker.
        if (!recoverRunning.compareAndSet(false, true)) {
            JSONObject busy = new JSONObject();
            try { busy.put("started", false); busy.put("running", true);
                  busy.put("message", Messages.get("errors.trips_recovery_running")); } catch (Exception ignored) {}
            return busy;
        }
        lastRecoverResult = null;

        Thread worker = new Thread(() -> {
            try {
                TripDatabase.RecoveryResult r = db.recoverTripsFromDisk(dirs);
                if (r.recovered > 0) {
                    try { sm.ensureTripsSpace(0); }   // re-enforce limit + refresh size cache
                    catch (Exception ex) { logger.warn("Async trips cleanup after recovery failed: " + ex.getMessage()); }
                }
                // Also fill in DNA scores for finalized rows that recovery closed
                // before it learned to score them (all five sub-scores at 0). The
                // user pressed "Recover" because a trip looks incomplete — this
                // is the row they are looking at.
                int rescored = 0;
                try { rescored = db.rescoreUnscoredTrips(50); }
                catch (Throwable ex) { logger.warn("Rescore sweep after recovery failed: " + ex.getMessage()); }
                lastRecoverResult = buildRecoverResult(r, rescored);
            } catch (Throwable t) {
                logger.error("Trips recovery worker failed", t);
                JSONObject err = new JSONObject();
                try { err.put("success", false); err.put("done", true);
                      err.put("message", Messages.get("errors.trips_recovery_failed", String.valueOf(t.getMessage()))); } catch (Exception ignored) {}
                lastRecoverResult = err;
            } finally {
                recoverRunning.set(false);
            }
        }, "TripsRecover");
        // start() can throw (OutOfMemoryError "unable to create native thread"
        // under thread-count/ulimit pressure) BEFORE the runnable's finally can
        // reset recoverRunning. Without this guard the single-flight latch would
        // stay true for the daemon's life, wedging ALL future recovery (every
        // POST loses the CAS, status forever reports running). Catch Throwable
        // (the OOM case is an Error, not an Exception) and release the latch.
        try {
            worker.start();
        } catch (Throwable t) {
            recoverRunning.set(false);
            logger.error("Failed to start TripsRecover worker", t);
            return errorResponse(Messages.get("errors.trips_recovery_start_failed"), 500);
        }

        JSONObject started = new JSONObject();
        try { started.put("started", true); started.put("running", true); } catch (Exception ignored) {}
        return started;
    }

    /**
     * GET /api/trips/recover/status — poll the background recovery. Returns
     * {running:true} while in progress, or the final {done:true, success,
     * scanned, recovered, skipped, message} once complete.
     */
    private JSONObject handleRecoverStatus() {
        JSONObject resp = new JSONObject();
        try {
            if (recoverRunning.get()) {
                resp.put("running", true);
                resp.put("done", false);
            } else if (lastRecoverResult != null) {
                return lastRecoverResult;   // already carries done:true
            } else {
                resp.put("running", false);
                resp.put("done", false);    // no run yet this session
            }
        } catch (Exception e) {
            logger.error("Error building recover status", e);
        }
        return resp;
    }

    private JSONObject buildRecoverResult(TripDatabase.RecoveryResult r, int rescored) {
        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("done", true);
            response.put("scanned", r.scanned);
            response.put("recovered", r.recovered);
            response.put("skipped", r.skipped);
            response.put("rescored", rescored);
            String msg;
            if (r.recovered > 0) {
                msg = countMessage("messages.trips_recover_recovered", r.recovered);
                if (rescored > 0) {
                    msg += " " + countMessage("messages.trips_recover_also_rescored", rescored);
                }
            } else if (rescored > 0) {
                msg = countMessage("messages.trips_recover_rescored_only", rescored);
            } else if (r.scanned == 0) {
                msg = Messages.get("messages.trips_recover_no_files");
            } else {
                msg = Messages.get("messages.trips_recover_nothing_missing");
            }
            response.put("message", msg);
        } catch (Exception e) {
            logger.error("Error building recover response", e);
        }
        return response;
    }

    /** {@code prefix + "_one"} or {@code "_many"}: the catalog has no plural format. */
    private static String countMessage(String prefix, int count) {
        return Messages.get(prefix + (count == 1 ? "_one" : "_many"), String.valueOf(count));
    }

    /**
     * POST /api/trips/{id}/rescore — recompute a finalized trip's DNA scores
     * from its telemetry file and return the updated trip. 409 while the trip
     * is still in flight; 410 when there is no readable telemetry for it.
     */
    private JSONObject handleRescoreTrip(TripDatabase db, long tripId, TripRecord existing) {
        TripRecord active = manager.getActiveTrip();
        if (existing.endTime == 0 || (active != null && active.id == tripId)) {
            return errorResponse(Messages.get("errors.trips_still_in_progress"), 409);
        }
        if (existing.telemetryFilePath == null || existing.telemetryFilePath.isEmpty()
                || TripDatabase.isImportedPath(existing.telemetryFilePath)
                || !RemovableStorageFs.isFile(new File(existing.telemetryFilePath))) {
            return errorResponse(Messages.get("errors.trips_telemetry_unavailable"), 410);
        }
        TripRecord updated = db.rescoreTripFromTelemetry(tripId);
        if (updated == null) {
            return errorResponse(Messages.get("errors.trips_not_enough_telemetry"), 422);
        }
        return tripResponse(updated, "rescore");
    }

    private JSONObject tripResponse(TripRecord trip, String label) {
        enrichTripEnergy(trip);
        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("trip", trip.toJson());
        } catch (Exception e) {
            logger.error("Error building " + label + " response", e);
        }
        return response;
    }

    /**
     * GET /api/trips/{id}/telemetry or /gps — full samples or a GPS-only trace. {@code maxPoints} thins the trace
     * evenly to about that many (0 = all): an hour of driving holds 18,000 fixes, a small map needs a few hundred.
     */
    private JSONObject handleTelemetry(TripRecord trip, boolean gpsOnly, int maxPoints) {
        String filePath = trip.telemetryFilePath;
        if (filePath == null || filePath.isEmpty()) {
            return errorResponse(Messages.get("errors.trips_telemetry_unavailable"), 410);
        }

        File telemetryFile = new File(filePath);
        if (!RemovableStorageFs.exists(telemetryFile)) {
            return errorResponse(Messages.get("errors.trips_telemetry_unavailable"), 410);
        }

        JSONArray data = new JSONArray();
        List<TelemetrySample> samples = TelemetryStore.readFromFile(telemetryFile);
        int step = maxPoints > 0 ? Math.max(1, (samples.size() + maxPoints - 1) / maxPoints) : 1;
        int fixes = 0;
        JSONArray skipped = null;
        for (TelemetrySample sample : samples) {
            if (!gpsOnly) {
                data.put(sample.toJson());
            } else if (TelemetrySample.hasGpsFix(sample.lat, sample.lon)) {
                try {
                    JSONArray point = new JSONArray();
                    point.put(sample.lat);
                    point.put(sample.lon);
                    boolean keep = fixes++ % step == 0;
                    if (keep) data.put(point);
                    skipped = keep ? null : point;
                } catch (Exception ignored) {}
            }
        }
        if (skipped != null) data.put(skipped);   // the trace ends where the trip ended

        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put(gpsOnly ? "gps" : "telemetry", data);
        } catch (Exception e) {
            logger.error("Error building " + (gpsOnly ? "GPS trace" : "telemetry") + " response", e);
        }
        return response;
    }

    /**
     * DELETE /api/trips/{id} — delete trip record + telemetry file.
     */
    private JSONObject handleDeleteTrip(TripDatabase db, long tripId, TripRecord trip) {
        // Delete the database record FIRST, then the file. This ordering is
        // self-healing across a crash between the two steps: an orphaned FILE
        // (row gone, file left) is reaped by the storage disk-walk reaper, but an
        // orphaned ROW (file gone, row left) would keep the trips size SUM inflated
        // and wedge the limit gate (it fires every 30s freeing nothing). The
        // previous file-then-row order created exactly that orphan-row window.
        boolean deleted = db.deleteTrip(tripId);
        if (!deleted) {
            return errorResponse(Messages.get("errors.trips_delete_failed"), 500);
        }

        // Delete telemetry file if it exists
        if (trip.telemetryFilePath != null && !trip.telemetryFilePath.isEmpty()) {
            File telemetryFile = new File(trip.telemetryFilePath);
            if (RemovableStorageFs.exists(telemetryFile)) {
                if (RemovableStorageFs.delete(telemetryFile)) {
                    logger.info("Deleted telemetry file: " + telemetryFile.getName());
                } else {
                    logger.warn("Failed to delete telemetry file: " + telemetryFile.getName());
                }
            }
        }

        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
        } catch (Exception e) {
            logger.error("Error building delete response", e);
        }
        return response;
    }

    /**
     * GET /api/trips/summary — weekly rollup.
     * Query: days (default 7).
     */
    private JSONObject handleGetSummary(Map<String, String> params) {
        int days = getIntParam(params, "days", 7);
        // Convert days to approximate weeks (round up)
        int weeks = Math.max(1, (days + 6) / 7);

        TripDatabase db = manager.getDatabase();
        if (db == null) {
            return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        }

        List<WeeklyRollup> rollups = db.getRecentWeeklyRollups(weeks);
        JSONArray rollupsArray = new JSONArray();
        for (WeeklyRollup rollup : rollups) {
            rollupsArray.put(rollup.toJson());
        }

        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("summary", rollupsArray);
            response.put("period", buildPeriodTotals(db, params, days));
        } catch (Exception e) {
            logger.error("Error building summary response", e);
        }
        return response;
    }

    /** Upper bound on the trips one period total reads (years of daily driving). */
    private static final int PERIOD_TOTALS_MAX_TRIPS = 5000;

    /**
     * Totals for exactly the trips GET /api/trips lists for the same window — the last
     * {@code days} days, or {@code from}/{@code to} — so the summary tiles agree with the list.
     * The weekly rollups only describe calendar weeks. Each trip is enriched and summed the way
     * the web page sums the trips it has loaded.
     */
    private JSONObject buildPeriodTotals(TripDatabase db, Map<String, String> params, int days)
            throws Exception {
        long fromMs = getLongParam(params, "from", 0L);
        long toMs = getLongParam(params, "to", 0L);
        boolean range = fromMs > 0 || toMs > 0;
        long from = range ? fromMs : System.currentTimeMillis() - ((long) days * 86400000L);
        long to = range ? toMs : Long.MAX_VALUE;
        List<TripRecord> trips = db.getTripsBetweenWithoutMoments(from, to, PERIOD_TOTALS_MAX_TRIPS);

        // The page's SoC fallback for trips without a kWh figure uses this pack size.
        double nominalKwh = 0;
        try {
            com.overdrive.app.abrp.SohEstimator soh =
                com.overdrive.app.monitor.SocHistoryDatabase.getInstance().getSohEstimator();
            if (soh != null) nominalKwh = soh.getNominalCapacityKwh();
        } catch (Throwable ignored) {}

        double distance = 0, energy = 0, cost = 0, socDelta = 0, litres = 0, fuelCost = 0;
        long duration = 0, scoreSum = 0;
        int scored = 0;
        double consumptionKwh = 0, consumptionKm = 0, fuelKm = 0;
        int pricedTrips = 0, partlyPricedTrips = 0;
        java.util.Set<String> currencies = new java.util.LinkedHashSet<>();
        TripConfig config = manager.getConfig();
        boolean anyPhev = false;
        for (TripRecord t : trips) {
            enrichTripEnergy(t);
            distance += t.distanceKm;
            duration += t.durationSeconds;
            double e = t.getEnergyUsedKwh();
            if (e <= 0 && t.socEnd > 0 && t.socStart > t.socEnd) {
                double pack = (t.kwhStart > 0 && t.socStart > 5) ? t.kwhStart / (t.socStart / 100.0)
                        : (nominalKwh > 0 ? nominalKwh : 82.56);
                e = ((t.socStart - t.socEnd) / 100.0) * pack;
            }
            energy += e;
            cost += t.tripCost;
            if (t.socEnd > 0 && t.socStart > t.socEnd) socDelta += t.socStart - t.socEnd;
            int a = t.anticipationScore, s = t.smoothnessScore, sd = t.speedDisciplineScore,
                    ef = t.efficiencyScore, c = t.consistencyScore;
            if (a != 0 || s != 0 || sd != 0 || ef != 0 || c != 0) {
                scoreSum += (a + s + sd + ef + c) / 5;
                scored++;
            }
            if (t.isPhev) anyPhev = true;
            litres += t.litresUsed;
            fuelCost += t.fuelCost;

            // Averages take only distance whose energy is known (a recovered or partial trip has none), and
            // engine kilometres would read as free electric driving. Without a kWh reading a flat SoC counts as
            // zero, since the drops are estimated: taking only those would read too high.
            boolean known = (t.kwhStart > 0 && t.kwhEnd > 0) || t.hasMeteredEnergy()
                    || (nominalKwh > 0 && t.socStart > 0 && t.socStart == t.socEnd);
            boolean electric = known && Boolean.FALSE.equals(t.engineRan());
            if (electric) {
                consumptionKwh += t.getSignedEnergyKwh();
                consumptionKm += t.distanceKm;
            }
            if (electric || t.litresUsed > 0.05) fuelKm += t.distanceKm;

            // A trip that drew nothing is priced too: it cost zero.
            if (t.tripCost > 0 || (electric && t.electricityRate > 0)) pricedTrips++;
            if (t.tripCost > 0) {
                // A hybrid's cost can lack its petrol (no price, litres not measured, engine use unknown) or its electricity.
                boolean noPetrol = t.fuelCost <= 0 && !Boolean.FALSE.equals(t.engineRan());
                if (noPetrol || (t.fuelCost > 0 && t.electricCost <= 0 && e > 0)) partlyPricedTrips++;
                currencies.add(t.currency != null && !t.currency.isEmpty() ? t.currency
                        : config != null ? config.getCurrency() : "");
            }
        }

        JSONObject period = new JSONObject();
        period.put("tripCount", trips.size());
        period.put("totalDistanceKm", distance);
        period.put("totalDurationSeconds", duration);
        period.put("scoredTrips", scored);
        if (scored > 0) period.put("avgScore", scoreSum / scored);
        period.put("totalEnergyKwh", energy);
        period.put("consumptionKwh", consumptionKwh);
        period.put("consumptionKm", consumptionKm);
        period.put("fuelKm", fuelKm);
        period.put("totalSocDelta", socDelta);
        period.put("totalCost", cost);
        period.put("pricedTrips", pricedTrips);
        period.put("partlyPricedTrips", partlyPricedTrips);
        // Amounts in two currencies have no sum; one that is not today's currency keeps its own name.
        period.put("mixedCurrencies", currencies.size() > 1);
        if (currencies.size() == 1) period.put("costCurrency", currencies.iterator().next());
        period.put("totalLitres", litres);
        period.put("totalFuelCost", fuelCost);
        period.put("anyPhev", anyPhev);
        period.put("truncated", trips.size() >= PERIOD_TOTALS_MAX_TRIPS);
        return period;
    }

    /**
     * GET /api/trips/dna — average DNA scores.
     * Query: days (default 30).
     */
    private JSONObject handleGetDna(Map<String, String> params) {
        int days = getIntParam(params, "days", 30);

        TripDatabase db = manager.getDatabase();
        if (db == null) {
            return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        }

        DnaScores scores = db.getAverageDna(days);
        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            if (scores != null) {
                response.put("dna", scores.toJson());
            } else {
                response.put("dna", JSONObject.NULL);
            }
        } catch (Exception e) {
            logger.error("Error building DNA response", e);
        }
        return response;
    }

    /**
     * GET /api/trips/range — personalized range estimate from the current SoC, the outside
     * temperature and the drive in progress.
     */
    private JSONObject handleGetRange() {
        RangeEstimator estimator = manager.getRangeEstimator();
        TripDatabase db = manager.getDatabase();

        if (estimator == null || db == null) {
            JSONObject response = new JSONObject();
            try {
                response.put("success", true);
                response.put("range", JSONObject.NULL);
                // Distinguish "feature is off" from "not driven enough yet".
                // These are null precisely because initComponents() never ran,
                // which is only ever caused by tripAnalytics.enabled=false.
                // Reporting "Not enough data" for a disabled subsystem is what
                // made this state undiagnosable in the field: the UI showed an
                // innocuous empty state and the daemon logged no error.
                boolean disabled = !manager.isEnabled();
                response.put("enabled", !disabled);
                response.put("message", Messages.get(disabled
                    ? "errors.trips_analytics_disabled"
                    : "errors.trips_not_enough_data"));
            } catch (Exception e) {
                logger.error("Error building range response", e);
            }
            return response;
        }

        try {
            double currentSoc = readSocPercent();
            double tempC = readOutsideTempC();
            TripRecord liveTrip = null;
            try {
                liveTrip = manager.getLiveTripSnapshot();
            } catch (Exception e) {
                logger.debug("Live trip unavailable: " + e.getMessage());
            }

            RangeEstimate estimate = estimator.estimate(currentSoc, tempC, liveTrip);

            JSONObject response = new JSONObject();
            response.put("success", true);
            if (estimate != null) {
                // Add built-in range for comparison
                try {
                    com.overdrive.app.monitor.DrivingRangeData rangeData =
                            VehicleDataMonitor.getInstance().getDrivingRange();
                    if (rangeData != null) {
                        estimate.builtInRangeKm = rangeData.elecRangeKm;
                    }
                } catch (Exception e) {
                    logger.debug("Could not read built-in range: " + e.getMessage());
                }
                response.put("range", estimate.toJson());
            } else {
                response.put("range", JSONObject.NULL);
                response.put("message", Messages.get("errors.trips_not_enough_data"));
            }

            // PHEV — petrol leg. The LEARNED estimate needs a user-set tank
            // capacity AND enough fuel-mode trips, so the vehicle's own HAL
            // fuel range ships alongside it as an immediate fallback. Keys are
            // simply absent on BEVs.
            try {
                com.overdrive.app.monitor.VehicleDataMonitor vdm =
                        com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
                if (vdm.isPhev()) {
                    com.overdrive.app.monitor.DrivingRangeData rangeData = vdm.getDrivingRange();
                    TripConfig cfg = manager.getConfig();
                    double halFuelKm = (rangeData != null) ? rangeData.fuelRangeKm : 0;
                    if (halFuelKm > 0) response.put("halFuelRangeKm", halFuelKm);
                    if (rangeData != null && rangeData.hasFuelPercent()) {
                        response.put("fuelPercent", rangeData.fuelPercent);
                    }

                    RangeEstimate fuelEst = null;
                    if (rangeData != null && rangeData.hasFuelPercent()
                            && cfg != null && cfg.getTankCapacityL() > 0) {
                        fuelEst = estimator.estimateFuelRange(
                                rangeData.fuelPercent, cfg.getTankCapacityL(), tempC);
                        if (fuelEst != null) {
                            fuelEst.builtInRangeKm = rangeData.fuelRangeKm;
                            response.put("fuelRange", fuelEst.toJson());
                        }
                    }

                    // Combined headline: learned figure per leg, else that leg's
                    // HAL value. Each leg falls back independently — using 0 for
                    // an unseeded electric leg would report a "combined" range
                    // smaller than the petrol leg alone.
                    double petrolKm = (fuelEst != null) ? fuelEst.predictedRangeKm : halFuelKm;
                    double evKm = (estimate != null) ? estimate.predictedRangeKm
                            : ((rangeData != null) ? rangeData.elecRangeKm : 0);
                    if (petrolKm > 0 && evKm > 0) {
                        response.put("totalRangeKm", evKm + petrolKm);
                    }
                }
            } catch (Exception e) {
                logger.debug("Fuel range estimate skipped: " + e.getMessage());
            }
            return response;

        } catch (Exception e) {
            logger.error("Error computing range estimate", e);
            JSONObject response = new JSONObject();
            try {
                response.put("success", true);
                response.put("range", JSONObject.NULL);
                response.put("message", Messages.get("errors.trips_not_enough_data"));
            } catch (Exception ex) {
                // ignore
            }
            return response;
        }
    }

    /**
     * POST /api/trips/range/calibration — the driver's pick of their real range, sent as the
     * consumption it implies ({@code kwhPer100Km}, plus {@code rangeKm} for display). Replies
     * with the fresh range payload; 409 ({@code reason} out_of_band / no_model) when the pick no
     * longer fits the trips-only band.
     */
    private JSONObject handleSetRangeCalibration(String body) {
        RangeEstimator estimator = manager.getRangeEstimator();
        if (estimator == null || manager.getDatabase() == null) {
            return errorResponse(Messages.get("errors.trips_analytics_disabled"), 503);
        }
        JSONObject in;
        try {
            in = new JSONObject(body != null && !body.trim().isEmpty() ? body : "{}");
        } catch (Exception e) {
            return errorResponse("Invalid JSON", 400);
        }
        if (in.optBoolean("clear", false)) return handleClearRangeCalibration();
        double kwhPer100Km = in.optDouble("kwhPer100Km", Double.NaN);
        double rangeKm = in.optDouble("rangeKm", Double.NaN);
        if (!Double.isFinite(kwhPer100Km)) return errorResponse("kwhPer100Km is required", 400);

        RangeEstimator.CalibrationOutcome outcome = estimator.calibrate(
                kwhPer100Km, rangeKm, readSocPercent(), readOutsideTempC());
        switch (outcome) {
            case SAVED: {
                JSONObject response = handleGetRange();
                try { response.put("calibrated", true); } catch (Exception ignored) {}
                return response;
            }
            case OUT_OF_BAND:
                return withReason(errorResponse(Messages.get("errors.trips_range_pick_out_of_band"), 409),
                        "out_of_band");
            case NO_MODEL:
                return withReason(errorResponse(Messages.get("errors.trips_not_enough_data"), 409), "no_model");
            case INVALID:
                return errorResponse("kwhPer100Km is out of range", 400);
            default:
                return errorResponse(Messages.get("errors.trips_range_calibration_save_failed"), 500);
        }
    }

    /** DELETE /api/trips/range/calibration — back to trips alone. */
    private JSONObject handleClearRangeCalibration() {
        RangeEstimator estimator = manager.getRangeEstimator();
        if (estimator == null || manager.getDatabase() == null) {
            return errorResponse(Messages.get("errors.trips_analytics_disabled"), 503);
        }
        if (!estimator.clearCalibration()) {
            return errorResponse(Messages.get("errors.trips_range_calibration_remove_failed"), 500);
        }
        JSONObject response = handleGetRange();
        try { response.put("cleared", true); } catch (Exception ignored) {}
        return response;
    }

    private static JSONObject withReason(JSONObject error, String reason) {
        try { error.put("reason", reason); } catch (Exception ignored) {}
        return error;
    }

    private static double readSocPercent() {
        try {
            com.overdrive.app.monitor.BatterySocData socData =
                    VehicleDataMonitor.getInstance().getBatterySoc();
            if (socData != null) return socData.socPercent;
        } catch (Exception e) {
            logger.debug("Could not read SoC: " + e.getMessage());
        }
        return 0;
    }

    /** Outside temperature in °C, NaN when no source answers. */
    private static double readOutsideTempC() {
        int extTemp = 20; // Default mild temperature
        boolean extTempFromSnapshot = false;
        boolean extTempKnown = false;
        try {
            // NORMALIZED TELEMETRY FIRST (R25). The previous code linked
            // android.hardware.bydauto.instrument.BYDAutoInstrumentDevice
            // as a DIRECT compile-time reference: on firmware without the
            // class the first execution throws NoClassDefFoundError — an
            // Error, not an Exception — straight through the old catch and
            // out of this handler. The snapshot read has no SDK linkage,
            // and the legacy fallback below is reflection-based so it can
            // only fail with catchable exceptions.
            com.overdrive.app.byd.BydDataCollector collector =
                    com.overdrive.app.byd.BydDataCollector.getInstance();
            if (collector.isInitialized()) {
                com.overdrive.app.byd.BydVehicleData data = collector.getData();
                if (data != null && !Double.isNaN(data.outsideTempC)) {
                    extTemp = (int) Math.round(data.outsideTempC);
                    extTempFromSnapshot = true;
                    extTempKnown = extTemp >= -50 && extTemp <= 60;
                }
            }
        } catch (Throwable t) {
            logger.debug("Could not read external temp from snapshot: " + t.getMessage());
        }
        if (!extTempFromSnapshot) {
            try {
                // Legacy fallback: same source as before, linkage-safe.
                Class<?> instrumentClass = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice");
                java.lang.reflect.Method getInst = instrumentClass.getMethod("getInstance", android.content.Context.class);
                Object instrumentDevice = getInst.invoke(null, (android.content.Context) null);
                if (instrumentDevice != null) {
                    java.lang.reflect.Method getTemp = instrumentClass.getMethod("getOutCarTemperature");
                    extTemp = (Integer) getTemp.invoke(instrumentDevice);
                    extTempKnown = extTemp >= -50 && extTemp <= 60;
                }
            } catch (Throwable t) {
                logger.debug("Could not read external temp: " + t.getMessage());
            }
        }
        return extTempKnown ? extTemp : Double.NaN;
    }

    /**
     * GET /api/trips/config — get config state.
     */
    private JSONObject handleGetConfig() {
        TripConfig config = manager.getConfig();
        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            JSONObject configJson;
            if (config != null) {
                // Re-read from UnifiedConfigManager before serving so a
                // rate/currency edit made on the Charging page (which writes the
                // shared tripAnalytics section) is reflected here without a
                // daemon restart. Without this, the in-memory TripConfig cached
                // at init serves a stale value and the two pages disagree.
                synchronized (CONFIG_LOCK) {
                    config.load();
                    configJson = config.toJson();
                }
            } else {
                configJson = new JSONObject();
                configJson.put("enabled", false);
            }
            // Surface the SOH-estimator's current nominal capacity so the
            // web summary/cost paths fall back to the user's pack rather
            // than the hard-coded 82.56 kWh default. Read defensively —
            // any failure leaves the field absent and JS falls through.
            try {
                com.overdrive.app.abrp.SohEstimator soh =
                    com.overdrive.app.monitor.SocHistoryDatabase.getInstance().getSohEstimator();
                if (soh != null) {
                    double nominal = soh.getNominalCapacityKwh();
                    if (nominal > 0) {
                        configJson.put("nominalKwh", nominal);
                        configJson.put("nominalSource", soh.getNominalSource());
                    }
                }
            } catch (Throwable t) {
                logger.debug("nominalKwh enrichment skipped: " + t.getMessage());
            }
            // Drivetrain probe — gates PHEV-only UI rows (tank capacity,
            // fuel price, l/100 km capsule on trip cards). Cached for 60 s
            // so this is effectively free on every config refresh.
            try {
                configJson.put("isPhev",
                        com.overdrive.app.monitor.VehicleDataMonitor.getInstance().isPhev());
            } catch (Throwable t) {
                logger.debug("isPhev probe skipped: " + t.getMessage());
            }
            // The rate the NEXT trip will actually be costed at: the last
            // charge's tariff when one exists, else the configured rate above.
            // Surfaced so the settings note can name the real number instead of
            // describing the rule abstractly — and so the UI can stay silent
            // when there's nothing to report (no charge history yet).
            try {
                org.json.JSONObject lastCharge = com.overdrive.app.monitor.SocHistoryDatabase
                        .getInstance().getLastChargeRate(60);
                if (lastCharge != null && lastCharge.optDouble("rate", 0) > 0) {
                    configJson.put("lastChargeRate", lastCharge.optDouble("rate", 0));
                    configJson.put("lastChargeCurrency", lastCharge.optString("currency", ""));
                    configJson.put("lastChargeTariffLabel", lastCharge.optString("tariffLabel", ""));
                    configJson.put("lastChargeAt", lastCharge.optLong("endTime", 0));
                }
            } catch (Throwable t) {
                logger.debug("lastChargeRate enrichment skipped: " + t.getMessage());
            }
            response.put("config", configJson);
        } catch (Exception e) {
            logger.error("Error building config response", e);
        }
        return response;
    }

    /**
     * POST /api/trips/config — set config.
     * Body: { enabled: bool }
     */
    private JSONObject handlePostConfig(String body) {
        try {
            JSONObject bodyJson = new JSONObject(body != null ? body : "{}");

            // Reject invalid pricing inputs before any settings change. Zero
            // explicitly clears a value; the bounds match TripConfig's setters.
            boolean hasElectricityRate = bodyJson.has("electricityRate");
            double electricityRate = bodyJson.optDouble("electricityRate", Double.NaN);
            if (hasElectricityRate && !(electricityRate >= 0 && electricityRate < 100000)) {
                return errorResponse("electricityRate must be at least 0 and less than 100000", 400);
            }

            boolean hasTankCapacity = bodyJson.has("tankCapacityL");
            double tankCapacity = bodyJson.optDouble("tankCapacityL", Double.NaN);
            if (hasTankCapacity && !(tankCapacity >= 0 && tankCapacity < 200)) {
                return errorResponse("tankCapacityL must be at least 0 and less than 200", 400);
            }
            boolean hasFuelPrice = bodyJson.has("fuelPricePerL");
            double fuelPrice = bodyJson.optDouble("fuelPricePerL", Double.NaN);
            if (hasFuelPrice && !(fuelPrice >= 0 && fuelPrice < 100000)) {
                return errorResponse("fuelPricePerL must be at least 0 and less than 100000", 400);
            }

            // Read every value before the first change, so a bad one changes nothing.
            Boolean enabled = bodyJson.has("enabled") ? bodyJson.getBoolean("enabled") : null;
            String currency = bodyJson.has("currency") ? bodyJson.getString("currency") : null;
            String fuelUnit = bodyJson.has("fuelUnit") ? bodyJson.getString("fuelUnit") : null;
            String unit = bodyJson.has("distanceUnit") ? bodyJson.getString("distanceUnit") : null;

            // Electricity rate and currency
            TripConfig config = manager.getConfig();
            if (config != null) {
                // The Charging page writes this section too: change what is stored, not the cached copy.
                if (!config.reload()) {
                    return errorResponse("Could not read trip settings", 500);
                }
                JSONObject stored = config.toJson();
                if (enabled != null) {
                    config.setEnabled(enabled);
                }
                if (hasElectricityRate) {
                    config.setElectricityRate(electricityRate);
                }
                if (currency != null) {
                    config.setCurrency(currency);
                } else if (config.getCurrency().isEmpty() && (electricityRate > 0 || fuelPrice > 0)) {
                    config.setCurrency("$");   // what the pages show, and price places in, until one is picked
                }
                if (hasTankCapacity) {
                    config.setTankCapacityL(tankCapacity);
                }
                if (hasFuelPrice) {
                    config.setFuelPricePerL(fuelPrice);
                }
                if (fuelUnit != null) {
                    config.setFuelUnit(fuelUnit);
                }
                if (unit != null) {
                    config.setDistanceUnit(unit);
                }
                if (!config.save()) {
                    config.apply(stored);
                    return errorResponse("Could not save trip settings", 500);
                }
                if (unit != null) {
                    // Propagate to BydDataCollector so the conversion factor updates immediately
                    try {
                        com.overdrive.app.byd.BydDataCollector collector =
                                com.overdrive.app.byd.BydDataCollector.getInstance();
                        if (collector != null) {
                            collector.setDistanceUnitOverride("mi".equals(unit) ? "mi" : "km");
                        }
                    } catch (Exception ignored) {}
                }
            }

            // Only once stored: a refused save must not start or stop recording.
            if (enabled != null) {
                manager.onConfigChanged(enabled);
            }

            JSONObject response = new JSONObject();
            response.put("success", true);
            return response;

        } catch (Exception e) {
            logger.error("Error setting config: " + e.getMessage());
            return errorResponse(Messages.get("errors.invalid_request_body_with_detail", String.valueOf(e.getMessage())), 400);
        }
    }

    /**
     * GET /api/trips/storage — get storage settings.
     * Returns: { storageType, limitMb, usedMb, sdCardAvailable, tripsCount }
     */
    private JSONObject handleGetStorage() {
        StorageManager sm = StorageManager.getInstance();
        TripDatabase db = manager.getDatabase();

        JSONObject storage = new JSONObject();
        try {
            storage.put("storageType", sm.getTripsStorageType().name());
            storage.put("storageTypeActive", sm.getActiveTripsStorageType().name());
            storage.put("limitMb", sm.getTripsLimitMb());
            // Per-volume max = the FULL usable volume (total − headroom). No
            // per-category /N division (removed 2026-06) — the slider tops out at
            // the real volume capacity, accurate across card swaps / SD/USB/internal.
            // Both names emitted: `maxLimitMb` matches the recording/surveillance
            // response (internal volume's ceiling); `maxLimitMbInternal` is kept
            // for older clients that consumed the trips-only naming.
            long maxInternal = sm.getEffectiveMaxLimitMb(StorageManager.StorageType.INTERNAL);
            storage.put("maxLimitMb",         maxInternal);
            storage.put("maxLimitMbInternal", maxInternal);
            storage.put("maxLimitMbSdCard",   sm.getEffectiveMaxLimitMb(StorageManager.StorageType.SD_CARD));
            storage.put("maxLimitMbUsb",      sm.getEffectiveMaxLimitMb(StorageManager.StorageType.USB));
            // Effective enforced limit = configured clamped to the active volume's
            // capacity (differs from limitMb only during a fallback to internal).
            storage.put("effectiveLimitMb",   sm.getEffectiveLimitMb("trips"));
            double usedBytes = sm.getTripsSize();
            double usedMb = usedBytes / (1024.0 * 1024.0);
            if (usedMb < 0.1 && usedBytes > 0) {
                // Show in KB for small sizes
                storage.put("usedMb", Math.round(usedBytes / 1024.0 * 10.0) / 10.0);
                storage.put("usedUnit", "KB");
            } else {
                storage.put("usedMb", Math.round(usedMb * 10.0) / 10.0);
                storage.put("usedUnit", "MB");
            }
            storage.put("sdCardAvailable", sm.isSdCardAvailable());
            storage.put("usbAvailable", sm.isUsbAvailable());
            if (sm.isSdCardAvailable()) {
                storage.put("sdCardTotalSpace", sm.getSdCardTotalSpace());
                storage.put("sdCardFreeSpace", sm.getSdCardFreeSpace());
            }
            if (sm.isUsbAvailable()) {
                storage.put("usbTotalSpace", sm.getUsbTotalSpace());
                storage.put("usbFreeSpace", sm.getUsbFreeSpace());
            }
            storage.put("tripsCount", db != null ? db.getTripCount() : 0);
            storage.put("storagePath", sm.getTripsPath());
        } catch (Exception e) {
            logger.error("Error reading storage settings", e);
        }

        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("storage", storage);
        } catch (Exception e) {
            logger.error("Error building storage response", e);
        }
        return response;
    }

    /**
     * POST /api/trips/storage — set storage settings.
     * Body: { storageType?: "INTERNAL"|"SD_CARD", storageLimitMb?: number }
     */
    private JSONObject handlePostStorage(String body) {
        try {
            JSONObject bodyJson = new JSONObject(body != null ? body : "{}");
            StorageManager sm = StorageManager.getInstance();

            // Track per-field rejections so the UI can show "we kept the
            // old value for X" instead of the prior silent-failure pattern
            // where setTripsStorageType returned false (SD/USB not mounted)
            // but the handler returned {success:true} regardless.
            org.json.JSONArray rejected = new org.json.JSONArray();
            String requestedType = null;

            if (bodyJson.has("storageType")) {
                String typeStr = bodyJson.getString("storageType");
                requestedType = typeStr;
                StorageManager.StorageType type;
                if ("SD_CARD".equalsIgnoreCase(typeStr))      type = StorageManager.StorageType.SD_CARD;
                else if ("USB".equalsIgnoreCase(typeStr))     type = StorageManager.StorageType.USB;
                else                                           type = StorageManager.StorageType.INTERNAL;
                boolean accepted = sm.setTripsStorageType(type);
                if (!accepted) {
                    String reason = (type == StorageManager.StorageType.SD_CARD)
                        ? "SD card not available — kept previous storage type"
                        : (type == StorageManager.StorageType.USB)
                            ? "USB drive not available — kept previous storage type"
                            : "could not switch to internal storage";
                    rejected.put(new JSONObject()
                        .put("field", "storageType")
                        .put("value", typeStr)
                        .put("reason", reason));
                    logger.warn("Trips storage type change rejected: " + typeStr + " (" + reason + ")");
                }
            }

            boolean limitChanged = false;
            long appliedLimit = -1;
            if (bodyJson.has("storageLimitMb")) {
                long limitMb = bodyJson.getLong("storageLimitMb");
                sm.setTripsLimitMb(limitMb);
                appliedLimit = sm.getTripsLimitMb();
                limitChanged = true;
                if (appliedLimit != limitMb) {
                    rejected.put(new JSONObject()
                        .put("field", "storageLimitMb")
                        .put("value", limitMb)
                        .put("reason", "clamped to per-volume max " + appliedLimit + "MB"));
                }
            }

            // Mirror the recordings/surveillance handler: enforce the new limit
            // immediately so the user sees usage drop within seconds, instead of
            // waiting for the 30s periodic sweep. Async to keep the HTTP response
            // fast.
            if (limitChanged) {
                final StorageManager smFinal = sm;
                new Thread(() -> {
                    try {
                        smFinal.ensureTripsSpace(0);
                    } catch (Exception ex) {
                        logger.warn("Async trips cleanup after limit change failed: " + ex.getMessage());
                    }
                }, "TripsLimitCleanup").start();
            }

            JSONObject response = new JSONObject();
            response.put("success", true);
            // Echo the live state so the UI can re-sync after a partial-rejection
            // save (the slider may have snapped to a different value, the
            // storage type may have stayed at INTERNAL).
            response.put("appliedType", sm.getTripsStorageType().name());
            response.put("appliedTypeActive", sm.getActiveTripsStorageType().name());
            response.put("appliedLimitMb", sm.getTripsLimitMb());
            if (rejected.length() > 0) {
                response.put("rejected", rejected);
            }
            return response;

        } catch (Exception e) {
            logger.error("Error setting storage: " + e.getMessage());
            return errorResponse(Messages.get("errors.invalid_request_body_with_detail", String.valueOf(e.getMessage())), 400);
        }
    }

    // ==================== ROUTE COMPARISON ENDPOINTS ====================

    /**
     * GET /api/trips/{id}/similar — find trips on the same route.
     * Uses the route index, or falls back to start/end within 0.01°.
     */
    private JSONObject handleGetSimilarTrips(TripDatabase db, long tripId, TripRecord trip) {
        double startLat = trip.startLat, startLon = trip.startLon;
        double endLat = trip.endLat, endLon = trip.endLon;

        if (startLat == 0 && startLon == 0) {
            return errorResponse(Messages.get("errors.trips_no_gps_data"), 400);
        }

        // Fast path: use route_id index if available
        List<TripRecord> candidates;
        boolean usingRouteFastPath = false;
        if (trip.routeId > 0) {
            candidates = db.getTripsByRoute(trip.routeId, 100);
            // If route only has this trip, fall back to full scan
            // (backfill may have split similar trips into different routes)
            if (candidates.size() <= 1) {
                candidates = db.getTrips(365, 500);
            } else {
                usingRouteFastPath = true;
            }
        } else {
            candidates = db.getTrips(365, 500);
        }

        JSONArray similar = new JSONArray();
        double bestEff = Double.MAX_VALUE;
        double worstEff = 0;
        long bestId = -1, worstId = -1;
        double sumEff = 0;
        int sumScore = 0, sumDuration = 0;
        double sumSpeed = 0, sumCost = 0;
        int count = 0;
        int scoredCount = 0;   // trips with a real DNA score (recovered trips have 0)

        for (TripRecord t : candidates) {
            if (t.id == tripId) continue;

            // Apply geofence filter when doing full scan (not using route fast path)
            if (!usingRouteFastPath) {
                double sLat = t.startLat, sLon = t.startLon;
                double eLat = t.endLat, eLon = t.endLon;
                if (Math.abs(sLat - startLat) > 0.01 || Math.abs(sLon - startLon) > 0.01) continue;
                if (Math.abs(eLat - endLat) > 0.01 || Math.abs(eLon - endLon) > 0.01) continue;
            }

            double eff = t.efficiencySocPerKm;
            similar.put(t.toSummaryJson());
            sumEff += eff;
            // Only fold REAL scores into the average. Recovered-from-telemetry
            // trips carry a 0 overall score (no DNA data), which would drag
            // avgScore down — exclude them via a separate scoredCount, matching
            // how getAverageDna and the rollups treat unscored rows.
            int overall = t.getOverallScore();
            if (overall > 0) { sumScore += overall; scoredCount++; }
            sumDuration += t.durationSeconds;
            sumSpeed += t.avgSpeedKmh;
            sumCost += t.tripCost;
            count++;
            if (eff > 0 && eff < bestEff) { bestEff = eff; bestId = t.id; }
            if (eff > worstEff) { worstEff = eff; worstId = t.id; }
        }

        JSONObject response = new JSONObject();
        try {
            response.put("success", true);
            response.put("similar", similar);
            response.put("count", count);
            // Debug info
            response.put("_debug_routeId", trip.routeId);
            response.put("_debug_startLat", startLat);
            response.put("_debug_endLat", endLat);
            response.put("_debug_candidatesScanned", candidates.size());
            if (count > 0) {
                JSONObject stats = new JSONObject();
                stats.put("avgEfficiency", sumEff / count);
                stats.put("avgScore", scoredCount > 0 ? sumScore / scoredCount : 0);
                stats.put("avgDurationSeconds", sumDuration / count);
                stats.put("avgSpeedKmh", sumSpeed / count);
                stats.put("avgCost", sumCost / count);
                stats.put("bestTripId", bestId);
                stats.put("bestEfficiency", bestEff == Double.MAX_VALUE ? 0 : bestEff);
                stats.put("worstTripId", worstId);
                stats.put("worstEfficiency", worstEff);
                response.put("stats", stats);
            }
        } catch (Exception e) {
            logger.error("Error building similar trips response", e);
        }
        return response;
    }

    // ==================== UTILITY METHODS ====================

    /**
     * Enrich a trip record with estimated energy if BMS kWh data wasn't available.
     * Uses the SohEstimator's calibrated nominal capacity (same as VehicleDataMonitor).
     * This ensures old trips without kWh readings still show cost in the UI.
     */
    private void enrichTripEnergy(TripRecord trip) {
        enrichTripEnergy(trip, manager.getConfig());
    }

    /** Display-only backfill for finished rows in both the Trips page and cluster. */
    public static void enrichTripEnergy(TripRecord trip, TripConfig config) {
        boolean costNeedsRecompute = false;
        fillMissingRate(trip, config);

        // Electric leg back-fill: estimate energy from SoC delta when BMS
        // kWh wasn't available at the time. Only persists to in-memory record
        // so the API response shows a useful value; DB stays untouched.
        // Mirrors the finalize-time cascade in TripAnalyticsManager: when the
        // vehicle's own consumption counter measured this trip and reported zero,
        // that is an answer, not a gap — estimating from SoC here would resurrect
        // the phantom electric cost the pipeline deliberately declined to book
        // (e.g. a PHEV leg driven on the engine, where a 1% HV dip is parasitic
        // draw, not propulsion). Only an unmistakable SoC drop overrides it, using
        // the same threshold as the pipeline so the card can never contradict what
        // was stored.
        boolean meteredZero = trip.hasMeteredEnergy()
                && (trip.socStart - trip.socEnd) <= TripAnalyticsManager.SOC_OVERRIDE_MIN_DROP_PCT;
        if (trip.getEnergyUsedKwh() <= 0 && !meteredZero
                && trip.socStart > 0 && trip.socEnd > 0 && trip.socStart > trip.socEnd) {
            try {
                com.overdrive.app.abrp.SohEstimator soh =
                    com.overdrive.app.monitor.SocHistoryDatabase.getInstance().getSohEstimator();
                if (soh != null && soh.getNominalCapacityKwh() > 0) {
                    double nominal = soh.getNominalCapacityKwh();
                    // Displayed (capped, anchored) SOH — same frame as the UI.
                    double sohPercent = soh.hasDisplaySoh() ? soh.getDisplaySoh() : 100.0;
                    double usableKwh = nominal * (sohPercent / 100.0);
                    double socDelta = trip.socStart - trip.socEnd;
                    double estimatedEnergy = (socDelta / 100.0) * usableKwh;

                    trip.kwhStart = (trip.socStart / 100.0) * usableKwh;
                    trip.kwhEnd = (trip.socEnd / 100.0) * usableKwh;
                    if (trip.distanceKm > 0) {
                        trip.energyPerKm = estimatedEnergy / trip.distanceKm;
                    }
                    if (config != null && config.getElectricityRate() > 0 && trip.electricityRate > 0) {
                        if (trip.currency == null || trip.currency.isEmpty()) {
                            trip.currency = config.getCurrency();
                        }
                        trip.electricCost = estimatedEnergy * trip.electricityRate;
                        costNeedsRecompute = true;
                    }
                }
            } catch (Exception e) {
                // SohEstimator not available — leave as-is
            }
        } else if (trip.electricCost <= 0 && trip.electricityRate > 0) {
            // Trip has BMS kWh but no electricCost field stored (pre-PHEV-build
            // trip). Fill from existing energy + rate.
            trip.electricCost = trip.getEnergyUsedKwh() * trip.electricityRate;
            costNeedsRecompute = true;
        }

        // Fuel leg back-fill for PHEV trips. Recomputes when the user has set
        // tankCapacityL/fuelPricePerL after the trip was logged (or changed
        // them since). Only the in-memory copy is updated; persisted trip
        // record reflects what the values were at trip end.
        //
        // Invariant: trip.fuelCost is never mutated to zero by this method.
        // The DB load path preserves any previously-stored fuelCost via
        // readTripFromResultSet, and the `trip.fuelCost <= 0` guard below
        // means we only fill from current config when the field is empty.
        if (trip.isPhev && config != null) {
            // Resolve litres the same way computeSummary does: metered HAL
            // accumulator delta first (independent of tank size), then the
            // legacy fuelPct×tank estimate. A reset/rollover (end < start)
            // falls through to the estimate.
            double litres = TripPricing.litresUsed(trip, config.getTankCapacityL());

            if (litres > 0) {
                double pricePerL = config.getFuelPricePerL();
                if (trip.litresUsed <= 0) trip.litresUsed = litres;
                if (pricePerL > 0 && trip.fuelCost <= 0) {
                    // Preserve the at-trip-end snapshot if one was stored,
                    // only fill from current config when missing.
                    if (trip.fuelPricePerL <= 0) trip.fuelPricePerL = pricePerL;
                    trip.fuelCost = litres * trip.fuelPricePerL;
                    costNeedsRecompute = true;
                }
            }
        }

        if (costNeedsRecompute) {
            // Preserve a non-zero pre-PHEV stored tripCost when the new
            // electric+fuel sum is itself zero (e.g. config was wiped) —
            // otherwise the recompute would silently zero out a previously
            // valid display value on legacy rows.
            double recomputed = trip.electricCost + trip.fuelCost;
            if (recomputed > 0 || trip.tripCost <= 0) {
                trip.tripCost = recomputed;
            }
        }
    }

    /**
     * A trip recorded before an electricity rate was set is priced at today's rate, in today's currency. A stored
     * rate or electricity cost stays, and so does a petrol cost in another currency: one trip has one currency.
     */
    private static void fillMissingRate(TripRecord trip, TripConfig config) {
        if (config == null || config.getElectricityRate() <= 0 || trip.electricityRate > 0) return;
        if (trip.electricCost > 0 || trip.tripCost - trip.fuelCost > 0.005) return;
        boolean ownCurrency = trip.currency != null && !trip.currency.isEmpty();
        if (trip.fuelCost > 0 && ownCurrency && !trip.currency.equals(config.getCurrency())) return;
        trip.electricityRate = config.getElectricityRate();
        trip.currency = config.getCurrency();
    }

    // ==================== LIVE TRIP ====================

    /** GET /api/trips/current: the trip under way with its cost so far, or active false when there is none. */
    private JSONObject handleGetCurrentTrip() throws Exception {
        TripRecord trip = null;
        try {
            trip = manager.getPricedLiveTripSnapshot();
        } catch (Exception e) {
            logger.debug("Live trip unavailable: " + e.getMessage());
        }
        boolean parked = false;
        try {
            parked = trip != null && manager.isLiveTripParked();
        } catch (Exception e) {
            logger.debug("Live trip park state unavailable: " + e.getMessage());
        }
        return currentTripJson(trip, parked);
    }

    /** The live trip card's figures for a trip that is being driven. */
    static JSONObject currentTripJson(TripRecord trip) throws Exception {
        return currentTripJson(trip, false);
    }

    /**
     * The live trip card's figures: distance, time, energy, fuel and cost so far. {@code parked}
     * is true while the car is stopped in P and the trip is waiting out the park debounce.
     */
    static JSONObject currentTripJson(TripRecord trip, boolean parked) throws Exception {
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("active", trip != null);
        if (trip == null) return response;
        double kwh = trip.getResolvedEnergyKwh();
        JSONObject live = new JSONObject();
        live.put("startTime", trip.startTime);
        live.put("parked", parked);
        live.put("durationSeconds", trip.durationSeconds);
        live.put("distanceKm", roundTo(trip.distanceKm, 2));
        live.put("energyKwh", roundTo(kwh, 2));
        live.put("whPerKm", trip.energyPerKm > 0 ? Math.round(trip.energyPerKm * 1000.0) : 0);
        live.put("litres", roundTo(trip.litresUsed, 2));
        live.put("electricCost", roundTo(trip.electricCost, 2));
        live.put("fuelCost", roundTo(trip.fuelCost, 2));
        live.put("cost", roundTo(trip.tripCost, 2));
        // below 100 m one counter step swings the rate wildly
        live.put("costPerKm", trip.distanceKm >= 0.1 ? roundTo(trip.tripCost / trip.distanceKm, 3) : 0);
        live.put("currency", trip.currency != null ? trip.currency : "");
        live.put("electricityRate", roundTo(trip.electricityRate, 4));
        live.put("fuelPricePerL", roundTo(trip.fuelPricePerL, 3));
        live.put("isPhev", trip.isPhev);
        live.put("engineRan", trip.engineRan());   // left out when unknown
        live.put("socStart", roundTo(trip.socStart, 1));
        live.put("socNow", roundTo(trip.socEnd, 1));
        response.put("trip", live);
        return response;
    }

    /** Round a figure for the response; anything negative or not finite reads as 0. */
    private static double roundTo(double value, int places) {
        if (!Double.isFinite(value) || value <= 0) return 0;
        double scale = Math.pow(10, places);
        return Math.round(value * scale) / scale;
    }

    // ==================== FUEL FILLS ====================

    /**
     * GET /api/trips/fuel-fills?limit=20: the fills, newest first, with the price per litre
     * a trip starting now is costed at.
     */
    private JSONObject handleGetFuelFills(Map<String, String> params) throws Exception {
        TripDatabase db = manager.getDatabase();
        if (db == null) return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        int limit = Math.min(FUEL_FILLS_MAX_LIMIT, Math.max(1, getIntParam(params, "limit", FUEL_FILLS_DEFAULT_LIMIT)));
        JSONArray fills = new JSONArray();
        for (FuelFill f : db.getFuelFills(limit)) fills.put(f.toJson());
        TripConfig config = manager.getConfig();
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("fills", fills);
        response.put("currency", config != null ? config.getCurrency() : "");
        response.put("fuelUnit", config != null ? config.getFuelUnit() : "L");
        response.put("configuredPricePerL", config != null ? config.getFuelPricePerL() : 0);
        double now = config != null
                ? TripPricing.fuelPricePerL(config, db.getFuelFillAt(System.currentTimeMillis())) : 0;
        response.put("currentPricePerL", Math.round(now * 1000.0) / 1000.0);
        return response;
    }

    /**
     * POST /api/trips/fuel-fills {litres, totalCost, filledAt?, odometerKm?, fullTank?}: log fuel
     * bought. Finished hybrid trips from then to the next fill are priced at what it paid.
     */
    private JSONObject handleAddFuelFill(String body) throws Exception {
        TripDatabase db = manager.getDatabase();
        if (db == null) return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        JSONObject json;
        try {
            json = new JSONObject(body != null ? body : "{}");
        } catch (Exception e) {
            return errorResponse("Body must be a JSON object", 400);
        }
        TripConfig config = manager.getConfig();
        FuelFill fill = new FuelFill();
        String error = FuelFill.parse(json, System.currentTimeMillis(),
                config != null ? config.getCurrency() : "", fill);
        if (error != null) return errorResponse(error, 400);
        FuelFill saved = db.addFuelFill(fill);
        if (saved == null) return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("fill", saved.toJson());
        return response;
    }

    /** DELETE /api/trips/fuel-fills/{id}: the trips it priced go back to the fill before it or the configured price. */
    private JSONObject handleDeleteFuelFill(long id) throws Exception {
        TripDatabase db = manager.getDatabase();
        if (db == null) return errorResponse(Messages.get("errors.trips_database_unavailable"), 500);
        TripConfig config = manager.getConfig();
        FuelFill deleted = db.deleteFuelFill(id, config != null ? config.getFuelPricePerL() : 0,
                config != null ? config.getCurrency() : "");
        if (deleted == null) return errorResponse(Messages.get("errors.trips_fuel_fill_not_found"), 404);
        JSONObject response = new JSONObject();
        response.put("success", true);
        response.put("deleted", deleted.id);
        return response;
    }

    private JSONObject errorResponse(String message, int status) {
        return AnalyticsResponses.error(message, status, logger::error);
    }
}
