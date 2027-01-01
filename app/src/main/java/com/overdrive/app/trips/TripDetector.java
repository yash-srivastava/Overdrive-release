package com.overdrive.app.trips;

import com.overdrive.app.diagnostics.VehicleTrace;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.BatterySocData;
import com.overdrive.app.monitor.GearMonitor;
import com.overdrive.app.monitor.GpsMonitor;
import com.overdrive.app.monitor.VehicleDataMonitor;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Detects trip boundaries using a gear-based state machine.
 *
 * State machine: IDLE → ACTIVE → PARK_PENDING → IDLE
 *
 * Transitions:
 * - IDLE + gear ∈ {D, R, S, M, N} → create TripRecord, notify listener → ACTIVE
 * - ACTIVE + gear == P + speed == 0 → start 120s debounce timer → PARK_PENDING
 * - PARK_PENDING + gear ∈ {D, R, S, M, N} (within 120s) → cancel timer → ACTIVE
 * - PARK_PENDING + 120s elapsed → finalize trip, notify listener → IDLE
 *
 * Called from CameraDaemon.onGearChanged() when gear transitions occur.
 */
public class TripDetector {

    private static final DaemonLogger logger = DaemonLogger.getInstance("TripDetector");

    // Constants
    static final long PARK_DEBOUNCE_MS = 120_000;    // 2 minutes
    /** Max age of a GPS fix for its speed to veto the park transition. Beyond
     *  this, gear P wins — a cached/disk-restored speed must not wedge the
     *  detector in ACTIVE. 10s is generous vs the ~1s fix cadence. */
    static final long GPS_SPEED_MAX_AGE_MS = 10_000;
    static final long MIN_TRIP_DURATION_MS = 60_000;  // 1 minute
    static final double MIN_TRIP_DISTANCE_KM = 0.2;   // 200 meters
    // A move the car's own sensors saw is a trip from 10 s and 20 m, such as a car moved in a
    // garage or at a dealership (#2898). GPS alone keeps the floors above: parked jitter
    // adds about 0.18 km a minute.
    static final long MIN_SENSED_TRIP_DURATION_MS = 10_000;
    static final double MIN_SENSED_TRIP_DISTANCE_KM = 0.02;

    // State machine
    enum State { IDLE, ACTIVE, PARK_PENDING }

    private volatile State state = State.IDLE;
    private volatile TripRecord activeTrip;
    private TripListener listener;

    // Odometer reading and its register step at trip start, -1 if unavailable
    private double startOdometerKm = -1;
    private double startOdometerStepKm = -1;

    // Time when gear first went to P (for accurate end time, excluding debounce)
    private volatile long parkStartTime = 0;
    // Battery as the car stopped in P (0 = no reading): one plugged in during the debounce gains charge.
    private volatile double parkSoc, parkKwh;

    // Debounce timer
    private final ScheduledExecutorService scheduler;
    private volatile ScheduledFuture<?> parkDebounceTask;
    // PHEV-only: integrates seconds where engineSpeedRpm > 600 across the
    // active trip. Used by the cost-breakdown UI to label the trip's HEV
    // mode share. Idle on BEVs (sampler is started only when isPhev=true).
    private volatile ScheduledFuture<?> iceSamplerTask;
    private static final int ICE_RPM_THRESHOLD = 600;
    // DI5 only: the car's own trip counters over the active trip (null when not followed).
    private volatile DiLink5TripCounters diLink5Counters;
    private volatile ScheduledFuture<?> diLink5CounterTask;
    private static final long DILINK5_COUNTER_SAMPLE_S = 5;

    public TripDetector() {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "TripDetector-Debounce");
            t.setDaemon(true);
            return t;
        });
        logger.info("TripDetector created");
        checkForOrphanedTrips();
    }

    // ==================== LISTENER ====================

    /**
     * Listener interface for trip lifecycle events.
     */
    public interface TripListener {
        void onTripStarted(TripRecord trip);
        void onTripEnded(TripRecord trip);
        void onTripDiscarded(TripRecord trip, String reason);
        /** Called before finalization to get the GPS distance from the recorder. */
        default double getRecordedDistanceKm() { return 0; }
        /** Distance (km) added by the car's own speed; GPS speed does not count. */
        default double getVehicleDistanceKm() { return 0; }
    }

    /**
     * Set the callback listener for trip events.
     */
    public void setListener(TripListener listener) {
        this.listener = listener;
    }

    // ==================== GEAR MONITOR REGISTRATION ====================

    /**
     * Register with GearMonitor for gear change callbacks.
     * Currently a no-op — CameraDaemon forwards gear changes directly via onGearChanged().
     */
    public void registerWithGearMonitor() {
        logger.info("registerWithGearMonitor (no-op: CameraDaemon forwards gear changes)");
    }

    /**
     * Unregister from GearMonitor.
     * Currently a no-op — CameraDaemon forwards gear changes directly.
     */
    public void unregisterFromGearMonitor() {
        logger.info("unregisterFromGearMonitor (no-op)");
    }

    // ==================== GEAR CHANGE HANDLER ====================

    /**
     * Called from CameraDaemon when gear changes.
     * This is the main entry point for the state machine.
     *
     * @param newGear The new gear position (1=P, 2=R, 3=N, 4=D, 5=M, 6=S)
     */
    public synchronized void onGearChanged(int newGear) {
        logger.info("onGearChanged: gear=" + GearMonitor.gearToString(newGear) + " state=" + state);

        switch (state) {
            case IDLE:
                handleIdleGearChange(newGear);
                break;
            case ACTIVE:
                handleActiveGearChange(newGear);
                break;
            case PARK_PENDING:
                handleParkPendingGearChange(newGear);
                break;
        }
    }

    /**
     * IDLE state: waiting for a driving gear to start a trip.
     */
    private void handleIdleGearChange(int newGear) {
        if (isDrivingGear(newGear)) {
            startTrip();
        }
    }

    /**
     * ACTIVE state: trip in progress, watching for Park gear.
     */
    private void handleActiveGearChange(int newGear) {
        if (newGear == GearMonitor.GEAR_P) {
            // Check speed — only start debounce if speed is 0.
            //
            // STALENESS GUARD: GpsMonitor.getSpeed() is a cached field that is also
            // restored from disk at startup, so it can report a non-zero speed from
            // a fix minutes or hours old (e.g. GPS lost in a garage, or the value
            // reloaded after a restart). Gear P is a far more reliable "the car
            // stopped" signal than a stale speed sample. Without this guard the
            // detector never leaves ACTIVE, the trip only closes on ACC-off, and its
            // recorded duration is inflated by the whole parked interval.
            float speed = GpsMonitor.getInstance().getSpeed();
            long fixAgeMs = System.currentTimeMillis() - GpsMonitor.getInstance().getLastUpdate();
            boolean speedTrustworthy = fixAgeMs >= 0 && fixAgeMs <= GPS_SPEED_MAX_AGE_MS;
            if (speed <= 0.5f || !speedTrustworthy) {
                // Start park debounce timer
                logger.info("Gear P + speed=" + speed + "m/s"
                    + (speedTrustworthy ? " (stopped)" : " IGNORED (fix " + fixAgeMs + "ms old)")
                    + " → starting " + (PARK_DEBOUNCE_MS / 1000) + "s debounce");
                state = State.PARK_PENDING;
                VehicleTrace.trip(activeTrip, speedTrustworthy ? 1 : 2);
                // No ICE integration is needed while parked; avoid a 1 Hz task
                // waking the daemon for the full debounce window.
                stopIceSampler();
                parkStartTime = System.currentTimeMillis();
                parkSoc = readSoc();
                parkKwh = readRemainKwh();
                startParkDebounceTimer();
            } else {
                VehicleTrace.trip(activeTrip, 3);
                logger.info("Gear P but speed=" + speed + " m/s → staying ACTIVE (moving)");
            }
        }
        // Other gear changes while active are normal driving (D→R, D→N, etc.)
    }

    /**
     * PARK_PENDING state: debounce timer running, watching for driving gear to cancel.
     */
    private void handleParkPendingGearChange(int newGear) {
        if (isDrivingGear(newGear)) {
            // Driver resumed — cancel debounce, back to ACTIVE
            logger.info("Gear resumed to " + GearMonitor.gearToString(newGear) + " → cancelling debounce, back to ACTIVE");
            cancelParkDebounceTimer();
            parkStartTime = 0;
            parkSoc = parkKwh = 0;
            state = State.ACTIVE;
            VehicleTrace.trip(activeTrip, 4);
            if (activeTrip != null && activeTrip.isPhev) {
                startIceSampler();
            }
        }
    }

    // ==================== TRIP LIFECYCLE ====================

    /**
     * Start a new trip. Creates a TripRecord and notifies the listener.
     */
    private void startTrip() {
        long now = System.currentTimeMillis();
        activeTrip = new TripRecord();
        VehicleTrace.trip(activeTrip, 0);
        activeTrip.startTime = now;

        // Read start SoC
        try {
            BatterySocData socData = VehicleDataMonitor.getInstance().getBatterySoc();
            if (socData != null) {
                activeTrip.socStart = socData.socPercent;
            }
        } catch (Exception e) {
            logger.error("Failed to read start SoC: " + e.getMessage());
        }

        // Read start kWh (remaining energy from BMS)
        try {
            double kwhRemaining = VehicleDataMonitor.getInstance().getBatteryRemainPowerKwh();
            if (kwhRemaining > 0) {
                activeTrip.kwhStart = kwhRemaining;
            }
        } catch (Exception e) {
            logger.error("Failed to read start kWh: " + e.getMessage());
        }

        // Cumulative HAL electricity counter (kWh). The end delta is the metered
        // energy drawn — the only electric source fine enough to measure a short
        // trip, since remaining-kWh is derived from an integer SoC. Captured for
        // BEV and PHEV alike (unlike the fuel counter, which is PHEV-only).
        //
        // Require strictly > 0: a lifetime counter on any car that has ever
        // driven is positive, so an exact 0 means this trim doesn't populate it.
        // Leaving the -1 sentinel makes the energy cascade fall back to the
        // remaining-kWh delta rather than booking a false 0 kWh.
        try {
            double elecConStart = VehicleDataMonitor.getInstance().getTotalElecCon();
            if (!Double.isNaN(elecConStart) && elecConStart > 0) {
                activeTrip.elecConStart = elecConStart;
            }
        } catch (Exception e) {
            logger.warn("Failed to read start elec accumulator: " + e.getMessage());
        }

        // PHEV-only: snapshot drivetrain + tank level. computeIsPhev caches
        // its verdict for 60s so this is one reflection call worst-case.
        // BEVs leave fuelPctStart at -1 (sentinel for "no fuel data") and
        // isPhev=false — downstream cost math treats this as electric-only,
        // identical to the pre-PHEV behaviour.
        try {
            VehicleDataMonitor vdm = VehicleDataMonitor.getInstance();
            if (vdm.isPhev()) {
                activeTrip.isPhev = true;
                com.overdrive.app.monitor.DrivingRangeData dr = vdm.getDrivingRange();
                if (dr != null && dr.hasFuelPercent()) {
                    activeTrip.fuelPctStart = dr.fuelPercent;
                }
                // Cumulative HAL fuel counter (litres). Captured independently
                // of the range/pct snapshot so a missing elec-range can't drop
                // it. The end delta is the metered litres burned this trip.
                //
                // Require strictly > 0: a lifetime fuel counter on any PHEV
                // that has ever run its engine is positive, so an exact 0 means
                // the trim doesn't populate this accumulator. Leaving it at the
                // -1 sentinel makes the analytics cascade fall back to the
                // fuelPct×tank estimate rather than silently reporting 0 L.
                double fuelConStart = vdm.getTotalFuelCon();
                if (!Double.isNaN(fuelConStart) && fuelConStart > 0) {
                    activeTrip.fuelConStart = fuelConStart;
                }
                startIceSampler();
            }
        } catch (Exception e) {
            logger.warn("Failed to read PHEV start state: " + e.getMessage());
        }

        // Read start GPS
        try {
            GpsMonitor gps = GpsMonitor.getInstance();
            if (gps.hasLocation()) {
                activeTrip.startLat = gps.getLatitude();
                activeTrip.startLon = gps.getLongitude();
            }
        } catch (Exception e) {
            logger.error("Failed to read start GPS: " + e.getMessage());
        }

        // Odometer: store 0 for now, compute distance from GPS later if needed
        activeTrip.distanceKm = 0;

        // Read start odometer
        try {
            OdometerReader.Reading startReading = OdometerReader.getInstance().readOdometer();
            startOdometerKm = startReading != null ? startReading.km : -1;
            startOdometerStepKm = startReading != null ? startReading.stepKm : -1;
            if (startOdometerKm > 0) {
                // Persist the absolute reading for display (distanceKm is the
                // delta; this is the odometer value shown on the trip card).
                activeTrip.odometerStartKm = startOdometerKm;
                logger.info("Start odometer: " + startOdometerKm + " km");
            }
        } catch (Exception e) {
            logger.warn("Failed to read start odometer: " + e.getMessage());
            startOdometerKm = -1;
            startOdometerStepKm = -1;
        }

        // Read external temperature. NORMALIZED TELEMETRY FIRST: the collector
        // snapshot (BydVehicleData.outsideTempC) is populated by the
        // per-generation source selection (DI5 AC/instrument selector, legacy
        // instrument feature IDs, cloud fallback) and is process-correct on
        // DI5, where daemon-side SDK device access is unavailable. The legacy
        // direct read stays as a fallback ONLY when the snapshot has no
        // reading, so pre-DI5 behavior is unchanged. Default stays 0.
        activeTrip.extTempC = 0;
        boolean extTempFromSnapshot = false;
        try {
            com.overdrive.app.byd.BydDataCollector collector =
                    com.overdrive.app.byd.BydDataCollector.getInstance();
            if (collector.isInitialized()) {
                com.overdrive.app.byd.BydVehicleData data = collector.getData();
                if (data != null && !Double.isNaN(data.outsideTempC)) {
                    int rawTemp = (int) Math.round(data.outsideTempC);
                    if (rawTemp >= -50 && rawTemp <= 60) {
                        activeTrip.extTempC = rawTemp;
                        extTempFromSnapshot = true;
                    }
                }
            }
        } catch (Throwable t) {
            // Snapshot unavailable — fall through to the legacy read.
        }
        if (!extTempFromSnapshot) {
            try {
                Class<?> instrumentClass = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice");
                java.lang.reflect.Method getInst = instrumentClass.getMethod("getInstance", android.content.Context.class);
                Object instrumentDevice = getInst.invoke(null, (android.content.Context) null);
                if (instrumentDevice != null) {
                    java.lang.reflect.Method getTemp = instrumentClass.getMethod("getOutCarTemperature");
                    int rawTemp = (Integer) getTemp.invoke(instrumentDevice);
                    if (rawTemp >= -50 && rawTemp <= 60) {
                        activeTrip.extTempC = rawTemp;
                    }
                }
            } catch (Throwable t) {
                // Temperature unavailable — leave as 0
            }
        }

        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) startDiLink5Counters();

        state = State.ACTIVE;
        logger.info("Trip started at " + now + " (SoC=" + activeTrip.socStart
                + "%, GPS=" + activeTrip.startLat + "," + activeTrip.startLon + ")");

        if (listener != null) {
            try {
                listener.onTripStarted(activeTrip);
            } catch (Exception e) {
                logger.error("Listener.onTripStarted failed: " + e.getMessage());
            }
        }
    }

    /**
     * Finalize the active trip. Called when debounce timer expires or on shutdown.
     * Populates end fields, checks minimum thresholds, and notifies listener.
     */
    public synchronized void finalizeActiveTrip() {
        if (activeTrip == null || state == State.IDLE) {
            logger.info("finalizeActiveTrip: no active trip");
            return;
        }

        cancelParkDebounceTimer();
        stopIceSampler();

        long now = System.currentTimeMillis();
        // Use the time when gear first went to P as the actual trip end time
        // (not the current time, which includes the 120s debounce wait)
        activeTrip.endTime = (parkStartTime > 0) ? parkStartTime : now;
        activeTrip.durationSeconds = (int) ((activeTrip.endTime - activeTrip.startTime) / 1000);

        // End SoC and remaining kWh: as the car stopped in P, else as they read now.
        double socEnd = parkSoc > 0 ? parkSoc : readSoc();
        if (socEnd > 0) activeTrip.socEnd = socEnd;
        double kwhEnd = parkKwh > 0 ? parkKwh : readRemainKwh();
        if (kwhEnd > 0) activeTrip.kwhEnd = kwhEnd;

        // End of the cumulative electricity counter. Strictly > 0 for the same
        // reason as the start read; the analytics cascade additionally requires
        // end >= start so a firmware counter reset falls through to the coarser
        // tiers instead of yielding a negative energy figure.
        try {
            double elecConEnd = VehicleDataMonitor.getInstance().getTotalElecCon();
            if (!Double.isNaN(elecConEnd) && elecConEnd > 0) {
                activeTrip.elecConEnd = elecConEnd;
            }
        } catch (Exception e) {
            logger.warn("Failed to read end elec accumulator: " + e.getMessage());
        }

        // PHEV end-of-trip fuel snapshot. We re-check isPhev here so that a
        // vehicle reclassified mid-trip (e.g. computeIsPhev cache TTL flipped
        // the verdict) still records a consistent end value.
        //
        // Sticky once: we DO NOT flip isPhev back to false at end. Reason —
        // if the sampler ran during the trip and accumulated iceSeconds, or
        // if fuelPctStart was captured at start, those readings are real
        // PHEV-side data and the trip should remain classified as PHEV. The
        // cost-math path is gated on fuelPctStart/End >= 0, so a missing
        // end reading correctly suppresses the fuel leg without mis-labeling
        // the trip.
        try {
            VehicleDataMonitor vdm = VehicleDataMonitor.getInstance();
            boolean isPhevNow = vdm.isPhev();
            if (isPhevNow || activeTrip.isPhev) {
                activeTrip.isPhev = true;
                com.overdrive.app.monitor.DrivingRangeData dr = vdm.getDrivingRange();
                if (dr != null && dr.hasFuelPercent()) {
                    activeTrip.fuelPctEnd = dr.fuelPercent;
                }
                // Strictly > 0: see startTrip — an exact 0 means the trim
                // doesn't populate the accumulator, so leave the -1 sentinel
                // and let the analytics cascade use the pct×tank fallback.
                double fuelConEnd = vdm.getTotalFuelCon();
                if (!Double.isNaN(fuelConEnd) && fuelConEnd > 0) {
                    activeTrip.fuelConEnd = fuelConEnd;
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to read PHEV end state: " + e.getMessage());
        }

        // Read end GPS
        try {
            GpsMonitor gps = GpsMonitor.getInstance();
            if (gps.hasLocation()) {
                activeTrip.endLat = gps.getLatitude();
                activeTrip.endLon = gps.getLongitude();
            }
        } catch (Exception e) {
            logger.error("Failed to read end GPS: " + e.getMessage());
        }

        // Compute distance: prefer odometer delta (exact), fallback to GPS haversine
        double endOdometerKm = -1;
        double endOdometerStepKm = -1;
        try {
            OdometerReader.Reading endReading = OdometerReader.getInstance().readOdometer();
            if (endReading != null) {
                endOdometerKm = endReading.km;
                endOdometerStepKm = endReading.stepKm;
            }
            if (endOdometerKm > 0) {
                // Persist the absolute end reading for display (paired with the
                // start snapshot; the card shows start→end, distanceKm the delta).
                activeTrip.odometerEndKm = endOdometerKm;
            }
        } catch (Exception e) {
            logger.warn("Failed to read end odometer: " + e.getMessage());
        }

        // Whether the start/end pair is self-consistent enough to display.
        boolean odometerPairTrusted = false;
        if (odometerPairTrusted(startOdometerKm, startOdometerStepKm, endOdometerKm,
                endOdometerStepKm)) {
            double odoDelta = endOdometerKm - startOdometerKm;
            // Sanity-gate the delta against what the elapsed time physically allows
            // (200 km/h ceiling, +1 km of slack so rounding never rejects a short
            // trip) before booking it as the exact hardware distance. Failing it
            // falls through to the GPS paths below.
            //
            // Register and scale consistency across the two edges is guaranteed at the
            // source — OdometerReader decides ONCE which register it trusts and never
            // mixes them — so what remains to catch here is a wrong UNIT factor,
            // which is self-consistent and therefore invisible to any internal check.
            double maxPlausibleKm = 1.0 + (200.0 * activeTrip.durationSeconds / 3600.0);

            // NOT cross-checked against the recorder's distance. Speed and distance
            // now have independent hardware factors, but the recorder may fall back
            // to GPS haversine when wheel speed is stale; parked GPS jitter can then
            // make it a worse witness than the odometer. Keep the physical plausibility
            // gate here and resolve unit interpretation at the data-source boundary.
            if (odoDelta > maxPlausibleKm) {
                logger.warn("Odometer delta implausible (" + String.format("%.2f", odoDelta)
                        + " km in " + activeTrip.durationSeconds + "s, max "
                        + String.format("%.2f", maxPlausibleKm) + ") — ignoring, falling back to GPS");
            } else {
                activeTrip.distanceKm = odoDelta;
                odometerPairTrusted = true;
                logger.info("Distance from odometer: " + String.format("%.2f", activeTrip.distanceKm) + " km");
            }
        }

        // The absolute start/end readings are shown on the trip card. Publish them
        // only when the delta between them was actually trusted above: otherwise the
        // card would display a pair whose own difference contradicts the distance
        // shown beside it (and, if the two reads disagreed, an odometer that appears
        // to run backwards). Suppressed means the tiles hide, which reads as
        // "unavailable" rather than as confidently wrong numbers.
        if (!odometerPairTrusted) {
            activeTrip.odometerStartKm = 0;
            activeTrip.odometerEndKm = 0;
        }

        // Fallback: GPS haversine distance from recorder
        if (activeTrip.distanceKm <= 0 && listener != null) {
            try {
                double recordedDist = listener.getRecordedDistanceKm();
                if (recordedDist > 0) {
                    activeTrip.distanceKm = recordedDist;
                    logger.info("Distance from GPS (fallback): " + String.format("%.2f", recordedDist) + " km");
                }
            } catch (Exception e) {
                logger.warn("Failed to get GPS distance: " + e.getMessage());
            }
        }

        // Last resort: straight-line haversine from start to end GPS coordinates
        // This underestimates actual distance but prevents valid trips from being
        // discarded when both odometer and recorder distance are unavailable
        if (activeTrip.distanceKm <= 0
                && activeTrip.startLat != 0 && activeTrip.startLon != 0
                && activeTrip.endLat != 0 && activeTrip.endLon != 0) {
            double straightLine = haversineKm(
                    activeTrip.startLat, activeTrip.startLon,
                    activeTrip.endLat, activeTrip.endLon);
            if (straightLine > 0) {
                // Apply 1.3x multiplier to approximate road distance from straight-line
                activeTrip.distanceKm = straightLine * 1.3;
                logger.info("Distance from straight-line GPS (last resort): "
                        + String.format("%.2f", activeTrip.distanceKm) + " km"
                        + " (straight=" + String.format("%.2f", straightLine) + " km)");
            }
        }

        // DI5: the car's own trip counters, when they followed the whole trip, replace our figures.
        applyDiLink5Counters();

        // The car's own speed added up to at least 20 m: that is the short-move rule,
        // shared with recovery. GPS distance and odometer rounding do not count.
        double vehicleKm = 0;
        if (listener != null) {
            try {
                vehicleKm = listener.getVehicleDistanceKm();
            } catch (Exception e) {
                logger.warn("Failed to read vehicle speed evidence: " + e.getMessage());
            }
        }
        boolean carSawMove = vehicleKm >= MIN_SENSED_TRIP_DISTANCE_KM;

        // Compute efficiency if we have distance and the trip clears the old floors.
        if (activeTrip.distanceKm > 0
                && isLongEnough(activeTrip.durationSeconds * 1000L, activeTrip.distanceKm,
                        false)) {
            // Prefer kWh-based efficiency (direct BMS measurement)
            double energyUsed = activeTrip.getEnergyUsedKwh();
            if (energyUsed > 0) {
                activeTrip.energyPerKm = energyUsed / activeTrip.distanceKm;
            }
            // Also compute SoC-based efficiency (legacy / fallback)
            if (activeTrip.socStart > activeTrip.socEnd) {
                double socDelta = activeTrip.socStart - activeTrip.socEnd;
                activeTrip.efficiencySocPerKm = socDelta / activeTrip.distanceKm;
            }
            // If kWh not available, derive energyPerKm from SoC (backward compat)
            if (activeTrip.energyPerKm <= 0 && activeTrip.efficiencySocPerKm > 0) {
                // Use SoC-based estimate: (socDelta/100) * nominalCapacity / distance
                // This is less accurate but works when kWh readings aren't available
                logger.debug("kWh not available, using SoC-based energyPerKm estimate");
            }
        }

        logger.info("Trip finalized: duration=" + activeTrip.durationSeconds + "s, distance="
                + activeTrip.distanceKm + "km, SoC=" + activeTrip.socStart + "→" + activeTrip.socEnd + "%"
                + ", kWh=" + String.format("%.2f", activeTrip.kwhStart) + "→" + String.format("%.2f", activeTrip.kwhEnd)
                + ", elecCon=" + String.format("%.3f", activeTrip.elecConStart) + "→" + String.format("%.3f", activeTrip.elecConEnd)
                + " (used=" + String.format("%.3f", activeTrip.getEnergyUsedKwh()) + " kWh"
                + (activeTrip.hasMeteredEnergy() ? ", metered" : ", derived") + ")"
                + ", sensed move=" + carSawMove);

        // Check minimum thresholds
        long durationMs = activeTrip.endTime - activeTrip.startTime;
        long minDurationMs = minTripDurationMs(carSawMove);
        if (durationMs < minDurationMs) {
            VehicleTrace.trip(activeTrip, 5);
            String reason = "Duration " + (durationMs / 1000) + "s < minimum " + (minDurationMs / 1000) + "s";
            logger.info("Trip discarded: " + reason);
            discardTrip(reason);
            return;
        }

        double minDistanceKm = minTripDistanceKm(carSawMove);
        if (activeTrip.distanceKm < minDistanceKm) {
            VehicleTrace.trip(activeTrip, 6);
            String reason = "Distance " + activeTrip.distanceKm + "km < minimum " + minDistanceKm + "km";
            logger.info("Trip discarded: " + reason);
            discardTrip(reason);
            return;
        }

        // Trip is valid — notify listener
        VehicleTrace.trip(activeTrip, 7);
        TripRecord completedTrip = activeTrip;
        activeTrip = null;
        startOdometerKm = -1;
        startOdometerStepKm = -1;
        parkStartTime = 0;
        parkSoc = parkKwh = 0;
        state = State.IDLE;

        if (listener != null) {
            try {
                listener.onTripEnded(completedTrip);
            } catch (Exception e) {
                logger.error("Listener.onTripEnded failed: " + e.getMessage());
            }
        }
    }

    /** Shortest trip kept: 10 s when the car's own sensors saw it move, else 60 s. */
    static long minTripDurationMs(boolean carSawMove) {
        return carSawMove ? MIN_SENSED_TRIP_DURATION_MS : MIN_TRIP_DURATION_MS;
    }

    /** Shortest distance kept: 20 m when the car's own sensors saw it move, else 200 m. */
    static double minTripDistanceKm(boolean carSawMove) {
        return carSawMove ? MIN_SENSED_TRIP_DISTANCE_KM : MIN_TRIP_DISTANCE_KM;
    }

    /** Whether a finished trip is long enough to keep. Recovery applies the same floors. */
    static boolean isLongEnough(long durationMs, double distanceKm, boolean carSawMove) {
        return durationMs >= minTripDurationMs(carSawMove)
                && distanceKm >= minTripDistanceKm(carSawMove);
    }

    /** Trust the odometer pair only on the same fine register, so a coarse 1 km count cannot set distance. */
    static boolean odometerPairTrusted(double startKm, double startStepKm, double endKm,
                                     double endStepKm) {
        if (!(startKm > 0 && endKm > startKm)) return false;
        if (!(startStepKm > 0 && endStepKm > 0)) return false;
        if (Math.abs(startStepKm - endStepKm) > 1e-9) return false;
        return startStepKm <= 0.1 + 1e-9;
    }

    /**
     * Discard a trip that doesn't meet minimum thresholds.
     */
    private void discardTrip(String reason) {
        TripRecord discardedTrip = activeTrip;
        activeTrip = null;
        startOdometerKm = -1;
        startOdometerStepKm = -1;
        parkStartTime = 0;
        parkSoc = parkKwh = 0;
        state = State.IDLE;

        if (listener != null && discardedTrip != null) {
            try {
                listener.onTripDiscarded(discardedTrip, reason);
            } catch (Exception e) {
                logger.error("Listener.onTripDiscarded failed: " + e.getMessage());
            }
        }
    }

    /** SoC (%) now, 0 when there is no reading. */
    private static double readSoc() {
        try {
            BatterySocData soc = VehicleDataMonitor.getInstance().getBatterySoc();
            return soc != null ? soc.socPercent : 0;
        } catch (Exception e) {
            logger.error("Failed to read SoC: " + e.getMessage());
            return 0;
        }
    }

    /** Remaining kWh from the BMS now, 0 when there is no reading. */
    private static double readRemainKwh() {
        try {
            return VehicleDataMonitor.getInstance().getBatteryRemainPowerKwh();
        } catch (Exception e) {
            logger.error("Failed to read kWh: " + e.getMessage());
            return 0;
        }
    }

    // ==================== DEBOUNCE TIMER ====================

    /**
     * Start the 120s park debounce timer.
     * When it fires, the trip is finalized.
     */
    private void startParkDebounceTimer() {
        startParkDebounceTimer(PARK_DEBOUNCE_MS);
    }

    /**
     * Park debounce with an explicit delay — used by {@link #resumeTrip} to
     * honour the portion of the 120 s window that already elapsed before a
     * daemon restart, so a resumed trip finalizes on the same schedule the
     * original process would have.
     */
    private void startParkDebounceTimer(long delayMs) {
        cancelParkDebounceTimer();
        parkDebounceTask = scheduler.schedule(() -> {
            synchronized (TripDetector.this) {
                if (state == State.PARK_PENDING) {
                    logger.info("Park debounce timer expired → finalizing trip");
                    finalizeActiveTrip();
                }
            }
        }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    // ==================== SAME-SESSION RESUME ====================

    /**
     * Minimum debounce granted to a resumed PARK_PENDING trip, so the vehicle
     * monitors that came up with this process have published a fresh SoC /
     * kWh / odometer snapshot before the live finalize reads them.
     */
    static final long RESUME_MIN_DEBOUNCE_MS = 15_000;

    /**
     * Re-adopt a trip whose DB row (end_time=0) and telemetry journal survived
     * a daemon process restart, instead of letting next-boot recovery close it
     * from telemetry alone. The row carries the live start-side snapshots
     * (SoC, kWh, accumulators, odometer, PHEV flags); the normal live finalize
     * — {@link #finalizeActiveTrip} via the park debounce or ACC OFF — then
     * reads the end-side data and the manager scores the trip exactly as if
     * the process had never died. Field incident: log_DG87KWQX, where the
     * restart landed 6 s into the park debounce and the trip lost its scores,
     * end SoC, energy and cost to a telemetry-only reconstruction.
     *
     * @param trip        the half-open row, as read from the database
     * @param parked      true when the journal tail (or the live gear) says the
     *                    car is stopped in P → PARK_PENDING; false → ACTIVE
     * @param parkStartMs wall-clock time the car first stopped (end time of the
     *                    trip if it finalizes from PARK_PENDING); 0 = now
     * @param debounceMs  remaining park debounce to schedule when parked
     */
    synchronized void resumeTrip(TripRecord trip, boolean parked, long parkStartMs, long debounceMs) {
        if (trip == null) return;
        if (state != State.IDLE || activeTrip != null) {
            logger.warn("resumeTrip ignored — detector already " + state
                    + " with an active trip");
            return;
        }
        activeTrip = trip;
        VehicleTrace.trip(activeTrip, parked ? 8 : 9);
        startOdometerKm = trip.odometerStartKm > 0 ? trip.odometerStartKm : -1;
        startOdometerStepKm = -1;
        // A parked resumed trip has no running ICE sampler until driving resumes.
        if (!parked && trip.isPhev) {
            startIceSampler();
        }
        if (parked) {
            state = State.PARK_PENDING;
            parkStartTime = parkStartMs > 0 ? parkStartMs : System.currentTimeMillis();
            long delay = Math.max(RESUME_MIN_DEBOUNCE_MS, Math.min(PARK_DEBOUNCE_MS, debounceMs));
            startParkDebounceTimer(delay);
            logger.info("Resumed trip id=" + trip.id + " (started " + trip.startTime
                    + ") in PARK_PENDING — parked since " + parkStartTime
                    + ", finalizing in " + (delay / 1000) + "s unless a driving gear arrives");
        } else {
            state = State.ACTIVE;
            parkStartTime = 0;
            logger.info("Resumed trip id=" + trip.id + " (started " + trip.startTime
                    + ") in ACTIVE — still driving across the restart");
        }
    }

    /**
     * Cancel the park debounce timer if running.
     */
    private void cancelParkDebounceTimer() {
        if (parkDebounceTask != null && !parkDebounceTask.isDone()) {
            parkDebounceTask.cancel(false);
            parkDebounceTask = null;
        }
    }

    /**
     * 1 Hz sampler that integrates seconds where the ICE is running. Cheap:
     * one BydVehicleData snapshot read per tick, no reflection (the snapshot
     * is already maintained by BydDataCollector). Started only on PHEV
     * trips so BEV vehicles incur zero overhead.
     */
    private void startIceSampler() {
        stopIceSampler();
        iceSamplerTask = scheduler.scheduleAtFixedRate(() -> {
            try {
                TripRecord t = activeTrip;
                if (t == null || state != State.ACTIVE) return;
                com.overdrive.app.byd.BydVehicleData vd =
                        VehicleDataMonitor.getInstance().getVd();
                if (vd == null) return;
                if (vd.engineSpeedRpm != com.overdrive.app.byd.BydVehicleData.UNAVAILABLE
                        && vd.engineSpeedRpm > ICE_RPM_THRESHOLD) {
                    t.iceSecondsAtomic.incrementAndGet();
                }
            } catch (Throwable th) {
                // Don't let a transient failure kill the scheduler.
                logger.debug("ICE sampler tick failed: " + th.getMessage());
            }
        }, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void stopIceSampler() {
        if (iceSamplerTask != null && !iceSamplerTask.isDone()) {
            iceSamplerTask.cancel(false);
            iceSamplerTask = null;
        }
    }

    // ==================== DI5 TRIP COUNTERS ====================

    /**
     * DI5: the car's own trip counters (distance and energy since the car was switched on), followed
     * over one of our trips so its figures match the dash. At the next start the car still shows the
     * last drive's figures for a few seconds and then resets them, so a fall in distance starts a new
     * segment from 0, and the energy must reset with it. A gap that could hide a reset, a jump no
     * car can drive, a late first reading that never reset, or energy that fell on its own leaves
     * the trip on our own figures. A 0 gets here only while the car's trip clock runs (the producer
     * drops it otherwise as "still connecting"), and never a negative.
     */
    static final class DiLink5TripCounters {
        /** Without a reading for this long a reset or the end of a drive could have gone unseen. */
        static final long MAX_GAP_MS = 60_000L;
        /** A first reading later than this may have missed the start of the trip. */
        static final long MAX_FIRST_MS = 30_000L;
        /** Both counters count in 0.1 steps. */
        private static final double STEP = 0.05;
        private static final double KM_PER_MILE = 1.60934;

        private final long startMs;
        private long lastMs = -1L;
        private boolean firstLate;
        private double firstKm = Double.NaN;
        private int resets;
        private double kmBase = Double.NaN, kmLast, kmDone;
        private double kwhBase = Double.NaN, kwhLast, kwhDone;
        /** The energy figure at the distance reset, when it did not fall with it. */
        private double kwhStale = Double.NaN;
        /** The energy figure reset ahead of the distance (whose first 0.1 km comes later). */
        private boolean kwhResetFirst;
        private boolean kmBad, kwhBad;
        /** The car's odometer (in the counter's unit) at the first and last reading. */
        private int unit, odoFirst = Integer.MIN_VALUE, odoLast = Integer.MIN_VALUE;
        private boolean odoBad;

        DiLink5TripCounters(long startMs) {
            this.startMs = startMs;
        }

        /**
         * One look at the counters (km, kWh; NaN = no reading), with the odometer and the unit the
         * car counts distance in (1 km, 2 miles), on a monotonic clock in ms.
         */
        synchronized void observe(double km, double kwh, int odometer, int distanceUnit, long nowMs) {
            if (!(km >= 0)) return;
            if (unit == 0) unit = distanceUnit;
            if (distanceUnit != unit) {
                odoBad = true;   // the car's unit changed mid-trip
            } else if (odometer > 0) {
                // Only the trip's first reading may start the odometer pair.
                if (lastMs < 0) odoFirst = odometer;
                if (odoFirst != Integer.MIN_VALUE) odoLast = odometer;
            }
            long since = nowMs - (lastMs >= 0 ? lastMs : startMs);
            double hours = Math.max(0L, since) / 3_600_000.0;
            if (lastMs < 0) {
                firstLate = since > MAX_FIRST_MS;
                firstKm = km;
            } else if (since > MAX_GAP_MS && (km + STEP < kmLast
                    || (km > kmLast + STEP && km <= 0.5 + 250 * hours))) {
                // Unseen long enough to have missed the end of a drive, or a reset and a drive
                // back past the last figure. A parked car (no change) is fine.
                kmBad = true;
                kwhBad = true;
            }
            lastMs = nowMs;

            boolean reset = false;
            if (Double.isNaN(kmBase)) {
                kmBase = km;
                kmLast = km;
            } else if (km + STEP < kmLast) {
                kmDone += kmLast - kmBase;
                kmBase = 0;
                kmLast = km;
                resets++;
                reset = true;
            } else {
                if (km - kmLast > 0.5 + 250 * hours) kmBad = true;
                // The distance is live, so no reset of it is still to come.
                if (km > kmLast + STEP) kwhResetFirst = false;
                kmLast = Math.max(kmLast, km);
            }

            boolean haveKwh = kwh >= 0;
            if (reset && kwhResetFirst) {
                kwhResetFirst = false;
            } else if (reset) {
                if (Double.isNaN(kwhBase)) {
                    kwhBad = true;
                    return;
                }
                double segment = kwhLast - kwhBase;
                // Energy that had already fallen before the distance did: not one reset.
                if (segment < -STEP) kwhBad = true;
                kwhDone += Math.max(0, segment);
                if (kwhLast <= 3 * STEP || (haveKwh && kwh + STEP < kwhLast)) {
                    kwhBase = 0;
                    kwhLast = haveKwh ? kwh : 0;
                } else {
                    // The last drive's figure (it falls later) or one that reset before the
                    // trip and already counts it (it keeps rising).
                    kwhStale = kwhLast;
                }
            } else if (!Double.isNaN(kwhStale)) {
                if (haveKwh && kwh + STEP < kwhStale) {
                    kwhStale = Double.NaN;
                    kwhBase = 0;
                    kwhLast = kwh;
                } else if (haveKwh && kwh > kwhStale + 3 * STEP) {
                    kwhBase = kwhStale;
                    kwhStale = Double.NaN;
                    kwhLast = kwh;
                }
            } else if (haveKwh) {
                if (Double.isNaN(kwhBase)) {
                    kwhBase = kwh;
                } else if (kwh <= 0.3 && kwhLast - kwh > 0.2 + 150 * hours) {
                    // Faster than any regeneration: the energy figure reset ahead of the distance.
                    kwhDone += Math.max(0, kwhLast - kwhBase);
                    kwhBase = 0;
                    kwhResetFirst = true;
                } else if (kwh - kwhLast > 0.5 + 300 * hours) {
                    kwhBad = true;
                }
                // The car's figure is net: regeneration can lower it.
                kwhLast = kwh;
            }
        }

        /**
         * Distance over a trip that ended at {@code endMs} (same clock), or NaN when the counters
         * can't be trusted for it, including when the last reading came long before the end.
         */
        synchronized double distanceKm(long endMs) {
            if (kmBad || Double.isNaN(kmBase) || missedStart() || endMs - lastMs > MAX_GAP_MS) {
                return Double.NaN;
            }
            return kmDone + kmLast - kmBase;
        }

        /** Energy over the trip in kWh, or NaN when the counters can't be trusted for it. */
        synchronized double energyKwh(long endMs) {
            if (kwhBad || Double.isNaN(kwhBase) || !Double.isNaN(kwhStale)
                    || Double.isNaN(distanceKm(endMs))) {
                return Double.NaN;
            }
            double kwh = kwhDone + kwhLast - kwhBase;
            return kwh >= 0 ? kwh : Double.NaN;
        }

        /** The odometer's move over the readings in the counter's own unit, or NaN. */
        synchronized double odometerUnits() {
            return odoBad || odoFirst == Integer.MIN_VALUE || odoLast < odoFirst
                    ? Double.NaN : odoLast - odoFirst;
        }

        synchronized double kmPerUnit() {
            return unit == 2 ? KM_PER_MILE : 1.0;
        }

        /** The last energy figure is the lowest the car shows: a net negative would hide there. */
        synchronized boolean energyAtFloor() {
            return !(kwhLast >= 3 * STEP);
        }

        /** First seen late, never reset, and already well under way: the start was missed. */
        private boolean missedStart() {
            return firstLate && resets == 0 && firstKm > 0.2;
        }
    }

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }

    /** Follow the car's trip counters (bridged from the app process) every few seconds. */
    private void startDiLink5Counters() {
        stopDiLink5Counters();
        DiLink5TripCounters counters = new DiLink5TripCounters(monotonicMs());
        sampleDiLink5Counters(counters);
        try {
            diLink5CounterTask = scheduler.scheduleWithFixedDelay(
                    () -> sampleDiLink5Counters(counters),
                    DILINK5_COUNTER_SAMPLE_S, DILINK5_COUNTER_SAMPLE_S, TimeUnit.SECONDS);
            diLink5Counters = counters;
        } catch (RuntimeException e) {
            logger.debug("DI5 trip counters not followed: " + e.getMessage());
        }
    }

    private static void sampleDiLink5Counters(DiLink5TripCounters counters) {
        try {
            com.overdrive.app.byd.BydVehicleData vd = VehicleDataMonitor.getInstance().getVd();
            if (vd != null && vd.tripDistanceUnit != 0) {
                counters.observe(vd.currentTripMileageKm, vd.currentTripConsumptionKwh,
                        vd.totalMileageKm > 0 ? (int) com.overdrive.app.byd.BydDataCollector.getInstance()
                                .odometerRegister(vd.totalMileageKm) : vd.totalMileageKm,
                        vd.tripDistanceUnit, monotonicMs());
            }
        } catch (Throwable t) {
            logger.debug("DI5 trip counter sample failed: " + t.getMessage());
        }
    }

    private void stopDiLink5Counters() {
        ScheduledFuture<?> task = diLink5CounterTask;
        if (task != null) task.cancel(false);
        diLink5CounterTask = null;
        diLink5Counters = null;
    }

    /**
     * DI5: the counters' km and kWh become the trip's only when they cover it and a witness agrees:
     * the car's odometer over the same readings (|counter - odometer| <= 1 + 10%, in the counter's
     * unit), else our recorder (8% + 0.2 km below to 25% + 0.2 km above it). The kWh
     * goes in as the trip's metered pair, and the end remaining-kWh reading is dropped so that
     * figure is the one every consumer uses; a net-regenerating trip keeps the battery's own delta.
     */
    private void applyDiLink5Counters() {
        DiLink5TripCounters counters = diLink5Counters;
        stopDiLink5Counters();
        if (counters == null || activeTrip == null) return;
        sampleDiLink5Counters(counters);
        // The trip ended when the car stopped in P: readings after that don't matter.
        long parkedForMs = parkStartTime > 0
                ? Math.max(0L, System.currentTimeMillis() - parkStartTime) : 0L;
        long end = monotonicMs() - parkedForMs;
        double km = counters.distanceKm(end);
        double kwh = counters.energyKwh(end);
        double odometer = counters.odometerUnits();
        double recorded = 0;
        if (listener != null) {
            try {
                recorded = Math.max(0, listener.getRecordedDistanceKm());
            } catch (Exception e) {
                recorded = 0;
            }
        }
        boolean haveOdometer = !Double.isNaN(odometer);
        boolean haveRecorder = recorded > 0;
        // The trusted OdometerReader pair, when it set our distance above.
        double trustedKm = activeTrip.odometerStartKm > 0 && activeTrip.odometerEndKm > 0
                ? activeTrip.distanceKm : Double.NaN;
        boolean odometerWitness = haveOdometer || !Double.isNaN(trustedKm);
        String skip = !(km > 0) ? "no distance"
                : !odometerWitness && !haveRecorder ? "nothing to check it against"
                : km > 1.0 + 200.0 * activeTrip.durationSeconds / 3600.0 ? "too far for the time"
                : haveOdometer && Math.abs(km / counters.kmPerUnit() - odometer)
                        > 1.0 + 0.1 * odometer ? "odometer disagrees"
                : !Double.isNaN(trustedKm) && Math.abs(km - trustedKm) > 1.0 + 0.1 * trustedKm
                        ? "trip odometer disagrees"
                // The recorder (which may integrate a dash speed reading a few % high) only
                // decides without an odometer.
                : !odometerWitness && km < 0.92 * recorded - 0.2 ? "below our recorded distance"
                : !odometerWitness && km > 1.25 * recorded + 0.2 ? "above our recorded distance"
                : null;
        if (skip != null) {
            logger.info("DI5 trip counters not used (" + skip + "): km=" + String.format("%.2f", km)
                    + " odometer=" + odometer + " recorded=" + String.format("%.2f", recorded));
            return;
        }
        activeTrip.distanceKm = km;
        activeTrip.diLink5CarCounters = true;
        // Readings at or below 0 never arrive, so a figure at the floor or a battery that ended
        // fuller may hide a net-negative trip: the battery's own signed delta stands then.
        boolean batteryGained = activeTrip.kwhStart > 0 && activeTrip.kwhEnd > 0
                && activeTrip.kwhStart < activeTrip.kwhEnd;
        boolean kwhOk = kwh > 0 && kwh <= 1.0 + km && !batteryGained && !counters.energyAtFloor();
        if (kwhOk) {
            activeTrip.elecConStart = 0;
            activeTrip.elecConEnd = kwh;
            activeTrip.kwhEnd = 0;
        }
        logger.info("DI5 trip from the car's counters: " + String.format("%.2f", km) + " km, "
                + (kwhOk ? String.format("%.2f", kwh) + " kWh" : "kWh not used ("
                        + String.format("%.2f", kwh) + (batteryGained ? ", battery gained" : "")
                        + ")")
                + " (odometer " + odometer + ", recorded " + String.format("%.2f", recorded) + ")");
    }

    // ==================== ORPHANED TRIP CHECK ====================

    /**
     * Check for orphaned trips on init (trip with startTime but no endTime).
     * If the daemon crashed mid-trip, the DB may have a trip with endTime == 0.
     * Finalize it using the last recorded telemetry timestamp or current time.
     */
    private void checkForOrphanedTrips() {
        logger.info("Checking for orphaned trips...");
        // Recovery from orphaned .jsonl.gz files (surviving telemetry from a
        // mid-drive daemon crash with no DB row) is handled by the auto-recovery
        // hook in TripAnalyticsManager.initComponents() which calls
        // TripDatabase.recoverTripsFromDisk() on a background thread at startup.
        // TripDatabase isn't available at TripDetector construction time, and the
        // scan involves FUSE I/O that shouldn't block detector readiness.
    }

    // ==================== UTILITY ====================

    /**
     * Check if a gear value represents a driving gear (not Park).
     */
    private static boolean isDrivingGear(int gear) {
        return gear == GearMonitor.GEAR_D
                || gear == GearMonitor.GEAR_R
                || gear == GearMonitor.GEAR_N
                || gear == GearMonitor.GEAR_M
                || gear == GearMonitor.GEAR_S;
    }

    /**
     * Haversine distance between two GPS coordinates in km.
     * Used as last-resort distance estimate when odometer and recorder both fail.
     */
    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        final double R = 6371.0; // Earth radius in km
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }

    // ==================== GETTERS ====================

    /**
     * Check if a trip is currently active (ACTIVE or PARK_PENDING state).
     */
    public boolean isTripActive() {
        return state != State.IDLE && activeTrip != null;
    }

    /**
     * Get the currently active trip record, or null if no trip is active.
     */
    public TripRecord getActiveTrip() {
        return activeTrip;
    }

    /** When the car stopped in P while the park debounce runs, else 0. */
    public long getParkStartTime() {
        return parkStartTime;
    }

    /** SoC when the car stopped in P while the park debounce runs, else 0. */
    double getParkSoc() {
        return parkSoc;
    }

    /** Remaining kWh when the car stopped in P while the park debounce runs, else 0. */
    double getParkKwh() {
        return parkKwh;
    }

    /**
     * Get the current state machine state. Package-private for testing.
     */
    State getState() {
        return state;
    }

    // ==================== SHUTDOWN ====================

    /**
     * Shut down the detector. Finalizes any active trip and stops the scheduler.
     */
    public void shutdown() {
        logger.info("Shutting down TripDetector");
        finalizeActiveTrip();
        scheduler.shutdownNow();
    }
}
