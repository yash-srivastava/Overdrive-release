package com.overdrive.app.server;

import android.os.SystemClock;
import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.CarSvcTelemetry;
import com.overdrive.app.byd.DiLink5LockRail;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.remote.RemoteDevViewBridgeAuth;
import com.overdrive.app.remoteaccess.ProximityEvaluator;
import com.overdrive.app.remoteaccess.BluetoothConnectionEvidence;
import com.overdrive.app.remoteaccess.BluetoothProximityDecisionGuard;
import com.overdrive.app.remoteaccess.ProximityCooldownPolicy;
import com.overdrive.app.remoteaccess.DiLink5GateActuationPolicy;
import com.overdrive.app.remoteaccess.RemoteAccessSettings;
import com.overdrive.app.remoteaccess.RemoteAccessPhoneSavePolicy;
import com.overdrive.app.remoteaccess.RemoteAccessNotifications;
import com.overdrive.app.remoteaccess.MultiPhoneProximityPolicy;
import com.overdrive.app.remoteaccess.KeyFobEventEvaluator;
import com.overdrive.app.remoteaccess.KeyFobPresenceEvaluator;
import com.overdrive.app.remoteaccess.ProximitySafeZonePolicy;
import com.overdrive.app.remoteaccess.VehiclePowerReader;
import com.overdrive.app.remoteaccess.PoweredParkedVisit;
import com.overdrive.app.remoteaccess.PoweredParkedRelock;
import com.overdrive.app.monitor.DiLink5IgnitionEvidence;
import com.overdrive.app.remoteaccess.AcParkedProximity;
import com.overdrive.app.remoteaccess.Sealion7Preheat;
import com.overdrive.app.remoteaccess.PreheatArrival;
import com.overdrive.app.remoteaccess.PreheatSessionClaim;
import com.overdrive.app.remoteaccess.BluetoothPlatformSupport;
import com.overdrive.app.remoteaccess.KeyFobAccessMonitor;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.UnifiedConfigManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Canonical Bluetooth proximity snapshot, durable rules and local-only actions.
 * No feature executor, poller or timer lives in the daemon. Observations arrive
 * from the authenticated app collector; long-polling uses existing HTTP workers.
 */
public final class RemoteAccessApiHandler {
    private static final Object STATE = new Object();
    private static final Object MUTATION = new Object();
    private static final Object ACTION = new Object();
    private static final String SESSION_ID = java.util.UUID.randomUUID().toString();
    private static final LinkedHashMap<String, Long> NONCES = new LinkedHashMap<>();
    private static final ArrayDeque<JSONObject> EVENTS = new ArrayDeque<>();
    private static JSONObject config = RemoteAccessSettings.read();
    private static JSONObject effectiveConfig = RemoteAccessSettings.effective(config);
    // Protected by STATE: the settings source that this exact `config` last compared equal to
    // (null after a reset), so a refresh with nothing changed skips re-deriving and comparing.
    private static com.overdrive.app.remoteaccess.RemoteAccessSettingsSource matchedSource;
    private static JSONObject matchedConfig;
    private static final LinkedHashMap<String, PhoneState> PHONES = new LinkedHashMap<>();
    // Protected by STATE. Queue publications to keep concurrent HTTP workers in evidence order;
    // drain outside STATE to avoid nesting the automation queue lock under the proximity lock.
    private static final com.overdrive.app.remoteaccess.ProximityAutomationState PROXIMITY_AUTOMATION =
            new com.overdrive.app.remoteaccess.ProximityAutomationState();
    private static final ArrayDeque<String> PROXIMITY_AUTOMATION_EVENTS = new ArrayDeque<>();
    private static final Object AUTOMATION_PUBLICATION = new Object();
    // Physical fob evidence is independent of the phone roster and the access commands.
    private static final com.overdrive.app.remoteaccess.KeyFobAutomationState KEY_FOB_AUTOMATION =
            new com.overdrive.app.remoteaccess.KeyFobAutomationState();
    // Protected by AUTOMATION_PUBLICATION, not STATE.
    // Per-phone automation evidence is deliberately separate from the pinned PhoneState and
    // its vehicle-off actuator evaluator. All these fields are protected by STATE.
    private static final Map<PhoneState, AutomationPhoneEvidence> AUTOMATION_PHONES =
            new java.util.WeakHashMap<>();
    private static final LinkedHashMap<String, PhoneState> AUTOMATION_ROSTER = new LinkedHashMap<>();
    private static volatile AutomationMotion AUTOMATION_MOTION = AutomationMotion.unavailable();
    // Guarded by STATE. A post-drive requalification window avoids publishing
    // Unknown followed by an unchanged Near every time the car stops in Park.
    private static long lastAutomationMovementAt = -1;
    private static long automationUnconfirmedSince = -1;

    private static final class AutomationPhoneEvidence {
        final ProximityEvaluator evaluator;
        JSONObject signal;
        long lastNearEvidenceElapsedMs = -1;
        long lastAcceptedElapsedMs = -1;
        final com.overdrive.app.remoteaccess.ProximityAutomationState.PhoneHold hold =
                new com.overdrive.app.remoteaccess.ProximityAutomationState.PhoneHold();
        AutomationPhoneEvidence(PhoneState phone) throws Exception {
            evaluator = new ProximityEvaluator(RemoteAccessSettings.evaluatorConfig(effectiveConfig, phone.profile));
            signal = emptySignal("waiting_for_phone");
        }
        void discard(String reason) throws Exception {
            evaluator.reset();
            signal = emptySignal(reason);
            lastAcceptedElapsedMs = -1;
            lastNearEvidenceElapsedMs = -1;
            hold.clear();
        }
    }

    /** Timestamp and live driving readings are collected outside STATE, never by automation actions. */
    private static final class AutomationMotion {
        final long observed;
        final int power;
        final String movementBlockReason;
        AutomationMotion(long observed, int power, String movementBlockReason) {
            this.observed = observed;
            this.power = power;
            this.movementBlockReason = movementBlockReason;
        }
        static AutomationMotion unavailable() {
            return new AutomationMotion(-1, BydVehicleData.UNAVAILABLE, "state_unknown");
        }
    }
    private static JSONObject runtime = new JSONObject();
    private static JSONObject lastAction = new JSONObject();
    private static JSONArray pairedDevices = new JSONArray();
    private static long sequence = 1;
    // Dispatch bookkeeping: written by the dispatch sites under ACTION and, since 18 Oct, by the
    // confirm job's thread (the frozen legacy re-send; lastCommandConfirmed when a readback confirms),
    // read by the gate under ACTION — volatile for cross-thread visibility, same semantics as before.
    private static volatile long lastActionElapsed = -1;
    private static long lastRecordedActionElapsed = -1;
    private static volatile String lastActionKind = "";
    private static volatile boolean lastCommandConfirmed;
    private static String lastBluetoothDiagnostic = "";
    private static long nextBluetoothDiagnosticAt;
    private static KeyFobEventEvaluator keyFob;
    private static KeyFobPresenceEvaluator keyFobPresence;
    // Lock-with-key-inside latch: set by a phone lock that passed a detected key, cleared once the car is unlocked.
    private static final com.overdrive.app.remoteaccess.KeyInsideLock KEY_INSIDE =
            new com.overdrive.app.remoteaccess.KeyInsideLock(com.overdrive.app.remoteaccess.KeyInsideLock.fileStore(
                    com.overdrive.app.util.ScratchRoot.path("od_key_inside_lock")));
    static final String FOB_LOCK_PHONE_NEAR_TEXT =
            "A trusted phone is near the car; phone priority blocks keyfob locking";
    static final String FOB_UNLOCK_KEY_INSIDE_TEXT =
            "The key was left inside after a phone lock; unlock with a trusted phone";
    /** #1860: the D50F keyfob experiment is detection-only for locking. */
    static final String FOB_LOCK_D50F_EXPERIMENT_TEXT =
            "D50F keyfob experiment: key absence confirmed, but this experiment never locks the car from the key alone";
    // #1860: D50F experiment state lines, logged once per change.
    private static final com.overdrive.app.remoteaccess.KeyFobD50fExperiment.ChangeLog D50F_APP_LOG = new com.overdrive.app.remoteaccess.KeyFobD50fExperiment.ChangeLog(),
            D50F_RECEIVER_LOG = new com.overdrive.app.remoteaccess.KeyFobD50fExperiment.ChangeLog(), D50F_SEARCH_LOG = new com.overdrive.app.remoteaccess.KeyFobD50fExperiment.ChangeLog(),
            D50F_CAPABILITY_LOG = new com.overdrive.app.remoteaccess.KeyFobD50fExperiment.ChangeLog();
    private static String presenceModeGeneration;
    private static boolean requireAwayBeforeDisconnect;
    private static String lastKeyFobDiagnostic = "";
    private static long nextKeyFobDiagnosticAt;
    private static String lastCollectorDiagnostic = "";
    private static long nextCollectorDiagnosticAt;
    // Envelope time of the latest accepted phone observation and the vehicle power read with it.
    private static long lastObservationElapsed = -1;
    // Receipt time of the latest authenticated phone observation, accepted or not. It proves only
    // that the app-process collector is alive; ProximityCollectorWatchdog restarts it when silent.
    private static volatile long lastObservationRelayElapsedMs = -1;
    private static final PoweredParkedRelock POWERED_RELOCK = new PoweredParkedRelock(
            com.overdrive.app.util.ScratchRoot.file("od_powered_parked_relock"),
            com.overdrive.app.power.AdbRecoveryLease.currentBootId(),
            detail -> com.overdrive.app.daemon.CameraDaemon.log("Proximity: powered relock " + detail));
    private static String poweredCabinAccess = "unavailable";
    private static volatile boolean lastObservedPreheat;
    private static volatile int lastObservedPower = BydVehicleData.UNAVAILABLE;
    /** Last confirmed OFF reading, -1 once the car was seen on. Guarded by STATE. */
    private static long lastConfirmedOffElapsed = -1;
    // The camera daemon alone owns this latch: it is set only after a phone walk-away
    // lock is confirmed and is cleared by power-on, a door edge, or a settings reset.
    private static volatile boolean parkedBluetoothLockConfirmed;
    private static volatile long parkedBluetoothLockConfirmedAtElapsedMs = -1;
    // Settings and mode the walk-away lock was confirmed under; any change voids it as reset() did.
    private static volatile String parkedBluetoothLockConfirmedScope;
    // The latch came from a valid walk-away whose lock was blocked only by a lock-restricted
    // safe zone: the car may be unlocked, so closures and door edges replace the lock check.
    private static volatile boolean parkedBluetoothDepartureOnly;
    // Phone episode that armed the departure-only latch; the same episode never re-arms it.
    private static volatile String parkedBluetoothDepartureOnlyEpisode;
    private static volatile boolean parkedBluetoothSafeZoneDisableDirective;
    private static volatile long parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
    // Explicit Bluetooth-ON intent wins until the next genuine phone departure episode.
    private static volatile boolean parkedBluetoothExplicitOnOverride;
    // B4: the last bodywork "open" edge seen by this daemon; releases the post-unlock relock grace early.
    private static volatile long lastDoorOpenedElapsed = -1;
    // Written under ACTION (the SDK dispatch) or by the confirm job (a cloud leg); the two never run
    // concurrently for an unlock, so a volatile flag keeps the registration visible and single.
    private static volatile boolean doorOpenObserverRegistered;
    private static final BydDataCollector.DoorStateListener DOOR_OPEN_OBSERVER = (area, state) -> {
        if (state == com.overdrive.app.byd.bodywork.BodyworkConstants.STATE_OPEN)
            lastDoorOpenedElapsed = SystemClock.elapsedRealtime();
    };
    // Legacy switch-off carry-over, one per live PhoneState (guarded by STATE), and its door-quiet input.
    private static final Map<PhoneState, com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry> SWITCH_OFF_CARRY =
            new java.util.WeakHashMap<>();
    private static final Map<PhoneState, com.overdrive.app.remoteaccess.SwitchOffNearCarry> SWITCH_OFF_NEAR =
            new java.util.WeakHashMap<>();
    // Last reconnect failure detail logged per live PhoneState, and when (guarded by STATE).
    private static final Map<PhoneState, String> RECONNECT_DETAIL_LOGGED = new java.util.WeakHashMap<>();
    private static final Map<PhoneState, Long> RECONNECT_DETAIL_LOGGED_AT = new java.util.WeakHashMap<>();
    private static volatile long lastDoorActivityElapsed = -1;
    private static volatile boolean doorActivityObserverRegistered;
    private static final BydDataCollector.DoorStateListener DOOR_ACTIVITY_OBSERVER =
            (area, state) -> lastDoorActivityElapsed = SystemClock.elapsedRealtime();
    // B5: door and lid edges (open or close) for the key search's entry hold, kept apart from the
    // switch-off carry's quiet window so registering it early changes nothing there.
    private static volatile long lastEntryDoorEdgeElapsed = -1;
    private static String lastPoweredSeatDiagnostic;
    private static volatile boolean entryDoorObserverRegistered;
    // Last state per area (-1: none yet): a repeated report of the same state is not an edge.
    private static final java.util.concurrent.atomic.AtomicIntegerArray ENTRY_DOOR_STATES = entryDoorStates();
    private static final BydDataCollector.DoorStateListener ENTRY_DOOR_OBSERVER = (area, state) -> {
        if (area < 0 || area >= ENTRY_DOOR_STATES.length() || ENTRY_DOOR_STATES.getAndSet(area, state) != state)
            lastEntryDoorEdgeElapsed = SystemClock.elapsedRealtime();
    };

    private static java.util.concurrent.atomic.AtomicIntegerArray entryDoorStates() {
        java.util.concurrent.atomic.AtomicIntegerArray states = new java.util.concurrent.atomic.AtomicIntegerArray(16);
        for (int i = 0; i < states.length(); i++) states.set(i, -1);
        return states;
    }
    // ACTION serializes dispatches; the authenticated relay reads this without acquiring ACTION.
    private static volatile PendingActuation pendingActuation;
    private static final class PendingActuation {
        final com.overdrive.app.remoteaccess.DiLink5ProximityCommandGuard.Scope scope;
        final ActionDecision decision;
        PendingActuation(com.overdrive.app.remoteaccess.DiLink5ProximityCommandGuard.Scope scope,
                         ActionDecision decision) { this.scope = scope; this.decision = decision; }
    }
    // S2 (18 Oct): the ONE confirmation job of the last dispatched proximity command. Everything
    // that waits on the car — the readback window(s), the frozen legacy unlock re-send, the cloud
    // fallback leg and the terminal recordAction/notifyOutcome — runs on it, so ACTION is held for
    // the gate and the dispatch only. Replaced and read under ACTION; the job never takes ACTION.
    private static volatile ConfirmJob pendingConfirmJob;
    /**
     * Single-use daemon thread ({@code proximity-confirm}) carrying one dispatched decision's
     * confirmation. {@link #pending()} is true until the sequence ended (however it ended); the
     * opposite direction {@link #supersede supersedes} a pending job by interrupting it, so the
     * stale direction's readback or in-flight cloud leg stops ("arrive, immediately leave" never
     * cloud-unlocks after the lock). Nothing throws out of {@link #run()}: an interrupted or failing
     * sequence gets exactly one honest terminal record unless it already recorded its own, and the
     * job always logs one {@code Proximity: confirm …} line.
     */
    private static final class ConfirmJob extends Thread {
        final ActionDecision decision;
        final JSONObject settings;
        final BydDataCollector collector;
        final VehicleCommandRouter.VehicleCommand command;
        final VehicleCommandRouter.CommandResult result;
        final BydDataCollector.DiLink5LockEvidence finalEvidence;
        final DiLink5LockRail actuationRail;
        final BydDataCollector.DiLink5LockEvidence typedEvidence;
        final int target;
        final boolean cloudFallback, legacyDispatch;
        final long dispatchedAtElapsed;
        // Set by runProximityConfirmJob's finally for the log line and the interrupted record.
        volatile String path = DiLink5GateActuationPolicy.PATH_SDK;
        volatile boolean cloudAcknowledged;
        volatile String lastResult;            // last recordAction result written on this thread
        private volatile String supersededBy;  // the newer opposite-direction action, when interrupted by one
        private volatile boolean done;
        ConfirmJob(ActionDecision decision, JSONObject settings, BydDataCollector collector,
                   VehicleCommandRouter.VehicleCommand command, VehicleCommandRouter.CommandResult result,
                   BydDataCollector.DiLink5LockEvidence finalEvidence, DiLink5LockRail actuationRail,
                   BydDataCollector.DiLink5LockEvidence typedEvidence, int target, boolean cloudFallback,
                   boolean legacyDispatch, long dispatchedAtElapsed) {
            super(DiLink5GateActuationPolicy.CONFIRM_JOB_THREAD_NAME);
            setDaemon(true);
            this.decision = decision;
            this.settings = settings;
            this.collector = collector;
            this.command = command;
            this.result = result;
            this.finalEvidence = finalEvidence;
            this.actuationRail = actuationRail;
            this.typedEvidence = typedEvidence;
            this.target = target;
            this.cloudFallback = cloudFallback;
            this.legacyDispatch = legacyDispatch;
            this.dispatchedAtElapsed = dispatchedAtElapsed;
        }
        String action() { return decision.action; }
        boolean pending() { return !done; }
        void supersede(String newerAction) {
            supersededBy = newerAction;
            interrupt();
        }
        private boolean terminalRecorded() {
            String recorded = lastResult;
            return recorded != null && !"accepted".equals(recorded);
        }
        @Override public void run() {
            long startedAt = SystemClock.elapsedRealtime();
            String action = decision.action;
            try {
                runProximityConfirmJob(this, decision, settings, collector, command, result, finalEvidence,
                        actuationRail, typedEvidence, target, cloudFallback, legacyDispatch, dispatchedAtElapsed);
            } catch (Throwable failed) {
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
                try {
                    if (!terminalRecorded()) {
                        boolean sdkAccepted = result.outcome == VehicleCommandRouter.Outcome.SUCCESS;
                        String status = DiLink5GateActuationPolicy.interruptedConfirmStatus(sdkAccepted, cloudAcknowledged);
                        String text = DiLink5GateActuationPolicy.interruptedConfirmText(sdkAccepted, cloudAcknowledged,
                                supersededBy, result.displayMessage);
                        // J5: a cloud acknowledgement alone is published as an unconfirmed notification.
                        String published = "cloud_acknowledged".equals(status) ? "unconfirmed" : status;
                        recordAction(action, status, text);
                        notifyOutcome(decision, settings, published, text);
                    }
                } catch (Throwable ignored) {
                    // The log line below still reports the job.
                }
            } finally {
                decision.discardUnconfirmedPoweredWrite();
                done = true;
                com.overdrive.app.daemon.CameraDaemon.log(DiLink5GateActuationPolicy.confirmJobLogLine(action,
                        lastResult, path, SystemClock.elapsedRealtime() - startedAt, supersededBy));
            }
        }
    }
    private static final class PhoneState {
        final JSONObject profile;
        final PoweredParkedVisit poweredVisit;
        final ProximityEvaluator poweredEvaluator;
        long poweredVisitId;
        long poweredProofMs = -1;
        long ownedUnlockEdge;
        long poweredDisconnectedSince = -1;
        long lastPoweredConnection = -1;
        boolean poweredPeerAway;
        final ProximityEvaluator evaluator;
        final com.overdrive.app.remoteaccess.DiLink5SwitchOffVisit switchOffVisit =
                new com.overdrive.app.remoteaccess.DiLink5SwitchOffVisit();
        final com.overdrive.app.remoteaccess.WalkTrace walk = new com.overdrive.app.remoteaccess.WalkTrace();
        final ArrayDeque<long[]> calibration = new ArrayDeque<>();
        JSONObject signal;
        String sourceInstance = "";
        String activeModeGeneration;
        long sourceSequence;
        long stateSequence;
        long satisfiedEpisodeId;
        long preheatSession;
        long satisfiedPreheatSession;
        boolean usingPreheatArrival;
        final PreheatArrival preheatArrival;
        String lastDiagnostic = "", lastParkedLink = "";
        String lastConnectionTransition = "";
        long nextDiagnosticAt;
        // 18 Oct multi-phone bookkeeping (daemon side; survives evaluator resets and signal revocation).
        long generationStartedElapsedMs = -1;   // first accepted observation of the current source instance
        long firstConnectedElapsedMs = -1;      // first connected=true observation in that generation
        long lastNearEvidenceElapsedMs = -1;    // latest connected observation without departure-eligible Away
        long lastProofElapsedMs = -1;           // envelope time of the latest parseable native proof
        BluetoothConnectionEvidence lastProof;  // that proof, healthy or not
        boolean lastProofHealthy;               // it passed relay()'s full health check
        long adoptInstanceUntilElapsedMs = -1;  // M2: a retained phone adopts a restarted source instance until then
        PhoneState(JSONObject profile, JSONObject settings) throws Exception {
            this.profile = new JSONObject(profile.toString());
            poweredVisit = new PoweredParkedVisit(profile.getString("address"), POWERED_RELOCK);
            ProximityEvaluator.Config signalConfig = RemoteAccessSettings.evaluatorConfig(settings, profile);
            preheatArrival = new PreheatArrival(signalConfig);
            poweredEvaluator = new ProximityEvaluator(signalConfig, true);
            evaluator = new ProximityEvaluator(signalConfig,
                    requireAwayBeforeDisconnect, DiLink5Platform.isSelected());
            signal = emptySignal(settings.optBoolean("enabled") && profile.optBoolean("enabled")
                    ? "waiting_for_phone" : "disabled")
                    .put("deviceAddress", profile.getString("address")).put("deviceName", profile.getString("name"));
        }
    }
    static {
        synchronized (STATE) {
            try { reset(config); } catch (Exception invalid) { throw new IllegalStateException(invalid); }
        }
    }
    private RemoteAccessApiHandler() {}

    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        String route = path.split("\\?", 2)[0];
        if ("GET".equals(method) && route.equals("/api/remote-access/status")) {
            // Perform the bounded app read before taking the proximity state lock.
            BluetoothRadioStatusReader.refreshIfNeeded();
            KeyFobAccessMonitor.prepareD50fProbe();
            long after = queryLong(path, "after", -1);
            synchronized (STATE) {
                refreshSettings();
                if (config.optBoolean("enabled") && after >= sequence) STATE.wait(12000);
                HttpResponse.sendJson(out, status().toString());
            }
            return true;
        }
        if ("GET".equals(method) && route.equals("/api/remote-access/devices")) {
            JSONObject result = bridge("devices");
            if (result != null && result.optBoolean("success")) {
                synchronized (STATE) { pairedDevices = result.optJSONArray("devices"); }
                HttpResponse.sendJson(out, result.toString());
            } else {
                HttpResponse.sendJson(out, 503, error("The car app is unavailable. Open OverDrive and retry.").toString());
            }
            return true;
        }
        if ("POST".equals(method) && route.equals("/api/remote-access/ble-probe")) {
            if (!HttpServer.isLocalSessionCaller()) {
                HttpResponse.sendJson(out, 403, error("BLE probe is local only").toString());
                return true;
            }
            JSONObject request = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            RemoteDevViewBridgeClient.Response response = new RemoteDevViewBridgeClient().send(
                    new JSONObject().put("command", "remoteAccessBleProbe")
                            .put("serviceUuid", request.optString("serviceUuid")));
            if (response == null || !response.metadata.optBoolean("success"))
                HttpResponse.sendJson(out, 503, error("BLE probe unavailable").toString());
            else HttpResponse.sendJson(out, response.metadata.toString());
            return true;
        }
        if (route.equals("/api/remote-access/beacon") && ("POST".equals(method) || "DELETE".equals(method))) {
            saveBeacon(body, "POST".equals(method), out);
            return true;
        }
        if ("POST".equals(method) && route.equals("/api/remote-access/config")) {
            saveConfig(body, out);
            return true;
        }
        if ("POST".equals(method) && route.equals("/api/remote-access/calibrate")) {
            synchronized (STATE) {
                refreshSettings();
                JSONObject request = new JSONObject(body);
                PhoneState phone = PHONES.get(request.optString("deviceAddress", config.optString("deviceAddress"))
                        .toUpperCase(java.util.Locale.US));
                if (phone == null || !phone.profile.optBoolean("enabled"))
                    throw new IllegalArgumentException("Select an enabled trusted phone");
                JSONObject signal = phone.signal;
                String side = request.optString("side");
                if (!config.optBoolean("advancedMode"))
                    throw new IllegalArgumentException("Enable Advanced mode to capture calibration values");
                if (!"near".equals(side) && !"away".equals(side))
                    throw new IllegalArgumentException("Choose near or away");
                pruneCalibration(phone, SystemClock.elapsedRealtime());
                long observed = signal.optLong("observedAtElapsedMs", -1);
                long age = observed < 0 ? -1 : SystemClock.elapsedRealtime() - observed;
                if (!config.optBoolean("enabled") || !signal.optBoolean("connected") || phone.calibration.size() < 3
                        || signal.isNull("rawRssi") || age < 0 || age > effectiveConfig.optLong("staleMs")) {
                    HttpResponse.sendJson(out, 409, error("Wait for at least three fresh connected readings").toString());
                } else {
                    int[] samples = new int[phone.calibration.size()];
                    int i = 0;
                    for (long[] item : phone.calibration) samples[i++] = (int) item[1];
                    java.util.Arrays.sort(samples);
                    double median = samples.length % 2 == 1 ? samples[samples.length / 2]
                            : (samples[samples.length / 2 - 1] + samples[samples.length / 2]) / 2.0;
                    HttpResponse.sendJson(out, new JSONObject().put("success", true).put("side", side)
                            .put("value", Math.round(median)).put("sampleCount", samples.length).toString());
                }
            }
            return true;
        }
        return false;
    }

    private static void saveBeacon(String body, boolean register, OutputStream out) throws Exception {
        synchronized (MUTATION) {
            if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_proximity_settings"), out)) return;
            JSONObject command = new JSONObject().put("command", "remoteAccess").put("operation", "beacon");
            try {
                JSONObject request = new JSONObject(body);
                String address = request.getString("address").trim().toUpperCase(java.util.Locale.US);
                JSONArray phones = RemoteAccessSettings.read().getJSONArray("phones");
                boolean approved = false;
                for (int i = 0; i < phones.length(); i++)
                    approved |= address.equals(phones.getJSONObject(i).getString("address"));
                if (!approved) throw new IllegalArgumentException();
                command.put("address", address);
                if (register) {
                    if (!(request.opt("phoneId") instanceof Integer) || !(request.opt("name") instanceof String)
                            || !(request.opt("key") instanceof String)) throw new IllegalArgumentException();
                    byte[] key = java.util.Base64.getDecoder().decode(request.getString("key"));
                    if (key.length != 32) throw new IllegalArgumentException();
                    command.put("phoneId", request.getInt("phoneId"))
                            .put("key", java.util.Base64.getEncoder().encodeToString(key));
                }
            } catch (Exception invalid) {
                // JSON parser diagnostics can include the entire input.
                HttpResponse.sendJson(out, 400, "{\"success\":false,\"error\":\"Invalid beacon or unapproved phone\"}");
                return;
            }
            RemoteDevViewBridgeClient.Response reply = new RemoteDevViewBridgeClient().send(command, 1000, 5000, false);
            if (reply == null || !reply.metadata.optBoolean("success"))
                HttpResponse.sendJson(out, 503, "{\"success\":false,\"error\":\"Beacon update failed\"}");
            else HttpResponse.sendJson(out, "{\"success\":true}");
        }
    }

    private static void saveConfig(String body, OutputStream out) throws Exception {
        synchronized (MUTATION) {
            JSONObject patch = new JSONObject(body);
            if (RemoteAccessSettings.actionsLocked()) patch = RemoteAccessSettings.lockedPatch(patch);
            JSONObject current = RemoteAccessSettings.read();
            JSONObject next = RemoteAccessSettings.merge(current, patch);
            if (!StepUpGate.requireBundle("config", Messages.get("stepup.change_proximity_settings"), out)) return;
            if (patch.length() == 1 && patch.has("keepBluetoothOn")) {
                boolean keepBluetoothOn = next.getBoolean("keepBluetoothOn");
                synchronized (ACTION) {
                    if (!UnifiedConfigManager.setBluetoothKeepAliveEnabled(keepBluetoothOn))
                        throw new IllegalStateException("Bluetooth setting could not be saved");
                    synchronized (STATE) { refreshSettings(); }
                }
                boolean applied = reconcileBluetoothKeepAlive(true);
                // The shared switch alone owns only the radio. The app-process phone collector
                // (HFP reconnect, RSSI reader, observation publisher) starts on "apply" alone and a
                // running one observes OFF by itself, so re-apply after a radio change while the
                // master is on. Radio-only save: no revision bump, no pairing validation and none of
                // the generic branch's revoked-generation handling; a failure is reported, not acted on.
                String collectorOutcome = next.optBoolean("enabled")
                        ? applyCollectorAfterRadioChange() : "master switch off";
                synchronized (STATE) {
                    event("settings", "Shared parked Bluetooth " + (keepBluetoothOn ? "on" : "off")
                            + " (" + collectorOutcome + ")");
                    JSONObject response = status().put("bluetoothApplyPending", !applied)
                            .put("collectorApply", collectorOutcome);
                    HttpResponse.sendJson(out, response.toString());
                }
                publishProximityAutomation();
                publishKeyFobAutomation();
                return;
            }
            next.put("revision", current.optLong("revision") + 1);
            JSONArray devices = RemoteAccessPhoneSavePolicy.validateRequiredPairings(
                    current, next, () -> bridge("devices"));
            if (devices != null) {
                synchronized (STATE) { pairedDevices = devices; }
            }
            // Serialize disabling with the final command boundary. No action may
            // start after a successful disable response or after a settings change.
            synchronized (ACTION) {
                JSONObject persisted = new JSONObject(next.toString());
                // Unrelated rule saves cannot overwrite a shared radio choice
                // made on another page while this request was being validated.
                if (!patch.has("keepBluetoothOn")) persisted.remove("keepBluetoothOn");
                // Omitted cloud choices may have been changed by another settings request.
                if (!patch.has(RemoteAccessSettings.CLOUD_FALLBACK_KEY)) persisted.remove(RemoteAccessSettings.CLOUD_FALLBACK_KEY);
                if (!patch.has(Sealion7Preheat.CLOUD_SETTING)) persisted.remove(Sealion7Preheat.CLOUD_SETTING);
                if (!RemoteAccessSettings.shouldWritePoweredReturnConsent(current, patch, next))
                    persisted.remove(RemoteAccessSettings.POWERED_RETURN_UNLOCK);
                if (!UnifiedConfigManager.updateSection(RemoteAccessSettings.SECTION, persisted))
                    throw new IllegalStateException("Settings could not be saved");
                next = RemoteAccessSettings.read();
                synchronized (STATE) { reset(next); keyInsideHolds(effectiveConfig); }
            }
            if (patch.has("keepBluetoothOn")) reconcileBluetoothKeepAlive(true);
            JSONObject applied = bridge("apply");
            if (next.optBoolean("enabled") && (applied == null || !applied.optBoolean("success"))) {
                // Persist a revoked generation if the app failed to accept it.
                next.put("enabled", false).put("revision", next.optLong("revision") + 1);
                next.remove("keepBluetoothOn");
                next.remove(RemoteAccessSettings.CLOUD_FALLBACK_KEY);
                next.remove(Sealion7Preheat.CLOUD_SETTING);
                next.remove(RemoteAccessSettings.POWERED_RETURN_UNLOCK);
                UnifiedConfigManager.updateSection(RemoteAccessSettings.SECTION, next);
                next = RemoteAccessSettings.read();
                synchronized (STATE) { reset(next); event("error", "Monitoring could not start; master switch is off"); }
                bridge("stop");
            } else synchronized (STATE) {
                mergeApplied(applied);
                event("settings", next.optBoolean("enabled") ? "Proximity monitoring enabled" : "Master switch off");
            }
            KeyFobAccessMonitor.prepareD50fProbe();
            synchronized (STATE) { HttpResponse.sendJson(out, status().toString()); }
            publishProximityAutomation();
            publishKeyFobAutomation();
        }
    }

    /** Caller holds STATE. Mirrors the app's "apply" reply (runtime, paired devices) into daemon state. */
    private static void mergeApplied(JSONObject applied) throws Exception {
        runtime = applied == null ? new JSONObject().put("active", false).put("cleanupPending", true)
                : applied.optJSONObject("runtime");
        if (applied != null && applied.optJSONArray("devices") != null) pairedDevices = applied.getJSONArray("devices");
    }

    /**
     * Alias-save re-apply: the same bounded bridge round trip and runtime merge as the generic
     * branch, folded into one outcome text for the settings event. Nothing here writes settings,
     * disables the master switch or throws: a radio-only save must never revoke a generation.
     */
    private static String applyCollectorAfterRadioChange() {
        try {
            JSONObject applied = bridge("apply");
            synchronized (STATE) { mergeApplied(applied); }
            if (applied != null && applied.optBoolean("success")) {
                JSONObject appRuntime = applied.optJSONObject("runtime");
                return "collector started/refreshed; active="
                        + (appRuntime != null && appRuntime.optBoolean("active"));
            }
            return "collector not started: " + (applied == null
                    ? "car app unavailable" : applied.optString("error", "unavailable"));
        } catch (Exception unavailable) {
            return "collector not started: " + unavailable.getClass().getSimpleName();
        }
    }

    /** Elapsed time of the latest authenticated phone observation relay, or -1 when none. */
    public static long lastObservationRelayElapsedMs() {
        return lastObservationRelayElapsedMs;
    }

    /** Called only after socket-level loopback AND JWT checks in HttpServer. */
    public static void relay(String body, OutputStream out) throws Exception {
        RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated = RemoteDevViewBridgeAuth.verify(body);
        JSONObject sample = authenticated.request;
        if ("remoteAccessActuationCheck".equals(sample.optString("command"))) {
            relayActuationCheck(authenticated, out);
            return;
        }
        if ("remoteAccessPowerRequest".equals(sample.optString("command"))
                || "remoteAccessBodyworkPowerRequest".equals(sample.optString("command"))) {
            relayPower(authenticated, out);
            return;
        }
        if ("remoteAccessKeyFobReceiverRequest".equals(sample.optString("command"))) {
            relayKeyFobReceiver(authenticated, out);
            return;
        }
        if ("remoteAccessKeyFobSearchRequest".equals(sample.optString("command"))) {
            relayKeyFobSearch(authenticated, out);
            return;
        }
        if ("remoteAccessKeyFobObservation".equals(sample.optString("command"))) {
            if (com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")) {
                synchronized (STATE) { rememberNonce(authenticated.nonce, authenticated.timestampMs); }
                HttpResponse.sendJson(out, new JSONObject().put("success", false).put("revoked", true)
                        .put("reason", "service_mode").toString());
                return;
            }
            relayKeyFob(authenticated, out);
            return;
        }
        if (!"remoteAccessObservation".equals(sample.optString("command")))
            throw new SecurityException("Invalid signal envelope");
        lastObservationRelayElapsedMs = SystemClock.elapsedRealtime();
        if (com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")) {
            synchronized (STATE) { rememberNonce(authenticated.nonce, authenticated.timestampMs); }
            HttpResponse.sendJson(out, new JSONObject().put("success", false).put("revoked", true)
                    .put("reason", "service_mode").toString());
            return;
        }
        long powerReadAt = -1;
        Integer observedPower = null;
        boolean poweredOption = false;
        boolean trackArrival = false;
        long preheatSession = 0L;
        boolean nonceRemembered = false;
        boolean readSwitchOffClosures = !DiLink5Platform.isSelected()
                && BluetoothConnectionEvidence.hasAny(sample)
                && Boolean.FALSE.equals(sample.opt("connected"));
        boolean switchOffDoorsClosed = false;
        if (DiLink5Platform.isSelected() || readSwitchOffClosures) {
            long closureStaleMs;
            JSONObject settingsAtRead;
            synchronized (STATE) {
                rememberNonce(authenticated.nonce, authenticated.timestampMs);
                nonceRemembered = true;
                refreshSettings();
                PhoneState phone = PHONES.get(
                        sample.optString("deviceAddress").toUpperCase(java.util.Locale.US));
                if (!effectiveConfig.optBoolean("enabled")
                        || sample.optLong("revision", -1) != effectiveConfig.optLong("revision")
                        || phone == null || !phone.profile.optBoolean("enabled")) {
                    HttpResponse.sendJson(out,
                            new JSONObject().put("success", false).put("revoked", true).toString());
                    return;
                }
                settingsAtRead = effectiveConfig;
                closureStaleMs = effectiveConfig.optLong("staleMs");
                poweredOption = effectiveConfig.optBoolean(RemoteAccessSettings.POWERED_PARKED)
                        && sealion7PoweredParkedSupported();
            }
            // Native car-service reads must not hold up the app's independent
            // power query, UI snapshots or settings revocation on STATE.
            powerReadAt = SystemClock.elapsedRealtime();
            observedPower = readVehiclePowerNow();
            trackArrival = settingsAtRead.optBoolean(Sealion7Preheat.SETTING) && Sealion7Preheat.selected();
            preheatSession = Sealion7Preheat.readSession(settingsAtRead, observedPower);
            if (readSwitchOffClosures && observedPower == 0)
                switchOffDoorsClosed = readSwitchOffClosures(sample, closureStaleMs);
        }
        // The movement gate is read outside STATE; the automation reuses the actuator's power reading.
        long motionObserved = SystemClock.elapsedRealtime();
        String movementBlockReason = readMovementBlockReason();
        String preheatMovementBlock = preheatSession > 0
                ? Sealion7Preheat.movementBlockReason(movementBlockReason) : null;
        JSONObject cabin = poweredOption ? sample.optJSONObject("poweredCabin") : null;
        String cabinAccess = cabin == null ? "unavailable" : cabin.optString("unavailable", "available");
        if (!"available".equals(cabinAccess)) cabin = null;
        DiLink5IgnitionEvidence.Sample ignition = null;
        int[] poweredDoors = null;
        long poweredEdge = lastEntryDoorEdgeElapsed;
        BydDataCollector.DiLink5LockEvidence lockEvidence = BydDataCollector.DiLink5LockEvidence.unknown();
        boolean driverPresenceVeto = false;
        if (cabin != null && Sealion7Preheat.permitsPoweredOrigin(preheatSession)
                && Integer.valueOf(1).equals(observedPower) && movementBlockReason == null
                && DrivingSafetyGuard.isDiLink5AccOnAndParked()) {
            ensureEntryDoorObserver();
            ignition = DiLink5IgnitionEvidence.read();
            if (entryDoorObserverRegistered && Boolean.TRUE.equals(ignition.accOn)) {
                lockEvidence = BydDataCollector.getInstance().readPoweredParkedLockEvidence();
                poweredEdge = lastEntryDoorEdgeElapsed;
                BydDataCollector collector = BydDataCollector.getInstance();
                poweredDoors = collector.poweredParkedDoors(cabin.optInt("area"));
                int[] belts = collector.readSeatbeltsNow();
                String diagnostic = "area=" + cabin.optInt("area") + " occupied=" + cabin.opt("occupied")
                        + " driverBelt=" + (belts == null || belts.length == 0 ? -1 : belts[0]);
                synchronized (STATE) {
                    if (!diagnostic.equals(lastPoweredSeatDiagnostic)) {
                        lastPoweredSeatDiagnostic = diagnostic;
                        com.overdrive.app.daemon.CameraDaemon.log("Proximity: powered seat " + diagnostic);
                    }
                }
                driverPresenceVeto = collector.readDriverOccupancyNow() == 1;
                if (poweredEdge != lastEntryDoorEdgeElapsed) poweredDoors = null;
            }
        }
        long visitId;
        boolean timedRelock, relockOwed;
        ProximityEvaluator.Snapshot evaluated;
        JSONObject settings;
        long actionObserved;
        String actionModeGeneration;
        boolean actionSatisfied;
        boolean startAction = true;
        boolean useApproach;
        int relayPower;
        synchronized (STATE) {
            if (!nonceRemembered) rememberNonce(authenticated.nonce, authenticated.timestampMs);
            refreshSettings();
            settings = new JSONObject(effectiveConfig.toString());
            PhoneState phone = PHONES.get(sample.optString("deviceAddress").toUpperCase(java.util.Locale.US));
            if (!settings.optBoolean("enabled") || sample.optLong("revision", -1) != settings.optLong("revision")
                    || phone == null || !phone.profile.optBoolean("enabled")) {
                HttpResponse.sendJson(out, new JSONObject().put("success", false).put("revoked", true).toString());
                return;
            }
            long now = SystemClock.elapsedRealtime();
            Object outerTime = sample.opt("observedAtElapsedMs");
            if (!(outerTime instanceof Byte || outerTime instanceof Short
                    || outerTime instanceof Integer || outerTime instanceof Long)) {
                revokePhoneSignal(phone, "invalid_observation", BluetoothConnectionEvidence.hasAny(sample));
                throw new IllegalArgumentException("Invalid observation timestamp");
            }
            long observed = ((Number) outerTime).longValue();
            if (!BluetoothProximityDecisionGuard.fresh(observed, now, settings.optLong("staleMs"))) {
                revokePhoneSignal(phone, "stale", BluetoothConnectionEvidence.hasAny(sample));
                throw new IllegalArgumentException("Observation is stale");
            }
            if (poweredOption && sample.optLong("observationSequence") > 0
                    && (!phone.sourceInstance.equals(sample.optString("instanceId"))
                            || sample.optLong("observationSequence") > phone.sourceSequence)) {
                boolean freshCabin = cabin != null && BluetoothProximityDecisionGuard.fresh(
                        cabin.optLong("readMs", -1), now, settings.optLong("staleMs"));
                boolean occupied = freshCabin && Boolean.TRUE.equals(cabin.opt("occupied"));
                boolean leftPark = freshCabin && Boolean.TRUE.equals(cabin.opt("leftPark"));
                String ignitionEnd = POWERED_RELOCK.ignitionEndReason(observedPower == null ? -1 : observedPower,
                        ignition == null ? null : ignition.accOn, ignition == null ? 0 : ignition.oldestEventNanos,
                        powerReadAt);
                if (ignitionEnd != null) {
                    for (PhoneState peer : PHONES.values()) peer.poweredVisit.endRelock(ignitionEnd);
                    POWERED_RELOCK.clear(ignitionEnd);
                    event("proximity", "power_off".equals(ignitionEnd)
                            ? "Powered relock supervision ended: vehicle powered off"
                            : "Powered relock supervision ended: ignition cycle changed");
                } else if (occupied || leftPark || "not_park".equals(movementBlockReason)) {
                    long readAt = occupied || leftPark ? cabin.optLong("readMs") : motionObserved;
                    if (!POWERED_RELOCK.observationPredatesReturn(readAt)) {
                        String reason = occupied ? "driver_occupied" : "left_park";
                        for (PhoneState peer : PHONES.values()) peer.poweredVisit.endRelock(reason);
                        POWERED_RELOCK.clear(reason); // also covers a removed phone
                    }
                } else {
                    if (phone.poweredVisit.observeLock(lockEvidence.state == BydDataCollector.DOOR_STATE_LOCK,
                            lockEvidence.state == BydDataCollector.DOOR_STATE_UNLOCK,
                            phone.ownedUnlockEdge != BydDataCollector.getInstance().lastUnlockEdgeElapsedMs(),
                            lockEvidence.observedAtElapsedMs, now, cabin, ignition == null ? 0 : ignition.newestEventNanos,
                            settings.optLong("staleMs"))) {
                        phone.poweredEvaluator.reset();
                        phone.satisfiedEpisodeId = 0;
                    }
                    POWERED_RELOCK.observeDoors(lastEntryDoorEdgeElapsed, poweredDoors);
                }
            }
            boolean nativeProof = BluetoothConnectionEvidence.hasAny(sample);
            BluetoothConnectionEvidence proof = null;
            String modeGeneration = activeModeGeneration();
            JSONObject reportedRuntime = sample.optJSONObject("runtime");
            boolean connected = sample.optBoolean("connected");
            boolean healthyNativeProof = false;
            if (nativeProof) {
                try {
                    proof = BluetoothConnectionEvidence.parse(sample);
                } catch (IllegalArgumentException malformed) {
                    revokePhoneSignal(phone, "connection_proof_unavailable", true);
                    throw new IllegalArgumentException("Invalid native connection proof");
                }
                healthyNativeProof = proof.healthyAt(now, settings.optLong("staleMs"))
                        && proof.healthyAt(observed, settings.optLong("staleMs"))
                        && modeGeneration != null && modeGeneration.equals(proof.modeGeneration)
                        && sample.opt("connected") instanceof Boolean
                        && connected == (proof.state == BluetoothConnectionEvidence.State.CONNECTED)
                        && reportedRuntime != null && Boolean.TRUE.equals(reportedRuntime.opt("active"));
                if (!healthyNativeProof) {
                    revokePhoneSignal(phone, "connection_proof_unavailable", true);
                    connected = false;
                }
            }
            String instance = sample.getString("instanceId");
            long serial = sample.getLong("observationSequence");
            // Reset ONLY the independent automation evidence when a new source cannot
            // use the existing one-shot adoption window. Leave the frozen actuator
            // adoption block below byte-identical for the multi-phone contract.
            if (!instance.equals(phone.sourceInstance)
                    && !(phone.adoptInstanceUntilElapsedMs >= 0
                            && now <= phone.adoptInstanceUntilElapsedMs && !phone.sourceInstance.isEmpty())) {
                AutomationPhoneEvidence automation = AUTOMATION_PHONES.get(phone);
                if (automation != null) automation.discard("source_changed");
                if (com.overdrive.app.remoteaccess.ProximityAutomationState.moving(movementBlockReason)) {
                    PROXIMITY_AUTOMATION.holdWhileMoving();
                } else {
                    // Requalify like a stop after driving; a restart must not publish Unknown then Near.
                    PROXIMITY_AUTOMATION.forgetVisit();
                    lastAutomationMovementAt = now;
                }
            }
            if (!instance.equals(phone.sourceInstance)) {
                if (!adoptSourceInstance(phone, now) || requireAwayBeforeDisconnect) {
                    phone.evaluator.reset();
                    phone.calibration.clear();
                    phone.satisfiedEpisodeId = 0;
                }
                phone.preheatArrival.resetEvidence();
                phone.poweredVisit.reset("collector_changed");
                phone.poweredEvaluator.reset();
                phone.poweredProofMs = -1;
                phone.sourceInstance = instance;
                phone.sourceSequence = 0;
            }
            if (serial <= 0 || serial <= phone.sourceSequence)
                throw new IllegalArgumentException("Observation was already consumed");
            phone.sourceSequence = serial;
            Integer raw = null;
            Object number = sample.opt("rawRssi");
            if (number instanceof Number) {
                double value = ((Number) number).doubleValue();
                if (Double.isFinite(value) && value == Math.rint(value) && value >= -127 && value <= 20) raw = (int) value;
            }
            // A powered visit owns its return-unlock and relock evidence.
            int power = observedPower == null ? readVehiclePowerNow() : observedPower;
            AutomationMotion motion = new AutomationMotion(motionObserved, power, movementBlockReason);
            phone.preheatSession = preheatSession;
            boolean vehicleOnOnly = UnifiedConfigManager.isVehicleOnOnlyMode();
            boolean bluetoothKeepAlive = UnifiedConfigManager.isBluetoothKeepAliveEnabled();
            boolean parkedEligible = com.overdrive.app.remoteaccess.ProximityPowerPolicy
                    .vehicleEligible(power, vehicleOnOnly, bluetoothKeepAlive);
            boolean eligible = Sealion7Preheat.phoneEligible(power, preheatSession, healthyNativeProof,
                    preheatSession > 0 ? preheatMovementBlock : movementBlockReason, settings.optBoolean("unlockEnabled"))
                    && !vehicleOnOnly
                    && bluetoothKeepAlive;
            // A router-confirmed remote preconditioning session turns the car
            // on: the actuator evaluator may still accept an arrival, unlock
            // only, and only while that session runs on a parked, empty car
            // with no door opened since it started (see AcParkedProximity).
            // Switch-off carries below keep the strict value.
            boolean preconditioningUnlock = preheatSession <= 0
                    && com.overdrive.app.remoteaccess.AcParkedProximity.allowsUnlock(power);
            // #2099: a brief unknown power reading after a confirmed OFF pauses
            // the decision instead of clearing the phone's proximity evidence;
            // the next fresh confirmed OFF reading revalidates it. No action is
            // attempted while the reading is unknown, and the dispatch guard
            // below re-reads power before any command.
            if (power == 0) lastConfirmedOffElapsed = now;
            else if (power != com.overdrive.app.remoteaccess.ProximityPowerPolicy.UNKNOWN_POWER)
                lastConfirmedOffElapsed = -1;
            boolean trackingEligible = preheatSession <= 0 && com.overdrive.app.remoteaccess.ProximityPowerPolicy
                    .tracksEvidence(power, vehicleOnOnly, bluetoothKeepAlive,
                            preconditioningUnlock,
                            lastConfirmedOffElapsed < 0 ? -1 : now - lastConfirmedOffElapsed);
            com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry switchOff =
                    nativeProof && !DiLink5Platform.isSelected() ? SWITCH_OFF_CARRY.computeIfAbsent(phone,
                            ignored -> new com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry()) : null;
            if (switchOff != null) {
                boolean restoreHistory = observeSwitchOff(switchOff, sample, proof, healthyNativeProof,
                        connected, power, eligible, observed, now, phone.sourceInstance,
                        modeGeneration, settings.optLong("revision"), settings.optLong("staleMs"),
                        switchOffDoorsClosed);
                if (switchOff.takeHistoryRevocation()) {
                    phone.evaluator.reset();
                    // Switch-off carry revocation only affects the actuator; the Bluetooth
                    // automation evaluator has an independent accepted-observation lease.
                    phone.calibration.clear();
                    phone.satisfiedEpisodeId = 0;
                }
                if (restoreHistory)
                    phone.evaluator.adoptConnectionHistory(phone.profile.getString("address"));
            }
            com.overdrive.app.remoteaccess.SwitchOffNearCarry switchOffNear = DiLink5Platform.isSelected() ? null
                    : SWITCH_OFF_NEAR.computeIfAbsent(phone,
                            ignored -> new com.overdrive.app.remoteaccess.SwitchOffNearCarry());
            if (switchOffNear != null && switchOffNear.observe(observed, power, eligible, connected, raw,
                    phone.evaluator.nearThreshold(), settings.optLong("revision")))
                phone.evaluator.adoptNearVisit(phone.profile.getString("address"));
            if (poweredOption && (power != 1 || movementBlockReason != null
                    || !Sealion7Preheat.permitsPoweredOrigin(preheatSession))) {
                for (PhoneState peer : PHONES.values()) {
                    if (peer == phone) continue;
                    if (peer.poweredVisitId != 0) revokePhoneSignal(peer, "vehicle_ineligible", true);
                    else peer.poweredVisit.reset("vehicle_ineligible");
                }
            }
            poweredCabinAccess = cabinAccess;
            if (phone.poweredProofMs >= 0 && !BluetoothProximityDecisionGuard.fresh(
                    phone.poweredProofMs, now, settings.optLong("staleMs"))) {
                phone.poweredVisit.reset("stale_connection_proof");
                phone.poweredEvaluator.reset();
                phone.poweredDisconnectedSince = -1;
            }
            boolean poweredInputs = poweredOption && Sealion7Preheat.permitsPoweredOrigin(preheatSession)
                    && power == 1 && healthyNativeProof
                    && proof.observedAtElapsedMs > phone.poweredProofMs && (!connected || raw != null)
                    && !UnifiedConfigManager.isVehicleOnOnlyMode() && UnifiedConfigManager.isBluetoothKeepAliveEnabled();
            if (poweredInputs && ignition != null && (!driverPresenceVeto || cabin.optBoolean("occupied")) && poweredDoors != null
                    && lockEvidence.known()) {
                visitId = phone.poweredVisit.observe(cabin, poweredDoors, poweredEdge, ignition.newestEventNanos,
                        ignition.hasCurrentDriverInput(), now, settings.optLong("staleMs"));
            } else {
                String reason = !poweredOption ? "option_unavailable" : power != 1 ? "power_unavailable"
                        : !healthyNativeProof ? "connection_proof_unavailable"
                        : connected && raw == null ? "missing_rssi" : !poweredInputs ? "proximity_inputs_unavailable"
                        : movementBlockReason != null ? movementBlockReason : ignition == null ? "ignition_or_cabin_unavailable"
                        : poweredDoors == null ? "doors_unknown_or_edge" : driverPresenceVeto ? "driver_presence_veto"
                        : "lock_unknown";
                phone.poweredVisit.reset(reason);
                visitId = 0;
            }
            phone.poweredProofMs = healthyNativeProof ? proof.observedAtElapsedMs : -1;
            if (visitId != phone.poweredVisitId) {
                phone.poweredEvaluator.reset();
                phone.satisfiedEpisodeId = 0;
            }
            phone.poweredVisitId = visitId;
            relockOwed = phone.poweredVisit.owesRelock();
            ProximityEvaluator.Snapshot poweredReading = null;
            if (poweredInputs) {
                poweredReading = phone.poweredEvaluator.observe(phone.profile.getString("address"), raw,
                        observed, connected, true, proof);
            } else {
                phone.poweredEvaluator.reset();
            }
            phone.poweredPeerAway = poweredReading != null && poweredReading.departureEligible;
            if (connected) phone.lastPoweredConnection = observed;
            if (!poweredInputs || connected) phone.poweredDisconnectedSince = -1;
            else if (phone.poweredDisconnectedSince < 0) phone.poweredDisconnectedSince = proof.observedAtElapsedMs;
            String address = phone.profile.getString("address");
            ProximityEvaluator.Snapshot approach = trackArrival ? phone.preheatArrival.observe(address,
                    raw, observed, connected, healthyNativeProof ? proof : null) : null;
            boolean ordinaryEligible = trackingEligible;
            useApproach = visitId == 0 && approach != null && (!ordinaryEligible || approach.arrivalCandidate);
            if (useApproach != phone.usingPreheatArrival) {
                // Departure and strict arrival use independent episode counters.
                phone.satisfiedEpisodeId = 0;
                phone.usingPreheatArrival = useApproach;
            }
            if (visitId != 0) {
                phone.evaluator.reset();
                evaluated = poweredReading;
                phone.poweredVisit.signal(evaluated);
            } else {
                // Keep the ordinary departure evaluator running on its original OFF inputs.
                if (nativeProof && DiLink5Platform.isSelected()) {
                    evaluated = phone.switchOffVisit.observe(phone.evaluator, address,
                            raw, observed, power, parkedEligible, trackingEligible, connected,
                            healthyNativeProof ? proof : null, modeGeneration, settings.optLong("revision"));
                } else {
                    evaluated = nativeProof
                            ? phone.evaluator.observe(address, raw, observed,
                                    connected, trackingEligible, healthyNativeProof ? proof : null)
                            : phone.evaluator.observe(address, raw, observed,
                                    connected, trackingEligible);
                }
                if (useApproach) {
                    evaluated = approach;
                    startAction = PreheatArrival.canStart(approach, eligible, preheatSession, observed, proof);
                } else if (trackArrival) {
                    evaluated = evaluated.withoutArrival();
                }
            }
            AutomationPhoneEvidence automation = automationPhoneLocked(phone);
            if (automation.lastAcceptedElapsedMs >= 0 && !BluetoothProximityDecisionGuard.fresh(
                    automation.lastAcceptedElapsedMs, now, settings.optLong("staleMs"))) {
                automation.discard("stale");
                PROXIMITY_AUTOMATION.forgetVisit();
            }
            ProximityEvaluator.Snapshot automationReading = nativeProof
                    ? automation.evaluator.observe(phone.profile.getString("address"), raw, observed,
                            connected, true, healthyNativeProof ? proof : null)
                    : automation.evaluator.observe(phone.profile.getString("address"), raw, observed,
                            connected, true);
            if (switchOff != null) {
                switchOff.evaluated(evaluated.event == ProximityEvaluator.Event.DEPARTURE, evaluated.reason);
                logSwitchOff(phone, switchOff, sample, observed);
            }
            if (switchOffNear != null) {
                switchOffNear.evaluated(evaluated.event == ProximityEvaluator.Event.DEPARTURE);
                logSwitchOffNear(phone, switchOffNear, observed);
            }
            if (!evaluated.state.name().equals(phone.signal.optString("state")))
                phone.stateSequence = serial;
            // Absence evidence keeps its native lease; HTTP delivery cannot renew it.
            long signalObserved = nativeProof && evaluated.rawRssi == null
                    ? evaluated.freshnessMs < 0 ? -1 : observed - evaluated.freshnessMs
                    : evaluated.rawRssi == null ? -1 : observed;
            phone.activeModeGeneration = modeGeneration;
            actionSatisfied = evaluated.episodeId > 0 && phone.satisfiedEpisodeId == evaluated.episodeId
                    && phone.satisfiedPreheatSession == Math.max(0, preheatSession);
            timedRelock = visitId != 0 && !evaluated.lockCandidate && phone.poweredVisit.noEntryRelockDue(
                    visitId, lastEntryDoorEdgeElapsed, now, settings.optLong("staleMs"),
                    RemoteAccessSettings.relockGraceMs(settings));
            actionObserved = timedRelock ? proof.observedAtElapsedMs : signalObserved;
            actionModeGeneration = modeGeneration;
            phone.signal = snapshotJson(evaluated)
                    .put("connected", connected).put("timestampMs", System.currentTimeMillis())
                    .put("observedAtElapsedMs", signalObserved)
                    .put("ageMs", signalObserved < 0 ? JSONObject.NULL : now - signalObserved)
                    .put("actionSatisfied", actionSatisfied)
                    .put("deviceName", phone.profile.getString("name"));
            // The actuator snapshot is ineligible with power on and cannot supply an
            // absence timestamp for this independent read-only evaluation.
            long automationObserved = nativeProof && automationReading.rawRssi == null
                    ? automationReading.freshnessMs < 0 ? -1 : observed - automationReading.freshnessMs
                    : automationReading.rawRssi == null ? -1 : observed;
            automation.signal = snapshotJson(automationReading)
                    .put("connected", connected).put("observedAtElapsedMs", automationObserved);
            automation.lastAcceptedElapsedMs = observed;
            if (nativeProof) {
                automation.signal.put("connectionReadKnown", proof.connectionReadKnown)
                        .put("connectionState", proof.state.name().toLowerCase(java.util.Locale.US))
                        .put("radioReadKnown", proof.radioReadKnown)
                        .put("connectionObservedAtElapsedMs", proof.observedAtElapsedMs)
                        .put("connectionModeGeneration", proof.modeGeneration)
                        .put("modeGeneration", modeGeneration == null ? JSONObject.NULL : modeGeneration);
                phone.signal.put("connectionReadKnown", proof.connectionReadKnown)
                        .put("connectionState", proof.state.name().toLowerCase(java.util.Locale.US))
                        .put("radioReadKnown", proof.radioReadKnown)
                        .put("connectionObservedAtElapsedMs", proof.observedAtElapsedMs)
                        .put("connectionModeGeneration", proof.modeGeneration)
                        .put("modeGeneration", modeGeneration == null ? JSONObject.NULL : modeGeneration);
            } else {
                // Legacy RSSI remains compatible and has no native absence authority.
                phone.signal.remove("connectionKnown");
                phone.signal.remove("radioOn");
            }
            JSONObject reconnect = sample.optJSONObject("reconnect");
            if (reconnect != null) {
                // The native failure text is for the daemon log only, never the status API.
                JSONObject stored = new JSONObject(reconnect.toString());
                stored.remove("errorDetail");
                phone.signal.put("reconnect", stored);
            }
            JSONObject parkedAudio = sample.optJSONObject("parkedAudio");
            if (parkedAudio != null) phone.signal.put("parkedAudio", new JSONObject(parkedAudio.toString()));
            if (evaluated.rawRssi == null || !connected) {
                if ("missing_signal".equals(evaluated.reason)
                        || !nativeProof && "disconnected".equals(evaluated.reason))
                    phone.signal.put("reason", sample.optString("reason", evaluated.reason));
                phone.calibration.clear();
            } else {
                phone.calibration.add(new long[]{observed, evaluated.rawRssi});
                pruneCalibration(phone, now);
            }
            runtime = reportedRuntime == null ? new JSONObject() : new JSONObject(reportedRuntime.toString());
            lastObservationElapsed = observed;
            lastObservedPreheat = preheatSession > 0 && eligible;
            lastObservedPower = power;
            relayPower = power;
            notePhoneObservation(phone, sample, observed, proof, healthyNativeProof, evaluated);
            if (connected && !(automationReading.state == ProximityEvaluator.State.AWAY
                    && automationReading.departureEligible))
                automation.lastNearEvidenceElapsedMs = observed;
            AUTOMATION_MOTION = motion;
            updateProximityAutomationLocked(now);
            logPhoneDiagnostic(phone, sample, evaluated, eligible, power, now);
            if (nativeProof && requireAwayBeforeDisconnect)
                logWalk(phone, sample, evaluated, healthyNativeProof ? connected : null, raw, power, observed);
            changed();
        }
        POWERED_RELOCK.flush(STATE);
        publishProximityAutomation();
        // The safe-zone decision is computed in this camera-daemon process, which
        // owns the loaded geometry and the confirmed-lock latch. AccSentryDaemon's
        // watchdog must never infer it from its own process-local static state.
        // Only the opted-in option, or latch state still to clear, computes a directive;
        // everyone else gets the unchanged reply.
        boolean safeZoneReply = settings.optBoolean("parkedBluetoothSafeZoneEnabled")
                || parkedBluetoothLockConfirmed || parkedBluetoothSafeZoneDisableDirective
                || parkedBluetoothExplicitOnOverride;
        boolean safeZoneBluetoothDisable = safeZoneReply && computeParkedBluetoothSafeZoneDisable(relayPower);
        long safeZoneBluetoothDirectiveAtElapsedMs = SystemClock.elapsedRealtime();
        if (safeZoneReply) synchronized (STATE) {
            parkedBluetoothSafeZoneDisableDirective = safeZoneBluetoothDisable;
            parkedBluetoothSafeZoneDirectiveAtElapsedMs = safeZoneBluetoothDirectiveAtElapsedMs;
        }
        // Release the collector before readback. Confirmation must not delay
        // sampling beyond its freshness window. Reuse this existing HTTP worker.
        JSONObject reply = new JSONObject().put("success", true);
        if (visitId != 0 || relockOwed) reply.put("poweredVisitActive", true);
        JSONObject attempt = sample.optJSONObject("reconnect");
        if (trackArrival && PreheatArrival.watchConnection(preheatSession, settings.optBoolean("unlockEnabled"),
                sample.optBoolean("connected"), attempt == null ? "" : attempt.optString("reason"))) {
            reply.put("watchPreheatConnection", true);
        }
        if (safeZoneReply) reply.put("safeZoneBluetoothDisable", safeZoneBluetoothDisable)
                .put("safeZoneBluetoothDirectiveAtElapsedMs", safeZoneBluetoothDirectiveAtElapsedMs);
        HttpResponse.sendJson(out, reply.toString());
        if (com.overdrive.app.remoteaccess.ProximityPowerPolicy.permitsActionAttempt(relayPower)
                && startAction && Sealion7Preheat.permitsCandidate(visitId, preheatSession, evaluated.arrivalCandidate)
                && (timedRelock || !actionSatisfied && (evaluated.arrivalCandidate || evaluated.lockCandidate
                || evaluated.event != ProximityEvaluator.Event.NONE))) {
            try {
                perform(evaluated, settings, actionObserved, sample.getString("instanceId"),
                        sample.getLong("observationSequence"), actionModeGeneration, visitId, preheatSession, timedRelock, useApproach);
            } catch (Exception failed) {
                recordAction(!timedRelock && (evaluated.arrivalCandidate || evaluated.event == ProximityEvaluator.Event.ARRIVAL) ? "unlock" : "lock",
                        "failed", "Local action interrupted or unavailable");
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * App callers may lack the shell daemon's fresh ignition/bodywork read.
     * Return a signed current observation through the local authenticated lane.
     * This handler never calls the app bridge or starts a monitoring worker.
     */
    private static void relayPower(RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated,
                                   OutputStream out) throws Exception {
        JSONObject request = authenticated.request;
        String requestId = request.getString("requestId");
        String generation = request.getString("modeGeneration");
        long revision = request.getLong("revision");
        boolean bodywork = "remoteAccessBodyworkPowerRequest".equals(request.opt("command"));
        if (requestId.isEmpty() || requestId.length() > 128
                || generation.isEmpty() || generation.length() > 1024)
            throw new IllegalArgumentException("Invalid power observation scope");
        boolean valid;
        synchronized (STATE) {
            rememberNonce(authenticated.nonce, authenticated.timestampMs);
            refreshSettings();
            valid = powerObservationModeMatches(bodywork)
                    && DiLink5Platform.matchesActiveModeGeneration(generation)
                    && config.optLong("revision") == revision;
        }
        // Stamp before probing so transport/probe delays count against freshness.
        // Do not hold STATE across a car_service read or app-process roundtrip.
        long observed = SystemClock.elapsedRealtime();
        int power = valid ? readVehiclePowerNow() : BydVehicleData.UNAVAILABLE;
        synchronized (STATE) {
            refreshSettings();
            valid = valid && powerObservationModeMatches(bodywork)
                    && DiLink5Platform.matchesActiveModeGeneration(generation)
                    && config.optLong("revision") == revision;
        }
        if (!valid) power = BydVehicleData.UNAVAILABLE;
        int driverLock = valid && bodywork && (com.overdrive.app.camera.DiLink100Platform.isByd100f()
                || com.overdrive.app.remoteaccess.KeyFobD50fExperiment.active()) ? readDriverLockNow() : -1;
        JSONObject response = new JSONObject().put("success", valid)
                .put("command", bodywork ? "remoteAccessBodyworkPowerResponse"
                        : "remoteAccessPowerResponse").put("requestId", requestId)
                .put("modeGeneration", generation).put("revision", revision)
                .put("power", power).put("observedAtElapsedMs", observed);
        if (valid && !bodywork && power != 0 && Sealion7Preheat.collectorWanted(RemoteAccessSettings.read()))
            response.put("preheatReconnect", true);
        if (driverLock != -1) response.put("driverLock", driverLock);
        HttpResponse.sendJson(out, RemoteDevViewBridgeAuth.sign(response));
    }

    /** Driver door lock (1 unlocked, 2 locked) for app processes the BYD service refuses. */
    private static int readDriverLockNow() {
        try {
            Object manager = com.overdrive.app.daemon.CameraDaemon.getAppContext().getSystemService("auto");
            int feature = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds")
                    .getField("OTA_LF_DOOR_LOCK").getInt(null);
            Object value = manager.getClass().getMethod("getInt", int.class, int.class)
                    .invoke(manager, 1032, feature);
            return value instanceof Integer && ((Integer) value == 1 || (Integer) value == 2)
                    ? (Integer) value : -1;
        } catch (Throwable unavailable) {
            return -1;
        }
    }

    /**
     * BYD100F delivers CAN 384 only to the shell daemon, so the app's fob worker
     * leases this daemon receiver. Releasing is always allowed; renewing needs live consent.
     */
    private static void relayKeyFobReceiver(RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated,
                                            OutputStream out) throws Exception {
        JSONObject request = authenticated.request;
        String requestId = request.getString("requestId");
        long revision = request.getLong("revision");
        boolean wanted = request.getBoolean("wanted");
        if (requestId.isEmpty() || requestId.length() > 128)
            throw new IllegalArgumentException("Invalid key fob receiver request");
        boolean allowed;
        synchronized (STATE) {
            rememberNonce(authenticated.nonce, authenticated.timestampMs);
            refreshSettings();
            allowed = effectiveConfig.optBoolean("enabled") && effectiveConfig.optBoolean("keyFobEnabled")
                    && effectiveConfig.optLong("revision") == revision
                    && !com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")
                    && (com.overdrive.app.camera.DiLink100Platform.isByd100f() || com.overdrive.app.remoteaccess.KeyFobD50fExperiment.active());
        }
        // The BYD registration runs outside STATE, like every other SDK call here.
        JSONObject receiver = com.overdrive.app.remoteaccess.KeyFobDaemonReceiver.renew(
                com.overdrive.app.daemon.CameraDaemon.getAppContext(), wanted && allowed,
                request.optLong("receiverGeneration", -1L), request.optLong("afterSequence", 0L));
        if (com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()) {
            String line = com.overdrive.app.remoteaccess.KeyFobD50fExperiment.receiverState(wanted, allowed, receiver);
            if (D50F_RECEIVER_LOG.changed(line))
                com.overdrive.app.daemon.CameraDaemon.log(com.overdrive.app.remoteaccess.KeyFobD50fExperiment.LOG_PREFIX + line);
        }
        JSONObject response = new JSONObject().put("success", allowed || !wanted)
                .put("command", "remoteAccessKeyFobReceiverResponse").put("requestId", requestId)
                .put("revision", revision).put("receiver", receiver)
                .put("observedAtElapsedMs", SystemClock.elapsedRealtime());
        HttpResponse.sendJson(out, RemoteDevViewBridgeAuth.sign(response));
    }

    /**
     * BYD100F refuses the instrument key search to the app UID, so the app's fob worker
     * ticks this daemon-side search. Stopping is always allowed; searching needs live lock consent.
     */
    private static void relayKeyFobSearch(RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated,
                                          OutputStream out) throws Exception {
        JSONObject request = authenticated.request;
        String requestId = request.getString("requestId");
        long revision = request.getLong("revision");
        boolean wanted = request.getBoolean("allowed");
        long intervalMs = request.getLong("intervalMs");
        if (requestId.isEmpty() || requestId.length() > 128
                || (intervalMs != KeyFobPresenceEvaluator.POLL_INTERVAL_MS
                    && intervalMs != KeyFobPresenceEvaluator.FAST_POLL_INTERVAL_MS))
            throw new IllegalArgumentException("Invalid key fob search request");
        boolean allowed;
        synchronized (STATE) {
            rememberNonce(authenticated.nonce, authenticated.timestampMs);
            refreshSettings();
            allowed = effectiveConfig.optBoolean("enabled") && effectiveConfig.optBoolean("keyFobEnabled")
                    && effectiveConfig.optBoolean("keyFobLockEnabled")
                    && effectiveConfig.optLong("revision") == revision
                    && !com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")
                    && (com.overdrive.app.camera.DiLink100Platform.isByd100f() || com.overdrive.app.remoteaccess.KeyFobD50fExperiment.active());
        }
        // The BYD search runs outside STATE, like every other SDK call here.
        JSONObject search = com.overdrive.app.remoteaccess.KeyFobDaemonSearch.tick(
                com.overdrive.app.daemon.CameraDaemon.getAppContext(), wanted && allowed,
                request.optBoolean("parkedLocked"), intervalMs);
        if (com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()) {
            String line = com.overdrive.app.remoteaccess.KeyFobD50fExperiment.searchState(wanted, allowed, search);
            if (D50F_SEARCH_LOG.changed(line))
                com.overdrive.app.daemon.CameraDaemon.log(com.overdrive.app.remoteaccess.KeyFobD50fExperiment.LOG_PREFIX + line);
        }
        JSONObject response = new JSONObject().put("success", allowed || !wanted)
                .put("command", "remoteAccessKeyFobSearchResponse").put("requestId", requestId)
                .put("revision", revision).put("search", search)
                .put("observedAtElapsedMs", SystemClock.elapsedRealtime());
        HttpResponse.sendJson(out, RemoteDevViewBridgeAuth.sign(response));
    }

    private static boolean powerObservationModeMatches(boolean bodywork) {
        return bodywork ? !DiLink5Platform.isSelected()
                && android.os.Build.VERSION.SDK_INT >= 31 && android.os.Build.VERSION.SDK_INT <= 34
                : DiLink5Platform.isSelected();
    }

    /** The app calls while ACTION awaits its result. Powered visits recheck vehicle inputs outside STATE. */
    private static void relayActuationCheck(
            RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated, OutputStream out) throws Exception {
        JSONObject request = authenticated.request;
        com.overdrive.app.remoteaccess.DiLink5ProximityCommandGuard.Scope scope =
                com.overdrive.app.remoteaccess.DiLink5ProximityCommandGuard.Scope.parse(request.toString());
        String requestId = request.getString("requestId");
        if (requestId.isEmpty() || requestId.length() > 128)
            throw new IllegalArgumentException("Invalid actuation check");
        // Case (C) re-validation input (LOW-4): the current ledger evidence, read BEFORE STATE so the
        // lock order stays STATE -> diLink5IngressLock -> ledger. Memory only; nothing is spawned.
        boolean carsvcScope = scope.gateRailOrNull() == DiLink5LockRail.CARSVC;
        BydDataCollector.DiLink5LockEvidence carsvcEvidence =
                carsvcScope ? BydDataCollector.getInstance().readDiLink5GateDoorLockEvidence() : null;
        PendingActuation captured = pendingActuation;
        JSONObject live = RemoteAccessSettings.read();
        boolean sameScope = captured != null && captured.scope.token.equals(scope.token)
                && captured.scope.preheat == scope.preheat && captured.scope.poweredParked() == scope.poweredParked();
        boolean vehicleCurrent = sameScope && (!scope.preheat || Sealion7Preheat.localAuthorized())
                && ((!scope.preheat && !scope.poweredParked() && !live.optBoolean(Sealion7Preheat.SETTING))
                        || captured.decision.vehicleEligible(live));
        boolean poweredSafe = false;
        if (vehicleCurrent && scope.poweredParked()) {
            JSONObject cabin = request.optJSONObject("poweredCabin");
            long edge = lastEntryDoorEdgeElapsed;
            int[] doors = cabin == null ? null : BydDataCollector.getInstance().poweredParkedDoors(cabin.optInt("area"));
            synchronized (STATE) {
                if (edge != lastEntryDoorEdgeElapsed) doors = null;
                POWERED_RELOCK.observeDoors(lastEntryDoorEdgeElapsed, doors);
            }
            poweredSafe = doors != null && doors.length >= 6 && DiLink5GateActuationPolicy.doorBlockReason(doors) == null
                    && BydDataCollector.getInstance().readDriverOccupancyNow() != 1;
        }
        boolean allowed = false;
        long observed = SystemClock.elapsedRealtime();
        synchronized (STATE) {
            rememberNonce(authenticated.nonce, authenticated.timestampMs);
            refreshSettings();
            PendingActuation pending = pendingActuation;
            allowed = pending != null && pending.scope.token.equals(scope.token)
                    && pending == captured && vehicleCurrent
                    && (!scope.poweredParked() || (poweredSafe
                            && pending.decision.cabinStillCurrent(request.optJSONObject("poweredCabin"))))
                    && pending.scope.action.equals(scope.action)
                    && pending.scope.revision == scope.revision
                    && pending.scope.expiresAt == scope.expiresAt
                    && pending.scope.modeGeneration.equals(scope.modeGeneration)
                    && scope.locallyCurrent() && pending.decision.validForDelayedActuation()
                    && (!carsvcScope || DiLink5GateActuationPolicy.carsvcEvidenceAllowsWrite(
                            carsvcEvidence, scope, SystemClock.elapsedRealtime()));
            if (com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")) allowed = false;
            if (allowed && scope.poweredParked()) {
                allowed = pending.decision.beginPoweredWrite(scope.expiresAt);
                observed = SystemClock.elapsedRealtime();
            }
        }
        if (allowed && scope.poweredParked() && "unlock".equals(scope.action)) {
            allowed = false;
            try {
                POWERED_RELOCK.flush(STATE);
                JSONObject cabin = request.optJSONObject("poweredCabin");
                BydDataCollector collector = BydDataCollector.getInstance();
                long edge = lastEntryDoorEdgeElapsed;
                int[] doors = collector.poweredParkedDoors(cabin.optInt("area"));
                BydDataCollector.DiLink5LockEvidence latestLock = carsvcScope
                        ? collector.readDiLink5GateDoorLockEvidence() : null;
                boolean stillSafe = doors != null && doors.length >= 6
                        && DiLink5GateActuationPolicy.doorBlockReason(doors) == null
                        && collector.readDriverOccupancyNow() != 1
                        && captured.decision.vehicleEligible(RemoteAccessSettings.read());
                synchronized (STATE) {
                    refreshSettings();
                    allowed = stillSafe && pendingActuation == captured && edge == lastEntryDoorEdgeElapsed
                            && (!carsvcScope || DiLink5GateActuationPolicy.carsvcEvidenceAllowsWrite(
                                    latestLock, scope, SystemClock.elapsedRealtime()))
                            && POWERED_RELOCK.reserved(captured.decision)
                            && captured.decision.cabinStillCurrent(cabin)
                            && captured.decision.validForDelayedActuation()
                            && !com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")
                            && scope.locallyCurrent();
                    observed = SystemClock.elapsedRealtime();
                }
            } finally {
                if (!allowed) {
                    synchronized (STATE) {
                        POWERED_RELOCK.cancelReservation(captured.decision);
                        captured.decision.discardUnconfirmedPoweredWrite();
                    }
                    POWERED_RELOCK.flush(STATE);
                }
            }
        }
        JSONObject response = scope.toJson().put("command", "remoteAccessActuationResponse")
                .put("requestId", requestId).put("allowed", allowed)
                .put("observedAtElapsedMs", observed);
        HttpResponse.sendJson(out, RemoteDevViewBridgeAuth.sign(response));
    }

    private static void relayKeyFob(RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated,
                                   OutputStream out) throws Exception {
        KeyFobEventEvaluator.Observation observation;
        KeyFobPresenceEvaluator.Observation presenceObservation;
        if (com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()) {
            String line = com.overdrive.app.remoteaccess.KeyFobD50fExperiment.appState(authenticated.request);
            if (D50F_APP_LOG.changed(line))
                com.overdrive.app.daemon.CameraDaemon.log(com.overdrive.app.remoteaccess.KeyFobD50fExperiment.LOG_PREFIX + line);
        }
        try {
            observation = KeyFobEventEvaluator.Observation.parse(authenticated.request);
            presenceObservation = KeyFobPresenceEvaluator.Observation.parse(authenticated.request, observation);
        } catch (IllegalArgumentException rejected) {
            synchronized (STATE) {
                refreshSettings();
                keyFobPresence.invalidate("invalid_presence_observation");
                KEY_FOB_AUTOMATION.bind(keyFob, effectiveConfig.optLong("revision"));
                KEY_FOB_AUTOMATION.clear();
            }
            publishKeyFobAutomation();
            logKeyFobRejected(rejected);
            throw rejected;
        }
        KeyFobEventEvaluator.Snapshot evaluated;
        KeyFobPresenceEvaluator.Snapshot presence;
        JSONObject settings;
        // B5: door and lid edges release the key search's entry hold after a parked unlock.
        ensureEntryDoorObserver();
        boolean accepted = false;
        try {
            synchronized (STATE) {
                rememberNonce(authenticated.nonce, authenticated.timestampMs);
                refreshSettings();
                KEY_FOB_AUTOMATION.bind(keyFob, effectiveConfig.optLong("revision"));
                settings = new JSONObject(effectiveConfig.toString());
                if (!settings.optBoolean("enabled") || !settings.optBoolean("keyFobEnabled")
                        || observation.revision != settings.optLong("revision")) {
                    logKeyFobDiagnostic(observation, null, settings, "revoked");
                    HttpResponse.sendJson(out, new JSONObject().put("success", false).put("revoked", true).toString());
                    return;
                }
                try {
                    evaluated = keyFob.observe(observation, SystemClock.elapsedRealtime(),
                            !UnifiedConfigManager.isVehicleOnOnlyMode());
                    // Without edge observation no door counts as used: only the hold's time limit ends it.
                    presence = keyFobPresence.observe(presenceObservation, SystemClock.elapsedRealtime(),
                            settings.optBoolean("keyFobLockEnabled") && !UnifiedConfigManager.isVehicleOnOnlyMode(),
                            entryDoorObserverRegistered ? lastEntryDoorEdgeElapsed : -1L);
                    if (settings.optBoolean("keyFobLockEnabled")
                            && hasFreshKeyFobApproach(SystemClock.elapsedRealtime())) {
                        keyFobPresence.vetoFreshApproach();
                        presence = keyFobPresence.current(SystemClock.elapsedRealtime());
                    }
                } catch (IllegalArgumentException rejected) {
                    keyFobPresence.invalidate("invalid_presence_observation");
                    KEY_FOB_AUTOMATION.clear();
                    logKeyFobRejected(rejected);
                    throw rejected;
                }
                if (keyFobAutomationEnabledLocked()) {
                    KEY_FOB_AUTOMATION.observe(observation, evaluated, SystemClock.elapsedRealtime());
                } else {
                    KEY_FOB_AUTOMATION.clear();
                }
                logKeyFobDiagnostic(observation, evaluated, settings, "accepted");
                logKeyFobPresenceDiagnostic(presence, settings, presenceObservation, authenticated.request);
                noteKeyInsideObservation(observation.driverLock, settings, presence);
                changed();
            }
            HttpResponse.sendJson(out, new JSONObject().put("success", true).toString());
            accepted = true;
        } finally {
            if (!accepted) publishKeyFobAutomation();
        }
        // CAN remains the approach/unlock input. Completed active searches are
        // the sole fob departure input, so both streams cannot issue two locks.
        if (evaluated.event == ProximityEvaluator.Event.ARRIVAL) {
            try {
                performKeyFob(observation, settings, evaluated.event);
            } catch (Exception failed) {
                recordAction(evaluated.arrival ? "unlock" : "lock", "failed",
                        "Local key fob action interrupted or unavailable");
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        }
        if (presence.lockCandidate && com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()
                && !com.overdrive.app.remoteaccess.RemoteAccessSettings.keyFobD50fLock(settings)) {
            // #1860: on D50F the key search is diagnostics only unless the owner opted in to its lock.
            if (presence.event == ProximityEvaluator.Event.DEPARTURE)
                recordAction("lock", "blocked", FOB_LOCK_D50F_EXPERIMENT_TEXT);
        } else if (presence.lockCandidate) {
            try {
                performKeyFobPresence(presenceObservation, settings,
                        presence.event == ProximityEvaluator.Event.DEPARTURE);
            } catch (Exception failed) {
                recordAction("lock", "failed", "Local physical key search action interrupted or unavailable");
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        }
        publishKeyFobAutomation();
    }

    private static String lastPresenceDiagnostic = "";
    private static long nextPresenceDiagnosticAt;

    private static void logKeyFobPresenceDiagnostic(KeyFobPresenceEvaluator.Snapshot presence,
                                                    JSONObject settings,
                                                    KeyFobPresenceEvaluator.Observation observation,
                                                    JSONObject envelope) {
        JSONObject sourceRuntime = envelope.optJSONObject("runtime");
        JSONObject search = sourceRuntime == null ? null : sourceRuntime.optJSONObject("presenceSearch");
        String diagnostic = "state=" + presence.state + " active=" + presence.active + " fresh=" + presence.fresh
                + " armed=" + presence.armed + " departureKnown=" + presence.departureKnown
                + " lockCandidate=" + presence.lockCandidate
                + " samples=" + presence.sampleCount + " windowMs=" + presence.windowMs
                + " intervalMs=" + presence.pollIntervalMs + " requiredSamples=" + presence.requiredSamples
                + " lockEnabled=" + settings.optBoolean("lockEnabled")
                + " keyFobLockEnabled=" + settings.optBoolean("keyFobLockEnabled")
                + " event=" + presence.event.name() + " reason=" + diagnosticCode(presence.reason)
                + " searchReason=" + diagnosticCode(search == null ? "" : search.optString("reason"))
                + " searchGeneration=" + observation.generation;
        long now = SystemClock.elapsedRealtime();
        if (diagnostic.equals(lastPresenceDiagnostic) && now < nextPresenceDiagnosticAt
                && presence.event == ProximityEvaluator.Event.NONE) return;
        lastPresenceDiagnostic = diagnostic;
        nextPresenceDiagnosticAt = now + 30_000;
        // Result/cycle IDs aid diagnosis but do not make a new query or heartbeat
        // produce a duplicate log while the actual policy/source state is stable.
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: physicalKeySearch " + diagnostic
                + " resultId=" + observation.resultId + " cycleId=" + observation.cycleId
                + " searchStatus=" + diagnosticCode(observation.searchStatus)
                + " baselineStatus=" + diagnosticCode(search == null ? "" : search.optString("baselineStatus"))
                + " baselineRaw=" + diagnosticInteger(search, "baselineRaw")
                + " requestAccepted=" + diagnosticBoolean(search, "requestAccepted")
                + " requestReturnCode=" + diagnosticInteger(search, "requestReturnCode")
                + " progressObserved=" + diagnosticBoolean(search, "progressObserved")
                + " lastCallbackRaw=" + diagnosticInteger(search, "lastCallbackRaw")
                + (search != null && search.has("keyModule")
                        ? " keyModule=" + diagnosticCode(search.optString("keyModule")) : "")
                + (search != null && search.has("otherKeyResultRaw")
                        ? " otherKeyResultRaw=" + diagnosticInteger(search, "otherKeyResultRaw") : ""));
    }

    private static void logKeyFobDiagnostic(KeyFobEventEvaluator.Observation observation,
                                            KeyFobEventEvaluator.Snapshot evaluated,
                                            JSONObject settings, String disposition) {
        long now = SystemClock.elapsedRealtime();
        String key = com.overdrive.app.remoteaccess.KeyFobDiagnostic.changeKey(
                observation, evaluated, settings, disposition);
        boolean actionable = evaluated != null && evaluated.event != ProximityEvaluator.Event.NONE;
        synchronized (STATE) {
            if (!com.overdrive.app.remoteaccess.KeyFobDiagnostic.shouldLog(
                    lastKeyFobDiagnostic, key, nextKeyFobDiagnosticAt, now, actionable)) return;
            lastKeyFobDiagnostic = key;
            nextKeyFobDiagnosticAt = now + com.overdrive.app.remoteaccess.KeyFobDiagnostic.HEARTBEAT_LOG_MS;
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: fob "
                + com.overdrive.app.remoteaccess.KeyFobDiagnostic.describe(
                        observation, evaluated, settings, disposition, now));
    }

    private static void logKeyFobRejected(IllegalArgumentException rejected) {
        String key = "observation=rejected reason="
                + com.overdrive.app.remoteaccess.KeyFobDiagnostic.rejectionReason(rejected);
        long now = SystemClock.elapsedRealtime();
        synchronized (STATE) {
            if (!com.overdrive.app.remoteaccess.KeyFobDiagnostic.shouldLog(
                    lastKeyFobDiagnostic, key, nextKeyFobDiagnosticAt, now, false)) return;
            lastKeyFobDiagnostic = key;
            nextKeyFobDiagnosticAt = now + com.overdrive.app.remoteaccess.KeyFobDiagnostic.HEARTBEAT_LOG_MS;
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: fob " + key);
    }

    private abstract static class ActionDecision {
        final String action, source, deviceName, eventMessage;
        final long observed, freshnessMs;
        final boolean requiresBluetooth;
        volatile boolean localUnlockAccepted;
        final PreheatSessionClaim preheatClaim = new PreheatSessionClaim();
        private boolean safeZonesBound, safeZoneRestricted, safeZoneLockBlockedInside;
        private ProximitySafeZonePolicy.Lease safeZoneLease;
        private String safeZoneFailure;
        ActionDecision(String action, String source, String deviceName, String eventMessage,
                       long observed, long freshnessMs, boolean requiresBluetooth) {
            this.action = action;
            this.source = source;
            this.deviceName = deviceName;
            this.eventMessage = eventMessage;
            this.observed = observed;
            this.freshnessMs = freshnessMs;
            this.requiresBluetooth = requiresBluetooth;
        }
        boolean confirmJobStarted;
        long poweredVisitId() { return 0; }
        boolean cabinStillCurrent(JSONObject cabin) { return false; }
        void revokePoweredVisit(String reason) {}
        boolean beginPoweredWrite(long expires) { return false; }
        void discardUnconfirmedPoweredWrite() {}
        boolean powerAllows(int power) {
            return power == 0;
        }
        void confirmedWrite() throws Exception { satisfied(); }
        long preheatSession() { return 0L; }
        final boolean vehicleEligible(JSONObject settings) {
            return vehicleEligible(settings, readVehiclePowerNow());
        }
        final boolean vehicleEligible(JSONObject settings, int power) {
            long current = Sealion7Preheat.readSession(settings, power);
            if (poweredVisitId() != 0) {
                if (!Sealion7Preheat.permitsPoweredOrigin(current)) {
                    revokePoweredVisit("powered_origin_changed");
                    return false;
                }
                return powerAllows(power);
            }
            long expected = preheatSession();
            if (expected > 0) return (power == 0 || power == 1) && current == expected && requiresBluetooth && "unlock".equals(action)
                    && Sealion7Preheat.movementBlockReason(readMovementBlockReason()) == null;
            return Sealion7Preheat.ordinaryOffSession(expected) && Sealion7Preheat.ordinaryOffSession(current)
                    && (powerAllows(power)
                        || "unlock".equals(action) && AcParkedProximity.allowsUnlock(power));
        }
        abstract boolean sourceValid() throws Exception;
        void satisfied() throws Exception {}
        /** A lock blocked only by a confident Inside fix; the source decides whether that arms anything. */
        void lockBlockedInsideSafeZone(JSONObject live) throws Exception {}
        boolean quietSatisfied() throws Exception { return false; }
        boolean publishesTransition() { return true; }
        boolean sourceValidForDelayedActuation() throws Exception { return sourceValid(); }
        /** Cloud fallback (17 Oct): the source's revocation-only check; the full check unless overridden. */
        boolean sourceCurrent() throws Exception { return sourceValid(); }
        final boolean valid() throws Exception { return sourceValid() && safeZonesCurrent(); }
        /**
         * Cloud fallback re-validation: everything {@link #valid()} checks EXCEPT the original
         * observation's age. That lease proved the observation fresh for the FIRST (local) command;
         * the cloud leg continues the same already-dispatched decision, so only revocation counts.
         */
        final boolean current() throws Exception { return sourceCurrent() && safeZonesCurrent(); }
        final boolean validForDelayedActuation() throws Exception {
            return sourceValidForDelayedActuation() && safeZonesCurrent();
        }
        final boolean bindSafeZones(JSONObject settings) {
            safeZonesBound = true;
            safeZoneRestricted = settings.optBoolean("lock".equals(action)
                    ? "restrictLockToOutsideSafeZones" : "restrictUnlockToOutsideSafeZones");
            if (!safeZoneRestricted) return true;
            ProximitySafeZonePolicy.Result result = safeZoneSnapshot(settings);
            safeZoneLease = result.lease(action);
            if (safeZoneLease == null) safeZoneFailure = safeZoneMessage(result.actionReason(action));
            // Only a confident Inside fix with the parked-Bluetooth option on; boundary and unknown never count.
            safeZoneLockBlockedInside = safeZoneLease == null && "lock".equals(action)
                    && "inside_safe_zone".equals(result.actionReason(action)) && result.shouldDisableBluetooth();
            return safeZoneLease != null;
        }
        private boolean safeZonesCurrent() throws Exception {
            if (!safeZonesBound) return false;
            if (!safeZoneRestricted) return true;
            JSONObject live;
            synchronized (STATE) {
                refreshSettings();
                live = new JSONObject(effectiveConfig.toString());
            }
            ProximitySafeZonePolicy.Result result = safeZoneSnapshot(live);
            if (result.permits(safeZoneLease)) return true;
            safeZoneFailure = result.allowed(action)
                    ? "Safe-zone selection or geometry changed before the command"
                    : safeZoneMessage(result.actionReason(action));
            return false;
        }
        final String blockedReason(String fallback) {
            return safeZoneFailure == null ? fallback : safeZoneFailure;
        }
    }

    private static void perform(ProximityEvaluator.Snapshot reading, JSONObject settings, long observed,
                                String instance, long serial) throws Exception {
        String generation;
        synchronized (STATE) {
            PhoneState current = PHONES.get(reading.address);
            generation = current == null ? null : current.activeModeGeneration;
        }
        perform(reading, settings, observed, instance, serial, generation);
    }

    private static void perform(ProximityEvaluator.Snapshot reading, JSONObject settings, long observed,
                                String instance, long serial, String generation) throws Exception {
        perform(reading, settings, observed, instance, serial, generation, 0L, 0L, false, false);
    }

    private static void perform(ProximityEvaluator.Snapshot reading, JSONObject settings, long observed,
                                String instance, long serial, String generation, long visit, long session, boolean timedRelock,
                                boolean useApproach) throws Exception {
        JSONObject phone = RemoteAccessSettings.phone(settings, reading.address);
        boolean arriving = !timedRelock && (reading.arrivalCandidate || reading.event == ProximityEvaluator.Event.ARRIVAL);
        if (visit != 0 && arriving && !settings.optBoolean(RemoteAccessSettings.POWERED_RETURN_UNLOCK)) return;
        long unlockEdgeAtDecision = visit == 0 ? -1 : BydDataCollector.getInstance().lastUnlockEdgeElapsedMs();
        if (!Sealion7Preheat.permitsCandidate(visit, session, reading.arrivalCandidate)) return;
        if (visit != 0) synchronized (STATE) {
            PhoneState current = PHONES.get(reading.address);
            if (current == null || !current.poweredVisit.permits(visit, arriving, lastEntryDoorEdgeElapsed,
                    SystemClock.elapsedRealtime(), settings.optLong("staleMs"))) return;
        }
        if (!arriving && settings.optBoolean("parkedBluetoothSafeZoneEnabled")) {
            synchronized (STATE) { parkedBluetoothExplicitOnOverride = false; }
            try { registerDoorOpenObserver(BydDataCollector.getInstance()); }
            catch (Throwable ignored) { /* Door-edge observation is fail-safe; lock confirmation still proceeds. */ }
        }
        ActionDecision decision = new ActionDecision(
                arriving ? "unlock" : "lock",
                "bluetooth_proximity", phone == null ? "Trusted phone" : phone.optString("name", "Trusted phone"),
                timedRelock ? "No entry after powered return unlock" : arriving ? "Stable arrival" : "Stable departure",
                observed, Math.min(settings.optLong("staleMs"),
                        BluetoothProximityDecisionGuard.MAX_ACTION_LEASE_MS), true) {
            @Override long poweredVisitId() { return visit; }
            @Override void revokePoweredVisit(String reason) {
                synchronized (STATE) {
                    PhoneState current = PHONES.get(reading.address);
                    if (current != null && current.poweredVisitId == visit && instance.equals(current.sourceInstance))
                        current.poweredVisit.reset(reason);
                }
            }
            private PoweredParkedVisit writingVisit;
            @Override boolean beginPoweredWrite(long expires) {
                writingVisit = PHONES.get(reading.address).poweredVisit;
                return writingVisit.beginWrite(this, arriving,
                        SystemClock.elapsedRealtime(), expires); // relayActuationCheck holds STATE
            }
            @Override void discardUnconfirmedPoweredWrite() {
                if (visit == 0) return;
                synchronized (STATE) {
                    if (writingVisit != null) writingVisit.discardUnconfirmedWrite(this);
                }
            }
            @Override boolean powerAllows(int power) {
                if (visit == 0) return super.powerAllows(power);
                if (power != 1 || !sealion7PoweredParkedSupported() || !DrivingSafetyGuard.isDiLink5AccOnAndParked()) {
                    revokePoweredVisit("power_or_park_changed");
                    return false;
                }
                DiLink5IgnitionEvidence.Sample live = DiLink5IgnitionEvidence.read();
                synchronized (STATE) {
                    PhoneState current = PHONES.get(reading.address);
                    return current != null && Boolean.TRUE.equals(live.accOn)
                            && current.poweredVisit.sameIgnition(live.newestEventNanos);
                }
            }
            @Override boolean cabinStillCurrent(JSONObject cabin) {
                PhoneState current = PHONES.get(reading.address);
                return current != null && current.poweredVisit.sameCabin(cabin) && (!arriving
                        || current.ownedUnlockEdge == BydDataCollector.getInstance().lastUnlockEdgeElapsedMs());
            }
            @Override void confirmedWrite() throws Exception {
                if (visit == 0) { satisfied(); return; }
                synchronized (STATE) {
                    refreshSettings();
                    PhoneState current = PHONES.get(reading.address);
                    if ((arriving || unlockEdgeAtDecision == BydDataCollector.getInstance().lastUnlockEdgeElapsedMs())
                            && current != null && instance.equals(current.sourceInstance)
                            && current.preheatSession == session && current.poweredVisitId == visit
                            && config.optLong("revision") == settings.optLong("revision")) {
                        current.ownedUnlockEdge = unlockEdgeAtDecision;
                        current.poweredVisit.confirmed(this, visit, arriving, timedRelock, SystemClock.elapsedRealtime());
                    } else if (arriving) {
                        POWERED_RELOCK.confirmedUnlock(this, SystemClock.elapsedRealtime());
                    }
                    satisfied();
                }
                POWERED_RELOCK.flush(STATE);
            }
            @Override long preheatSession() { return session; }
            @Override boolean publishesTransition() { return !timedRelock && reading.event != ProximityEvaluator.Event.NONE; }
            @Override boolean sourceValid() throws Exception {
                synchronized (STATE) {
                    refreshSettings();
                    if (!visitCurrentLocked()) return false;
                    if (visit != 0 && !arriving) return poweredLockValidLocked();
                    return decisionStillValid(reading, settings, instance, serial, observed, generation);
                }
            }
            @Override boolean sourceValidForDelayedActuation() throws Exception {
                return sourceValid();
            }
            @Override boolean sourceCurrent() throws Exception {
                synchronized (STATE) {
                    return visitCurrentLocked() && decisionStillCurrent(reading, settings, instance, serial, generation);
                }
            }
            @Override boolean quietSatisfied() throws Exception {
                if (timedRelock) return false;
                synchronized (STATE) {
                    refreshSettings();
                    PhoneState current = PHONES.get(reading.address);
                    return capturedEpisodeCurrent(current)
                            && current.satisfiedEpisodeId == reading.episodeId
                            && current.signal.optBoolean("actionSatisfied");
                }
            }
            @Override void satisfied() throws Exception {
                synchronized (STATE) {
                    refreshSettings();
                    PhoneState current = PHONES.get(reading.address);
                    if (capturedEpisodeCurrent(current)) {
                        if ("lock".equals(action) && config.optBoolean("lockEnabled")
                                && config.optBoolean("parkedBluetoothSafeZoneEnabled")
                                && !parkedBluetoothExplicitOnOverride && lastObservedPower == 0) {
                            parkedBluetoothLockConfirmed = true;
                            parkedBluetoothDepartureOnly = false;
                            parkedBluetoothLockConfirmedAtElapsedMs = SystemClock.elapsedRealtime();
                            parkedBluetoothLockConfirmedScope = config + "|" + presenceModeGeneration;
                            parkedBluetoothSafeZoneDisableDirective = false;
                            parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
                        } else {
                            parkedBluetoothLockConfirmed = false;
                            parkedBluetoothDepartureOnly = false;
                            parkedBluetoothLockConfirmedAtElapsedMs = -1;
                            parkedBluetoothSafeZoneDisableDirective = false;
                            parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
                        }
                        if (current.satisfiedEpisodeId != reading.episodeId || current.satisfiedPreheatSession != Math.max(0, session)) {
                            current.satisfiedPreheatSession = Math.max(0, session);
                            current.satisfiedEpisodeId = reading.episodeId;
                            current.signal.put("actionSatisfied", true);
                            changed();
                        }
                    }
                }
            }
            /**
             * Arms the departure-only latch when the walk-away would have dispatched a lock but
             * the lock is restricted inside this safe zone. Once per episode, so ticks never move it.
             */
            @Override void lockBlockedInsideSafeZone(JSONObject live) throws Exception {
                if (!"lock".equals(action) || live.optBoolean("dryRun", true)
                        || settings.optBoolean("dryRun", true) || !sourceValid()
                        || !BluetoothProximityDecisionGuard.fresh(observed, SystemClock.elapsedRealtime(), freshnessMs)
                        || readVehiclePowerNow() != 0 || UnifiedConfigManager.isVehicleOnOnlyMode()
                        || !UnifiedConfigManager.isBluetoothKeepAliveEnabled()) return;
                synchronized (STATE) {
                    refreshSettings();
                    PhoneState current = PHONES.get(reading.address);
                    String episode = instance + "|" + reading.address + "|" + reading.episodeId;
                    if (!capturedEpisodeCurrent(current) || (current.satisfiedEpisodeId == reading.episodeId
                            && current.satisfiedPreheatSession == Math.max(0, session))
                            || !config.optBoolean("lockEnabled")
                            || !config.optBoolean("restrictLockToOutsideSafeZones")
                            || !config.optBoolean("parkedBluetoothSafeZoneEnabled")
                            || parkedBluetoothExplicitOnOverride || lastObservedPower != 0
                            || episode.equals(parkedBluetoothDepartureOnlyEpisode)) return;
                    parkedBluetoothDepartureOnlyEpisode = episode;
                    String scope = config + "|" + presenceModeGeneration;
                    // A live latch of either flavour keeps its timestamp.
                    if (parkedBluetoothLockConfirmed && parkedBluetoothLockConfirmedAtElapsedMs > 0
                            && lastDoorOpenedElapsed < parkedBluetoothLockConfirmedAtElapsedMs
                            && scope.equals(parkedBluetoothLockConfirmedScope)) return;
                    parkedBluetoothLockConfirmed = true;
                    parkedBluetoothDepartureOnly = true;
                    parkedBluetoothLockConfirmedAtElapsedMs = SystemClock.elapsedRealtime();
                    parkedBluetoothLockConfirmedScope = scope;
                    parkedBluetoothSafeZoneDisableDirective = false;
                    parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
                }
                com.overdrive.app.daemon.CameraDaemon.log(
                        "Proximity: parked Bluetooth latch set reason=walk_away_lock_restricted_in_safe_zone");
            }
            private boolean visitCurrentLocked() {
                PhoneState current = PHONES.get(reading.address);
                if (current == null || current.usingPreheatArrival != useApproach
                        || current.preheatSession != session || current.poweredVisitId != visit) return false;
                if (visit == 0) return true;
                long now = SystemClock.elapsedRealtime();
                long stale = settings.optLong("staleMs");
                if (arriving && writingVisit != null) {
                    return current.poweredVisit == writingVisit
                            && writingVisit.reservedReturn(this, visit, lastEntryDoorEdgeElapsed, now, stale);
                }
                return current.poweredVisit.permits(visit, arriving, lastEntryDoorEdgeElapsed, now, stale);
            }
            private boolean poweredLockValidLocked() throws Exception {
                PhoneState owner = PHONES.get(reading.address);
                long now = SystemClock.elapsedRealtime();
                long stale = settings.optLong("staleMs");
                if (!config.optBoolean(RemoteAccessSettings.POWERED_PARKED)
                        || !config.optBoolean("enabled") || !config.optBoolean("keepBluetoothOn")
                        || !owner.profile.optBoolean("enabled") || !instance.equals(owner.sourceInstance)
                        || owner.sourceSequence < serial || config.optLong("revision") != settings.optLong("revision")
                        || !java.util.Objects.equals(generation, activeModeGeneration())
                        || com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")
                        || unlockEdgeAtDecision != BydDataCollector.getInstance().lastUnlockEdgeElapsedMs()
                        || !BluetoothProximityDecisionGuard.fresh(observed, now, freshnessMs)
                        || !poweredPhonesAllowLock(owner, generation, now, stale)) return false;
                if (timedRelock) return owner.poweredVisit.noEntryRelockDue(visit, lastEntryDoorEdgeElapsed,
                        now, stale, RemoteAccessSettings.relockGraceMs(settings));
                return BluetoothProximityDecisionGuard.allows("lock", observed, reading.episodeId, instance,
                        serial, generation, owner.signal, owner.sourceInstance, owner.sourceSequence,
                        generation, now, stale, owner.profile.optInt("nearThreshold", -12),
                        owner.profile.optInt("awayThreshold", -24));
            }
            private boolean capturedEpisodeCurrent(PhoneState current) {
                return current != null && current.preheatSession == session && current.poweredVisitId == visit
                        && config.optBoolean("enabled")
                        && config.optBoolean("keepBluetoothOn") && current.profile.optBoolean("enabled")
                        && config.optLong("revision") == settings.optLong("revision")
                        && instance.equals(current.sourceInstance) && current.sourceSequence >= serial
                        && current.usingPreheatArrival == useApproach
                        && reading.episodeId > 0 && reading.episodeId == current.signal.optLong("episodeId")
                        && java.util.Objects.equals(generation, current.activeModeGeneration)
                        && java.util.Objects.equals(generation, activeModeGeneration());
            }
        };
        try {
            performDecision(decision, settings);
        } finally {
            // An accepted command transfers cleanup to ConfirmJob. Every other dispatch exit releases it here.
            if (visit != 0 && !decision.confirmJobStarted) decision.discardUnconfirmedPoweredWrite();
        }
    }

    /** A peer already away need not witness the driver's exit. Every enabled phone needs fresh native proof. */
    private static boolean poweredPhonesAllowLock(PhoneState owner, String generation, long now, long stale) {
        for (PhoneState phone : PHONES.values()) {
            if (!phone.profile.optBoolean("enabled")) continue;
            BluetoothConnectionEvidence proof = phone.lastProof;
            if (!phone.lastProofHealthy || proof == null || !proof.healthyAt(now, stale)
                    || !proof.modeGeneration.equals(generation) || phone.poweredProofMs != proof.observedAtElapsedMs)
                return false;
            if (phone != owner && !owner.poweredVisit.peerAllowsLock(phone.poweredPeerAway,
                    phone.poweredDisconnectedSince, phone.lastPoweredConnection, now))
                return false;
        }
        if (!config.optBoolean("keyFobEnabled") || !KeyFobAccessMonitor.platformSupported()) return true;
        boolean keyInside = RemoteAccessSettings.lockWithKeyInside(effectiveConfig);
        return keyInside || !hasFreshKeyFobApproach(now) && !hasFreshKeyFobPresence(now)
                && (!config.optBoolean("keyFobLockEnabled") || !RemoteAccessSettings.lockWaitsForKeyAbsence(effectiveConfig)
                    || keyFobPresence.allowsLock(now));
    }

    private static void performKeyFob(KeyFobEventEvaluator.Observation reading, JSONObject settings,
                                      ProximityEvaluator.Event event) throws Exception {
        boolean locking = event == ProximityEvaluator.Event.DEPARTURE;
        if (!locking && keyInsideHolds(settings)) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: fob arrival ignored reason=key_left_inside");
            recordAction("unlock", "blocked", FOB_UNLOCK_KEY_INSIDE_TEXT);
            return;
        }
        performDecision(new ActionDecision(locking ? "lock" : "unlock", "key_fob_proximity", "Physical key fob",
                locking ? "Fresh physical key fob departure" : "Fresh physical key fob arrival",
                reading.eventElapsed, KeyFobEventEvaluator.FRESH_MS, false) {
            @Override boolean sourceValid() throws Exception {
                synchronized (STATE) {
                    refreshSettings();
                    return config.optBoolean("enabled") && config.optBoolean("keyFobEnabled")
                            && config.optLong("revision") == settings.optLong("revision")
                             && (!locking || config.optBoolean("keyFobLockEnabled"))
                             && keyFob.decisionStillValid(reading, SystemClock.elapsedRealtime(), event)
                             && (!locking || lockConsensus(false, SystemClock.elapsedRealtime()));
                }
            }
            @Override boolean sourceCurrent() throws Exception {
                synchronized (STATE) {
                    refreshSettings();
                    return config.optBoolean("enabled") && config.optBoolean("keyFobEnabled")
                            && config.optLong("revision") == settings.optLong("revision")
                             && (!locking || config.optBoolean("keyFobLockEnabled"))
                             && keyFob.decisionStillCurrent(reading, SystemClock.elapsedRealtime(), event)
                             && (!locking || lockConsensus(false, SystemClock.elapsedRealtime()));
                }
            }
            @Override void satisfied() {
                if (locking) return; // Key-fob locks do not arm the phone-walk-away latch.
                synchronized (STATE) {
                    parkedBluetoothLockConfirmed = false;
                    parkedBluetoothDepartureOnly = false;
                    parkedBluetoothLockConfirmedAtElapsedMs = -1;
                    parkedBluetoothSafeZoneDisableDirective = false;
                    parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
                }
            }
        }, settings);
    }

    private static void performKeyFobPresence(KeyFobPresenceEvaluator.Observation reading,
                                              JSONObject settings, boolean firstDeparture) throws Exception {
        boolean phoneNear;
        synchronized (STATE) {
            refreshSettings();
            phoneNear = settings.optBoolean("lockEnabled") && phonePriorityVetoesFobLock(SystemClock.elapsedRealtime());
        }
        if (phoneNear) {
            recordAction("lock", "blocked", FOB_LOCK_PHONE_NEAR_TEXT);
            return;
        }
        performDecision(new ActionDecision("lock", "key_fob_presence", "Physical key fob",
                "Confirmed physical key fob absence", reading.observed, KeyFobEventEvaluator.FRESH_MS, false) {
            @Override boolean publishesTransition() { return firstDeparture; }
            @Override boolean sourceValid() throws Exception {
                synchronized (STATE) {
                    refreshSettings();
                    return config.optBoolean("enabled") && config.optBoolean("keyFobEnabled")
                            && config.optBoolean("keyFobLockEnabled")
                            && config.optLong("revision") == settings.optLong("revision")
                            && keyFobPresence.decisionStillValid(reading, SystemClock.elapsedRealtime())
                            && lockConsensus(false, SystemClock.elapsedRealtime());
                }
            }
            @Override boolean sourceCurrent() throws Exception {
                synchronized (STATE) {
                    refreshSettings();
                    return config.optBoolean("enabled") && config.optBoolean("keyFobEnabled")
                            && config.optBoolean("keyFobLockEnabled")
                            && config.optLong("revision") == settings.optLong("revision")
                            && keyFobPresence.decisionStillCurrent(reading, SystemClock.elapsedRealtime())
                            && lockConsensus(false, SystemClock.elapsedRealtime());
                }
            }
        }, settings);
    }

    /** Both sources share the same final command guards and outcome delivery. */
    private static void performDecision(ActionDecision decision, JSONObject settings) throws Exception {
        String action = decision.action;
        synchronized (ACTION) {
            JSONObject live = RemoteAccessSettings.read();
            if (DiLink5Platform.isSelected()) {
                // Gate rails follow the live settings just read; never under diLink5IngressLock.
                try {
                    BydDataCollector gate = BydDataCollector.getInstance();
                    gate.setDiLink5LockRails(RemoteAccessSettings.di5LockRails(live));
                    gate.setDiLink5CarSvcLockMaxEventAgeSec(
                            RemoteAccessSettings.di5CarSvcLockMaxEventAgeSec(live));
                } catch (Throwable ignored) {
                    // The gate keeps its previous rail set; the decision proceeds on it.
                }
            }
            if (com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")) return;
            if (!live.optBoolean("enabled") || live.optLong("revision") != settings.optLong("revision")) return;
            // Cloud fallback actuator (17 Oct): read once from the live settings that just passed the
            // revision check. The gate below runs exactly as today whatever its value.
            boolean cloudFallback = decision.poweredVisitId() == 0 && RemoteAccessSettings.cloudFallback(live);
            // S3 (18 Oct): vehicle confirmation of the dispatched command (Advanced switch; normal mode
            // forces it on). Read from the effective settings, like the timing; gate unaffected.
            boolean confirmWithVehicle = decision.poweredVisitId() != 0 || RemoteAccessSettings.confirmWithVehicle(settings);
            if (decision.quietSatisfied()) return;
            if (decision.publishesTransition()) {
                synchronized (STATE) {
                    event("unlock".equals(action) ? "arrival" : "departure", decision.eventMessage);
                    EVENTS.peekFirst().put("source", decision.source);
                }
            }
            if (!settings.optBoolean("unlock".equals(action) ? "unlockEnabled" : "lockEnabled")) {
                if ("unlock".equals(action))
                    recordAction(action, "blocked", "Automatic unlock is disabled");
                else recordAction(action, "blocked", "Automatic lock is disabled");
                return;
            }
            if (!decision.bindSafeZones(live)) {
                if (decision.safeZoneLockBlockedInside) decision.lockBlockedInsideSafeZone(live);
                recordAction(action, "blocked", decision.blockedReason("Safe-zone restriction paused this action"));
                return;
            }
            if (!decision.valid()) {
                recordAction(action, "blocked", decision.blockedReason("lock".equals(action)
                        ? decision.requiresBluetooth
                            ? phoneLockBlockedText()
                            : "Fresh confirmed keyfob departure is required"
                        : "Newer signal revoked this transition"));
                return;
            }
            if (settings.optBoolean("dryRun", true)) {
                recordAction(action, "dry_run", "Learning mode: no vehicle command sent");
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (!BluetoothProximityDecisionGuard.fresh(decision.observed, now, decision.freshnessMs)) {
                recordAction(action, "blocked", "Approach reading expired before the command");
                return;
            }
            if (!decision.valid()) {
                recordAction(action, "blocked", decision.blockedReason("Newer signal revoked this transition"));
                return;
            }
            BydDataCollector collector = BydDataCollector.getInstance();
            int power = readVehiclePowerNow();
            if (!decision.vehicleEligible(live, power) || UnifiedConfigManager.isVehicleOnOnlyMode()
                    || (decision.requiresBluetooth && !UnifiedConfigManager.isBluetoothKeepAliveEnabled())) {
                recordAction(action, "blocked", "Vehicle must be confirmed off");
                return;
            }
            int before = collector.readDoorLockState();
            // DI5: which local rail produced the gate state, for the detail suffix and the daemon
            // log only. The numeric gate predicate below is unchanged; typed-rail texts stay as today.
            BydDataCollector.DiLink5LockEvidence beforeEvidence =
                    DiLink5Platform.isSelected() ? collector.readDiLink5GateDoorLockEvidence() : null;
            String railDetail = DiLink5GateActuationPolicy.detailSuffix(beforeEvidence);
            int target = "unlock".equals(action) ? 1 : 2; // SDK convention, driver-door scope
            if (before != 1 && before != 2) {
                recordAction(action, "blocked", "Local lock state is unknown");
                return;
            }
            if (!decision.valid() || !BluetoothProximityDecisionGuard.fresh(
                    decision.observed, SystemClock.elapsedRealtime(), decision.freshnessMs)) {
                recordAction(action, "blocked", decision.blockedReason("Signal expired during driver-door readback"));
                return;
            }
            if (before == target) {
                decision.satisfied();
                recordAction(action, "confirmed", "Driver door is already " + ("unlock".equals(action) ? "unlocked" : "locked") + railDetail);
                return;
            }
            if (ProximityCooldownPolicy.blocks(action, lastActionKind, SystemClock.elapsedRealtime(),
                    lastActionElapsed, settings.optLong("cooldownMs"), lastCommandConfirmed, before)) {
                recordAction(action, "blocked", "Cooldown active");
                return;
            }
            // B4: a lock right after OverDrive's own unlock waits for a door to open or the relock grace
            // (the relockGraceMs setting, 10 s by default; S4). Only the dispatch sites write
            // lastActionKind/lastActionElapsed, so a manual fob unlock never arms this.
            long relockGraceMs = RemoteAccessSettings.relockGraceMs(settings);
            if ("lock".equals(action)
                    && KeyFobPresenceEvaluator.relockGraceBlocks(lastActionKind, lastActionElapsed,
                            lastDoorOpenedElapsed, SystemClock.elapsedRealtime(), relockGraceMs)) {
                recordAction(action, "blocked", "Relock grace: a door must open or " + relockGraceMs / 1000
                        + " s must pass after the proximity unlock");
                return;
            }
            int[] doors = collector.readAllDoorOpenStates();
            if (decision.poweredVisitId() != 0) synchronized (STATE) {
                POWERED_RELOCK.observeDoors(lastEntryDoorEdgeElapsed, doors);
            }
            if (doors == null || doors.length < 6) {
                recordAction(action, "blocked", "Door and lid state unavailable");
                return;
            }
            // P3: same predicate (any of the six closures != 0 blocks), the message names them.
            String doorBlock = DiLink5GateActuationPolicy.doorBlockReason(doors);
            if (doorBlock != null) {
                recordAction(action, "blocked", doorBlock);
                return;
            }
            int recheckedPower = readVehiclePowerNow();
            if (!decision.valid()
                    || !decision.vehicleEligible(live, recheckedPower)
                    || UnifiedConfigManager.isVehicleOnOnlyMode()
                    || (decision.requiresBluetooth && !UnifiedConfigManager.isBluetoothKeepAliveEnabled())) {
                recordAction(action, "blocked", decision.blockedReason("Signal or vehicle state changed before command"));
                return;
            }
            // Native safety reads can consume the lease. Revalidate immediately before dispatch.
            // LOW-3: ONE gate read here; on DI5 its state is exactly readDoorLockState() (same
            // ledger selection), and the same evidence tags the scope and picks the actuation rail.
            now = SystemClock.elapsedRealtime();
            BydDataCollector.DiLink5LockEvidence finalEvidence =
                    DiLink5Platform.isSelected() ? collector.readDiLink5GateDoorLockEvidence() : null;
            int finalLock = finalEvidence != null ? finalEvidence.state : collector.readDoorLockState();
            railDetail = finalEvidence != null ? DiLink5GateActuationPolicy.detailSuffix(finalEvidence) : railDetail;
            if (!BluetoothProximityDecisionGuard.fresh(decision.observed, now, decision.freshnessMs)
                    || !decision.valid() || (finalLock != 1 && finalLock != 2)) {
                recordAction(action, "blocked", decision.blockedReason("Signal or lock state expired before command"));
                return;
            }
            if (finalLock == target) {
                decision.satisfied();
                recordAction(action, "confirmed", "Driver door is already " + ("unlock".equals(action) ? "unlocked" : "locked") + railDetail);
                return;
            }
            // The rail the actuator confirms on: ota when it holds fresh evidence, else the gate's.
            BydDataCollector.DiLink5LockEvidence otaEvidence = finalEvidence == null
                    ? null : collector.readDiLink5GateDoorLockEvidenceFor(DiLink5LockRail.OTA);
            DiLink5LockRail actuationRail =
                    DiLink5GateActuationPolicy.preferredActuationRail(finalEvidence, otaEvidence);
            BydDataCollector.DiLink5LockEvidence actuationEvidence =
                    actuationRail == DiLink5LockRail.OTA ? otaEvidence : finalEvidence;
            // Cloud fallback: does the typed rail hold a fresh valid reading right now? null = typed=none
            // (disabled, INVALID or stale), i.e. the local writer cannot be confirmed by its own rail.
            BydDataCollector.DiLink5LockEvidence typedEvidence = cloudFallback && finalEvidence != null
                    ? collector.readDiLink5GateDoorLockEvidenceFor(DiLink5LockRail.TYPED_CABIN) : null;
            // Q14: slower-confirming rails (ota, carsvc) need lease left for their write path; the
            // typed rail and non-Di5 never block here. Remaining ms goes to the daemon log (D1).
            now = SystemClock.elapsedRealtime();
            if (DiLink5GateActuationPolicy.insufficientLease(
                    actuationRail, decision.observed, decision.freshnessMs, now)) {
                com.overdrive.app.daemon.CameraDaemon.log("Proximity: DI5 insufficient lease rail="
                        + actuationRail.tag() + " remainingMs=" + DiLink5GateActuationPolicy
                        .remainingLeaseMs(decision.observed, decision.freshnessMs, now));
                recordAction(action, "blocked", "Insufficient lease left for local actuation");
                return;
            }
            if (ProximityCooldownPolicy.blocks(action, lastActionKind, SystemClock.elapsedRealtime(),
                    lastActionElapsed, settings.optLong("cooldownMs"), lastCommandConfirmed, finalLock)) {
                recordAction(action, "blocked", "Cooldown active");
                return;
            }
            // S2 (18 Oct): the last command's confirmation runs off this monitor. The same direction is
            // answered from that job (one job per command, no second dispatch); the opposite direction
            // supersedes it — its stale readback or in-flight cloud leg is interrupted — and proceeds.
            ConfirmJob pendingJob = pendingConfirmJob;
            if (pendingJob != null && pendingJob.pending()) {
                if (pendingJob.action().equals(action)) {
                    recordAction(action, "blocked", "Command already in progress");
                    return;
                }
                pendingJob.supersede(action);
            }
            boolean preheat = decision.preheatSession() > 0L;
            VehicleCommandRouter.VehicleCommand command = preheat
                    ? new VehicleCommandRouter.UnlockCommand(false, vin -> preheatCloudCurrent(decision, vin))
                    : "unlock".equals(action) ? new VehicleCommandRouter.UnlockCommand(false) : new VehicleCommandRouter.LockCommand();
            VehicleCommandRouter.CommandResult result;
            String lockOutcome = null;
            boolean legacyDispatch = false;
            long dispatchedAtElapsed = SystemClock.elapsedRealtime(); // origin of the 30 s decision budget
            if (DiLink5Platform.isSelected()) {
                boolean localUnavailable = preheat && !Sealion7Preheat.localAuthorized();
                if (localUnavailable) {
                    String blocked = preheatFallbackBlockReason(settings, command);
                    if (blocked != null) {
                        recordAction(action, "blocked", "OEM permission or verified unarmed local control unavailable. " + blocked);
                        return;
                    }
                }
                com.overdrive.app.remoteaccess.DiLink5ProximityCommandGuard.Scope scope =
                        DiLink5GateActuationPolicy.gateScope(
                                java.util.UUID.randomUUID().toString(), action,
                                DiLink5Platform.currentActiveModeGeneration(), settings.optLong("revision"),
                                decision.observed + decision.freshnessMs, actuationEvidence);
                if (decision.poweredVisitId() != 0) scope = scope.forPoweredParked();
                else if (preheat) scope = scope.forPreheatUnlock();
                if (preheat && !localUnavailable && !decision.preheatClaim.reserve(decision.preheatSession())) {
                    recordAction(action, "blocked", "Preconditioning unlock already used or session could not be saved");
                    return;
                }
                PendingActuation pending = new PendingActuation(scope, decision);
                pendingActuation = pending;
                boolean localUnlock = !localUnavailable && "unlock".equals(action);
                // Capture before the SDK call. Parse after it so logging cannot consume the write lease.
                CarSvcTelemetry.CachedDump unlockDump = localUnlock ? CarSvcTelemetry.cachedDump() : null;
                try {
                    lastActionElapsed = SystemClock.elapsedRealtime();
                    lastActionKind = action;
                    lastCommandConfirmed = false;
                    // #1860: an owner unlock frame after this instant is the owner's, not ours.
                    if ("unlock".equals(action)) proximityUnlockDispatchedAtMs = lastActionElapsed;
                    result = localUnavailable ? VehicleCommandRouter.CommandResult.failed(VehicleCommandRouter.Path.NONE,
                            "OEM door permission or verified unarmed local control unavailable", 0L, null)
                            : com.overdrive.app.byd.VehicleActuatorBridge.withProximityCommand(scope,
                            () -> VehicleCommandRouter.getInstance().executeSdkOnly(command));
                } finally {
                    if (pendingActuation == pending) pendingActuation = null;
                    // The app's CONFIRMED / WRITTEN_UNCONFIRMED / FAILED, same thread as the dispatch.
                    lockOutcome = com.overdrive.app.byd.VehicleActuatorBridge.takeLastDiLink5LockOutcome();
                    if (localUnlock) {
                        Integer antiTheft = CarSvcTelemetry.parseAntiTheftStatus(
                                unlockDump == null ? null : unlockDump.getText());
                        com.overdrive.app.daemon.CameraDaemon.log("Proximity: DI5 local unlock dispatch antiTheft="
                                + CarSvcTelemetry.antiTheftLogValue(antiTheft)
                                + " snapshotAgeAtDispatchMs=" + (unlockDump == null ? "unknown"
                                        : Long.toString(lastActionElapsed - unlockDump.getObservedAtElapsedMs()))
                                + " appOutcome=" + (lockOutcome == null ? "unknown" : lockOutcome));
                    }
                }
            } else {
                if (preheat || decision.poweredVisitId() != 0) {
                    recordAction(action, "blocked", "Vehicle mode changed before command");
                    return;
                }
                legacyDispatch = true;
                lastActionElapsed = SystemClock.elapsedRealtime();
                lastActionKind = action;
                lastCommandConfirmed = false;
                // #1860: an owner unlock frame after this instant is the owner's, not ours.
                if ("unlock".equals(action)) proximityUnlockDispatchedAtMs = lastActionElapsed;
                result = VehicleCommandRouter.getInstance().executeSdkOnly(command);
            }
            if (decision.poweredVisitId() != 0 && !"POWERED_WRITE_ACCEPTED".equals(lockOutcome)) {
                decision.revokePoweredVisit("write_refused");
                recordAction(action, "blocked", "Authorized local door write was not accepted");
                return;
            }
            decision.localUnlockAccepted = preheat && result.outcome == VehicleCommandRouter.Outcome.SUCCESS;
            // A refused local leg is terminal here unless the cloud leg (which needs vehicle
            // confirmation on) is due; that leg and its local window belong to the confirm job.
            if (result.outcome != VehicleCommandRouter.Outcome.SUCCESS && !(cloudFallback && confirmWithVehicle)) {
                recordAction(action, "failed", result.displayMessage);
                notifyOutcome(decision, settings, "failed", result.displayMessage);
                return;
            }
            if (result.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
                if (confirmWithVehicle)
                    recordAction(action, "accepted", "Local command accepted; awaiting driver-door readback" + railDetail);
                else recordAction(action, "sent", DiLink5GateActuationPolicy.CONFIRM_OFF_SENT_TEXT);
                if ("unlock".equals(action)) noteProximityUnlockDispatched(collector);
                if (finalEvidence != null) {
                    // Age belongs in the daemon log only (D1): recordAction dedups by exact message.
                    com.overdrive.app.daemon.CameraDaemon.log("Proximity: DI5 gate evidence at dispatch "
                            + DiLink5GateActuationPolicy.describe(finalEvidence, SystemClock.elapsedRealtime())
                            + " actuationRail=" + (actuationRail == null ? "none" : actuationRail.tag())
                            + " appOutcome=" + lockOutcome);
                }
                if (!confirmWithVehicle) {
                    // S3: the car is not asked to confirm — no readback window, no re-send, no cloud leg
                    // (it needs a readback to know it is due). lastCommandConfirmed stays false, so the
                    // cooldown treats the command as unconfirmed exactly as before.
                    notifyOutcome(decision, settings, "unconfirmed", DiLink5GateActuationPolicy.CONFIRM_OFF_SENT_TEXT);
                    return;
                }
            }
            // S2: everything from here on waits on the car and used to hold this monitor for up to the
            // 30 s decision budget; it now runs on the single-use confirm job (runProximityConfirmJob,
            // the same sequence verbatim). ACTION is released as soon as the job has started.
            ConfirmJob job = new ConfirmJob(decision, settings, collector, command, result, finalEvidence,
                    actuationRail, typedEvidence, target, cloudFallback, legacyDispatch, dispatchedAtElapsed);
            pendingConfirmJob = job;
            try {
                job.start();
                decision.confirmJobStarted = true;
            } finally {
                if (!decision.confirmJobStarted) pendingConfirmJob = null;
            }
        }
    }

    /**
     * S2 (18 Oct): the part of a decision that waits on the car, exactly the sequence that ran under
     * ACTION until then — rule (b)'s cloud leg after a refused local leg, the carsvc burst, the Di5
     * immediate cloud leg, the frozen legacy unlock sequence with its cloud hook, the distinct-readback
     * window, the post-window cloud leg and the terminal recordAction/notifyOutcome — on the job's own
     * thread, bounded by {@code DiLink5GateActuationPolicy.DECISION_BUDGET_MS} from the dispatch as
     * before. It takes STATE through the existing accessors only, never ACTION. The frozen methods
     * ({@code confirmLegacyUnlock}, {@code legacyUnlockResendAllowed}) are called exactly as before.
     * Interrupts (a superseding opposite decision) propagate to the caller, which records the outcome.
     */
    private static void runProximityConfirmJob(ConfirmJob job, ActionDecision decision, JSONObject settings,
            BydDataCollector collector, VehicleCommandRouter.VehicleCommand command,
            VehicleCommandRouter.CommandResult result, BydDataCollector.DiLink5LockEvidence finalEvidence,
            DiLink5LockRail actuationRail, BydDataCollector.DiLink5LockEvidence typedEvidence, int target,
            boolean cloudFallback, boolean legacyDispatch, long dispatchedAtElapsed) throws Exception {
        if (com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")) return;
        String action = decision.action;
        // #1860: off the ACTION monitor, so the shell read never delays a dispatch.
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: " + action + " attempt; head unit "
                + com.overdrive.app.monitor.WifiStateProbe.describe());
        CloudLeg cloudLeg = null;                                  // at most ONE cloud attempt per decision
        try {
            if (result.outcome != VehicleCommandRouter.Outcome.SUCCESS) {
                if (cloudFallback) {
                    // Rule (b): the local leg was refused outright; ONE cloud attempt now, re-validated
                    // like the SDK dispatch, then a LOCAL window bounded by the hold budget.
                    cloudLeg = dispatchCloudFallback(decision, settings, collector, command, finalEvidence != null,
                            actuationRail, target, false, dispatchedAtElapsed,
                            DiLink5GateActuationPolicy.confirmationWindowMs(actuationRail), "sdk_failed");
                    DiLink5GateActuationPolicy.Confirmation afterCloud = cloudLeg.worthASecondWindow()
                            ? confirmLocallyAfterCloud(collector, finalEvidence != null, actuationRail, target,
                                    dispatchedAtElapsed)
                            : DiLink5GateActuationPolicy.Confirmation.UNCONFIRMED;
                    recordCloudFallbackOutcome(decision, settings, afterCloud, cloudLeg, actuationRail,
                            false, result.displayMessage, false);
                    return;
                }
                recordAction(action, "failed", result.displayMessage);
                notifyOutcome(decision, settings, "failed", result.displayMessage);
                return;
            }
            // Case (C): the daemon owns the confirming rail; refresh it for the whole window.
            if (actuationRail == DiLink5LockRail.CARSVC) collector.requestDiLink5CarSvcLockBurst(12_000L);
            // Cloud fallback, Di5 immediate rule: the typed rail cannot read back its own write
            // (typed=none), so the cloud leg goes out right after the SDK write; both legs command
            // the same direction (idempotent), and the ONE carsvc window below confirms either.
            if (cloudFallback && DiLink5GateActuationPolicy.cloudFallbackImmediate(finalEvidence != null,
                    typedEvidence, actuationRail, BydDataCollector.isDiLink5LocalLockWriteVerified(action))) {
                // The rail's window below still runs after this leg: keep its length out of the cloud budget.
                cloudLeg = dispatchCloudFallback(decision, settings, collector, command, true, actuationRail, target,
                        true, dispatchedAtElapsed, DiLink5GateActuationPolicy.confirmationWindowMs(actuationRail),
                        "typed_none");
            }
            if (legacyDispatch && "unlock".equals(action)) {
                confirmLegacyUnlock(decision, settings, collector);
                // Cloud fallback after the other actor's readback/re-send sequence (J2): only when
                // that sequence did not confirm; a skipped leg is logged, never recorded twice.
                if (cloudFallback && !lastCommandConfirmed) {
                    cloudLeg = dispatchCloudFallback(decision, settings, collector, command, false, null, target,
                            true, dispatchedAtElapsed, DiLink5GateActuationPolicy.confirmationWindowMs(null),
                            "legacy_unconfirmed");
                    recordCloudFallbackOutcome(decision, settings, cloudLeg.result == null
                                    ? DiLink5GateActuationPolicy.Confirmation.UNCONFIRMED
                                    : confirmLocallyAfterCloud(collector, false, null, target, dispatchedAtElapsed),
                            cloudLeg, null, true, null, true);
                }
                return;
            }
            // Q12: two DISTINCT readbacks (different SDK read times) within the rail's window.
            // Non-Di5 keeps today's 4 s / 350 ms loop: each read is stamped with its own read time.
            DiLink5GateActuationPolicy.Confirmation confirmation =
                    DiLink5GateActuationPolicy.confirmByDistinctReadbacks(
                            finalEvidence != null
                                    ? collector::readDiLink5GateDoorLockEvidence
                                    : () -> DiLink5GateActuationPolicy.legacyReadback(
                                            collector.readDoorLockState(), SystemClock.elapsedRealtime()),
                            target, DiLink5GateActuationPolicy.confirmationWindowMs(actuationRail),
                            SystemClock::elapsedRealtime, Thread::sleep);
            // #1860: an unlock the owner did themselves (key button / door handle) is recorded as theirs.
            if (confirmation == DiLink5GateActuationPolicy.Confirmation.CONFIRMED
                    && recordOwnerUnlockIfAny(decision, settings)) return;
            if (confirmation == DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
                lastCommandConfirmed = true;
                decision.confirmedWrite();
                String confirmed = driverDoorStateConfirmed(action);
                recordAction(action, "confirmed", confirmed);
                if ("lock".equals(action)) seedKeyFobArmingAfterProximityLock(decision);
                notifyOutcome(decision, settings, "confirmed", confirmed);
                return;
            }
            if (cloudFallback) {
                // Rule (c): local leg accepted but unconfirmed. The Di5 immediate leg (if any) already
                // ran; otherwise ONE cloud attempt now, re-validated like the SDK dispatch, then a
                // second LOCAL window bounded by the hold budget.
                if (cloudLeg == null) {
                    cloudLeg = dispatchCloudFallback(decision, settings, collector, command, finalEvidence != null,
                            actuationRail, target, true, dispatchedAtElapsed,
                            DiLink5GateActuationPolicy.confirmationWindowMs(actuationRail), "unconfirmed");
                    if (cloudLeg.worthASecondWindow())
                        confirmation = confirmLocallyAfterCloud(collector, finalEvidence != null, actuationRail,
                                target, dispatchedAtElapsed);
                } else if (confirmation == DiLink5GateActuationPolicy.Confirmation.UNCONFIRMED
                        && cloudLeg.worthASecondWindow()) {
                    // Di5 immediate rule: the leg went out before the first window, so its command
                    // gets one more LOCAL window inside the decision budget, as rule (c) does.
                    DiLink5GateActuationPolicy.Confirmation afterImmediate =
                            confirmLocallyAfterCloud(collector, finalEvidence != null, actuationRail, target,
                                    dispatchedAtElapsed);
                    if (afterImmediate == DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
                        confirmation = afterImmediate;
                    }
                }
                recordCloudFallbackOutcome(decision, settings, confirmation, cloudLeg, actuationRail, true, null, false);
                return;
            }
            recordAction(action, "unconfirmed", "Command accepted; driver-door change could not be confirmed");
            notifyOutcome(decision, settings, "unconfirmed", "Command accepted; driver-door change could not be confirmed");
        } finally {
            // For the job's log line and, if the sequence was cut short, its terminal record.
            job.path = cloudLeg == null ? DiLink5GateActuationPolicy.PATH_SDK : cloudLeg.path;
            job.cloudAcknowledged = cloudLeg != null && cloudLeg.acknowledged();
        }
    }

    /** The legacy rail can ignore an accepted unlock for ~14 s after a lock; one re-send fits the 5 s lease. */
    private static final long LEGACY_UNLOCK_RESEND_AFTER_MS = 11 * DiLink5GateActuationPolicy.CONFIRMATION_POLL_MS;

    private static void confirmLegacyUnlock(ActionDecision decision, JSONObject settings,
                                            BydDataCollector collector) throws Exception {
        String action = decision.action;
        DiLink5GateActuationPolicy.Confirmation confirmation =
                confirmLegacyUnlockReadback(collector, LEGACY_UNLOCK_RESEND_AFTER_MS);
        if (confirmation != DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
            if (legacyUnlockResendAllowed(decision, collector)) {
                lastActionElapsed = SystemClock.elapsedRealtime();
                lastActionKind = action;
                lastCommandConfirmed = false;
                VehicleCommandRouter.CommandResult result = VehicleCommandRouter.getInstance()
                        .executeSdkOnly(new VehicleCommandRouter.UnlockCommand(false));
                if (result.outcome != VehicleCommandRouter.Outcome.SUCCESS) {
                    recordAction(action, "failed", result.displayMessage);
                    notifyOutcome(decision, settings, "failed", result.displayMessage);
                    return;
                }
                recordAction(action, "accepted", "Driver door still locked; local command re-sent");
                confirmation = confirmLegacyUnlockReadback(collector,
                        DiLink5GateActuationPolicy.TYPED_CONFIRMATION_WINDOW_MS);
            } else {
                confirmation = confirmLegacyUnlockReadback(collector,
                        2 * DiLink5GateActuationPolicy.CONFIRMATION_POLL_MS);
            }
        }
        // #1860: an unlock the owner did themselves (key button / door handle) is recorded as theirs.
        if (confirmation == DiLink5GateActuationPolicy.Confirmation.CONFIRMED
                && recordOwnerUnlockIfAny(decision, settings)) return;
        if (confirmation == DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
            lastCommandConfirmed = true;
            decision.satisfied();
            String confirmed = driverDoorStateConfirmed(action);
            recordAction(action, "confirmed", confirmed);
            notifyOutcome(decision, settings, "confirmed", confirmed);
            return;
        }
        recordAction(action, "unconfirmed", "Command accepted; driver-door change could not be confirmed");
        notifyOutcome(decision, settings, "unconfirmed", "Command accepted; driver-door change could not be confirmed");
    }

    private static DiLink5GateActuationPolicy.Confirmation confirmLegacyUnlockReadback(
            BydDataCollector collector, long windowMs) throws InterruptedException {
        return DiLink5GateActuationPolicy.confirmByDistinctReadbacks(
                () -> DiLink5GateActuationPolicy.legacyReadback(
                        collector.readDoorLockState(), SystemClock.elapsedRealtime()),
                BydDataCollector.DOOR_STATE_UNLOCK, windowMs, SystemClock::elapsedRealtime, Thread::sleep);
    }

    /** The first dispatch's guards, re-read: same lease, still valid, off, still locked, doors closed. */
    private static boolean legacyUnlockResendAllowed(ActionDecision decision, BydDataCollector collector)
            throws Exception {
        int power = readVehiclePowerNow();
        if (!BluetoothProximityDecisionGuard.fresh(decision.observed, SystemClock.elapsedRealtime(),
                decision.freshnessMs) || !decision.valid()
                || (power != 0 && !AcParkedProximity.allowsUnlock(power)) || UnifiedConfigManager.isVehicleOnOnlyMode()
                || (decision.requiresBluetooth && !UnifiedConfigManager.isBluetoothKeepAliveEnabled())
                || collector.readDoorLockState() != BydDataCollector.DOOR_STATE_LOCK) return false;
        int[] doors = collector.readAllDoorOpenStates();
        if (doors == null || doors.length < 6) return false;
        for (int i = 0; i < 6; i++) if (doors[i] != 0) return false;
        return BluetoothProximityDecisionGuard.fresh(decision.observed, SystemClock.elapsedRealtime(),
                decision.freshnessMs) && decision.valid();
    }

    /** Reconcile the app-process monitors when Service Mode starts or ends. */
    public static void onServiceModeChanged() {
        Thread sync = new Thread(() -> {
            try {
                if (com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")) {
                    ConfirmJob pending = pendingConfirmJob;
                    if (pending != null) pending.interrupt();
                    synchronized (STATE) { KEY_FOB_AUTOMATION.clear(); }
                    publishKeyFobAutomation();
                }
                bridge(com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity") ? "stop" : "apply");
            } catch (Throwable error) {
                com.overdrive.app.daemon.CameraDaemon.log(
                        "Proximity Service Mode reconcile unavailable: " + error.getMessage());
            }
        }, "service-mode-proximity");
        sync.setDaemon(true);
        sync.start();
    }

    private static JSONObject bridge(String operation) throws Exception {
        RemoteDevViewBridgeClient.Response response = new RemoteDevViewBridgeClient().send(
                new JSONObject().put("command", "remoteAccess").put("operation", operation));
        return response == null ? null : response.metadata;
    }

    private static String preheatFallbackBlockReason(JSONObject settings, VehicleCommandRouter.VehicleCommand command) {
        if (!RemoteAccessSettings.cloudFallback(settings)) return "Cloud fallback is off";
        if (!RemoteAccessSettings.confirmWithVehicle(settings)) return "Cloud fallback requires vehicle confirmation";
        String identity = Sealion7Preheat.cloudBlockReason(null);
        return identity != null ? identity : VehicleCommandRouter.getInstance().proximityCloudFallbackTransportSkipReason(command);
    }

    private static boolean preheatCloudCurrent(ActionDecision decision, String targetVin) {
        try {
            JSONObject live = RemoteAccessSettings.read();
            return RemoteAccessSettings.cloudFallback(live) && !live.optBoolean("dryRun", true)
                    && live.optBoolean("unlockEnabled") && !UnifiedConfigManager.isVehicleOnOnlyMode()
                    && UnifiedConfigManager.isBluetoothKeepAliveEnabled()
                    && targetVin != null && Sealion7Preheat.cloudBlockReason(targetVin) == null && decision.vehicleEligible(live)
                    && (decision.localUnlockAccepted ? decision.current() : decision.valid())
                    && decision.preheatClaim.reserve(decision.preheatSession());
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static int readVehiclePowerNow() {
        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected())
            return VehiclePowerReader.readLocalDiLink5Now(
                    com.overdrive.app.daemon.CameraDaemon.getAppContext());
        return BydDataCollector.getInstance().readPowerLevelNow();
    }

    // ── Cloud fallback actuator (product decision 17 Oct; docs "Cloud fallback actuator") ──────────

    /** One cloud-fallback leg: EITHER dispatched ({@code result} set) OR skipped ({@code skipped} set). */
    private static final class CloudLeg {
        final VehicleCommandRouter.CommandResult result; // null when skipped
        final String skipped;                             // why not, null when dispatched
        final String path;                                // DiLink5GateActuationPolicy.PATH_*
        CloudLeg(VehicleCommandRouter.CommandResult result, String skipped, String path) {
            this.result = result;
            this.skipped = skipped;
            this.path = path;
        }
        boolean acknowledged() {
            return result != null && result.outcome == VehicleCommandRouter.Outcome.SUCCESS;
        }
        /** A second LOCAL window is due: a cloud command went out, or the re-validation just saw the target. */
        boolean worthASecondWindow() {
            return result != null || DiLink5GateActuationPolicy.CLOUD_LEG_SKIP_LOCAL_AT_TARGET.equals(skipped);
        }
    }

    /**
     * Re-validates the decision (product-owner rule of 17 Oct; docs "Cloud fallback actuator") and
     * NOTHING more — the inputs of {@code DiLink5GateActuationPolicy.cloudLegSkipReason}: master on
     * with the same settings revision, cloud fallback still on, Learning mode off,
     * {@code decision.current()} (not revoked by a newer signal; the sources' revocation-only
     * variants), the vehicle still off, for a lock the closures still closed, and a LOCAL before-state
     * not already at the target (duplicate suppression). No observation-freshness lease here: that
     * lease proved the observation fresh for the FIRST (local) command; the cloud leg continues the
     * same decision. Then sends ONE cloud command through the router's existing cloud leg on a bounded
     * helper thread, with what is left of the 30 s decision budget ({@code reserveMs} is kept back for
     * a local window still due after the leg). Cloud state never feeds the gate or the confirmation.
     * Never throws from the re-validation or the cloud leg: any failure becomes a skipped leg or a
     * FAILED result. Never writes lastActionKind/lastActionElapsed/lastCommandConfirmed (J4: the cloud
     * leg belongs to the SAME decision as the SDK dispatch that wrote them).
     */
    private static CloudLeg dispatchCloudFallback(ActionDecision decision, JSONObject settings,
            BydDataCollector collector, VehicleCommandRouter.VehicleCommand command, boolean diLink5,
            DiLink5LockRail actuationRail, int target, boolean sdkAccepted, long dispatchedAtElapsed,
            long reserveMs, String trigger) throws Exception {
        String action = decision.action;
        boolean lock = "lock".equals(action);
        String skipped;
        long cloudTimeoutMs = 0L;
        try {
            JSONObject liveNow = RemoteAccessSettings.read();
            boolean settingsCurrent = liveNow.optBoolean("enabled")
                    && liveNow.optLong("revision") == settings.optLong("revision");
            boolean decisionCurrent = decision.current();
            // LOCAL reads only, the same the gate made: power, the closures for a lock, and the gate
            // ledger on Di5 / the legacy getter otherwise. Never cloud state.
            int power = readVehiclePowerNow();
            boolean vehicleEligible = power == 0;
            if (decision.preheatSession() > 0) {
                vehicleEligible = decision.vehicleEligible(liveNow);
                if (!vehicleEligible)
                    return new CloudLeg(null, "Preconditioning ended or vehicle state changed", DiLink5GateActuationPolicy.PATH_SDK);
                String blocked = Sealion7Preheat.cloudBlockReason(null);
                if (blocked != null) return new CloudLeg(null, blocked, DiLink5GateActuationPolicy.PATH_SDK);
            } else if (vehicleEligible && liveNow.optBoolean(Sealion7Preheat.SETTING)) {
                vehicleEligible = Sealion7Preheat.ordinaryOffSession(Sealion7Preheat.readSession(liveNow, power));
            }
            int[] doors = lock ? collector.readAllDoorOpenStates() : null;
            int local = diLink5 ? collector.readDiLink5GateDoorLockEvidence().state
                    : collector.readDoorLockState();
            cloudTimeoutMs = DiLink5GateActuationPolicy.cloudFallbackCloudTimeoutMs(dispatchedAtElapsed,
                    SystemClock.elapsedRealtime(), reserveMs, command.cloudTimeoutMs());
            skipped = DiLink5GateActuationPolicy.cloudLegSkipReason(settingsCurrent,
                    RemoteAccessSettings.cloudFallback(liveNow), liveNow.optBoolean("dryRun", true),
                    decisionCurrent, decision.blockedReason("decision revoked"), vehicleEligible, lock, doors,
                    local, target, cloudTimeoutMs);
        } catch (Throwable t) {
            skipped = "re-validation failed: " + t.getClass().getSimpleName(); // conservative: no cloud on error
        }
        if (skipped != null) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: cloudFallback action=" + action
                    + " trigger=" + trigger + " skipped=" + skipped);
            return new CloudLeg(null, skipped, DiLink5GateActuationPolicy.PATH_SDK);
        }
        String transportSkip = VehicleCommandRouter.getInstance()
                .proximityCloudFallbackTransportSkipReason(command);
        if (transportSkip != null) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: cloudFallback action=" + action
                    + " trigger=" + trigger + " skipped=" + transportSkip);
            return new CloudLeg(null, transportSkip, DiLink5GateActuationPolicy.PATH_SDK);
        }
        String path = sdkAccepted ? DiLink5GateActuationPolicy.PATH_SDK_THEN_CLOUD : DiLink5GateActuationPolicy.PATH_CLOUD;
        VehicleCommandRouter.CommandResult result = runCloudLegBounded(command, cloudTimeoutMs);
        // Nothing was sent in these three cases: the leg counts as skipped, not failed.
        if (result.outcome == VehicleCommandRouter.Outcome.AUTH_REQUIRED) skipped = "cloud not configured";
        else if (result.outcome == VehicleCommandRouter.Outcome.NOT_SUPPORTED) skipped = "cloud leg not available for this command";
        else if (result.outcome == VehicleCommandRouter.Outcome.BLOCKED_DRIVING) skipped = "vehicle not confirmed parked";
        if (skipped != null) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: cloudFallback action=" + action
                    + " trigger=" + trigger + " skipped=" + skipped);
            return new CloudLeg(null, skipped, DiLink5GateActuationPolicy.PATH_SDK);
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: cloudFallback action=" + action
                + " trigger=" + trigger + " path=" + path + " outcome=" + result.outcome
                + " latencyMs=" + result.latencyMs + " budgetMs=" + cloudTimeoutMs
                + " detail=" + result.displayMessage);
        if (result.outcome == VehicleCommandRouter.Outcome.SUCCESS) {
            recordAction(action, "accepted", "Cloud command accepted; awaiting driver-door readback"
                    + DiLink5GateActuationPolicy.cloudFallbackDetail(path, actuationRail));
            if ("unlock".equals(action)) noteProximityUnlockDispatched(collector);
        }
        // A carsvc window still follows this leg (the Di5 immediate rule's pinned window, or the second
        // window): refresh the dump burst so that window sees back-to-back readings whatever the leg took.
        if (reserveMs > 0L && actuationRail == DiLink5LockRail.CARSVC)
            collector.requestDiLink5CarSvcLockBurst(reserveMs);
        return new CloudLeg(result, null, path);
    }

    /**
     * The ONE cloud leg on a single-use daemon helper thread, so the ACTION hold stays inside the
     * decision budget whatever the router's own 30 s cloud timeout does. At the bound the helper is
     * interrupted: the router treats a caller interruption exactly like its timeout (cancels the HTTP
     * call, returns FAILED, never dispatches after the interrupt). Never throws; never retries.
     */
    private static VehicleCommandRouter.CommandResult runCloudLegBounded(
            VehicleCommandRouter.VehicleCommand command, long boundMs) {
        java.util.concurrent.atomic.AtomicReference<VehicleCommandRouter.CommandResult> outcome =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread helper = new Thread(() -> {
            try {
                outcome.set(VehicleCommandRouter.getInstance().executeCloudOnly(command));
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "proximity-cloud-fallback");
        helper.setDaemon(true);
        long startedAt = SystemClock.elapsedRealtime();
        boolean interruptedWhileWaiting = false;
        try {
            helper.start();
            helper.join(Math.max(1L, boundMs));
        } catch (InterruptedException interrupted) {
            interruptedWhileWaiting = true;
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            failure.set(t);
        }
        long elapsed = SystemClock.elapsedRealtime() - startedAt;
        if (helper.isAlive()) {
            helper.interrupt();
            return VehicleCommandRouter.CommandResult.failed(VehicleCommandRouter.Path.CLOUD,
                    interruptedWhileWaiting ? "cloud leg abandoned: decision interrupted"
                            : "cloud leg exceeded the decision budget",
                    elapsed, new java.util.concurrent.TimeoutException("cloud leg bound " + boundMs + " ms"));
        }
        if (failure.get() != null) {
            return VehicleCommandRouter.CommandResult.failed(VehicleCommandRouter.Path.CLOUD,
                    "cloud leg threw " + failure.get().getClass().getSimpleName(), elapsed, failure.get());
        }
        VehicleCommandRouter.CommandResult result = outcome.get();
        return result != null ? result : VehicleCommandRouter.CommandResult.failed(
                VehicleCommandRouter.Path.CLOUD, "cloud leg returned no result", elapsed, null);
    }

    /** Second LOCAL window after a cloud leg; carsvc gets a fresh burst; cut to the decision budget. */
    private static DiLink5GateActuationPolicy.Confirmation confirmLocallyAfterCloud(BydDataCollector collector,
            boolean diLink5, DiLink5LockRail actuationRail, int target, long dispatchedAtElapsed)
            throws InterruptedException {
        long windowMs = DiLink5GateActuationPolicy.cloudFallbackSecondWindowMs(actuationRail, dispatchedAtElapsed,
                SystemClock.elapsedRealtime());
        if (windowMs <= 0L) return DiLink5GateActuationPolicy.Confirmation.UNCONFIRMED;
        if (actuationRail == DiLink5LockRail.CARSVC) collector.requestDiLink5CarSvcLockBurst(windowMs);
        // LOCAL rails only: the gate ledger on Di5, today's legacy getter otherwise. Never cloud state.
        return DiLink5GateActuationPolicy.confirmByDistinctReadbacks(
                diLink5 ? collector::readDiLink5GateDoorLockEvidence
                        : () -> DiLink5GateActuationPolicy.legacyReadback(
                                collector.readDoorLockState(), SystemClock.elapsedRealtime()),
                target, windowMs, SystemClock::elapsedRealtime, Thread::sleep);
    }

    private static String driverDoorStateConfirmed(String action) {
        return "unlock".equals(action)
                ? "Driver-door unlock state confirmed"
                : "Driver-door lock state confirmed";
    }

    /**
     * Terminal outcome of a decision that ran the cloud-fallback leg. "confirmed" is used ONLY when a
     * LOCAL readback confirmed the target; a cloud acknowledgement alone is {@code cloud_acknowledged}
     * (published as an unconfirmed notification, J5). With {@code terminalAlreadyRecorded} (the frozen
     * legacy unlock sequence recorded its own outcome) a skipped leg records nothing more (J2).
     */
    private static void recordCloudFallbackOutcome(ActionDecision decision, JSONObject settings,
            DiLink5GateActuationPolicy.Confirmation confirmation, CloudLeg leg, DiLink5LockRail actuationRail,
            boolean sdkAccepted, String sdkFailureText, boolean terminalAlreadyRecorded) throws Exception {
        if (terminalAlreadyRecorded && leg.result == null) return;
        String action = decision.action;
        String cloudDetail = DiLink5GateActuationPolicy.cloudFallbackDetail(leg.path, actuationRail);
        // #1860: an unlock the owner did themselves (key button / door handle) is recorded as theirs.
        if (confirmation == DiLink5GateActuationPolicy.Confirmation.CONFIRMED
                && recordOwnerUnlockIfAny(decision, settings)) return;
        if (confirmation == DiLink5GateActuationPolicy.Confirmation.CONFIRMED) {
            // "via local command" only when the local leg was accepted; after a refused local leg the
            // confirmed state came from elsewhere (owner, fob) and the text says so.
            String localLeg = sdkAccepted ? "via local command"
                    : "without a command (local command failed: " + sdkFailureText + ")";
            String prefix = driverDoorStateConfirmed(action);
            String text = leg.result == null
                    ? prefix + " " + localLeg + "; cloud command not sent" + cloudDetail
                    : leg.acknowledged()
                            ? prefix + " via cloud command" + cloudDetail
                            : prefix + " " + localLeg + "; cloud command failed: "
                                    + cloudLegSummary(leg) + cloudDetail;
            lastCommandConfirmed = true;
            decision.satisfied();
            recordAction(action, "confirmed", text);
            if ("lock".equals(action)) seedKeyFobArmingAfterProximityLock(decision);
            notifyOutcome(decision, settings, "confirmed", text);
            return;
        }
        if (leg.acknowledged()) {
            String text = "Cloud command acknowledged; driver-door change could not be confirmed locally" + cloudDetail;
            recordAction(action, "cloud_acknowledged", text);
            notifyOutcome(decision, settings, "unconfirmed", text);
            return;
        }
        String text;
        if (leg.result == null) {
            text = sdkAccepted
                    ? "Command accepted; driver-door change could not be confirmed; cloud command not sent: "
                            + leg.skipped + cloudDetail
                    : "Local command failed (" + sdkFailureText + "); cloud command not sent: " + leg.skipped + cloudDetail;
            recordAction(action, sdkAccepted ? "unconfirmed" : "failed", text);
            notifyOutcome(decision, settings, sdkAccepted ? "unconfirmed" : "failed", text);
            return;
        }
        text = (sdkAccepted ? "Local command unconfirmed; cloud command failed: "
                : "Local command failed (" + sdkFailureText + "); cloud command failed: ")
                + cloudLegSummary(leg) + cloudDetail;
        recordAction(action, "failed", text);
        notifyOutcome(decision, settings, "failed", text);
    }

    /** Short text of a dispatched cloud leg's result; the cloud's onlineState only labels, never gates. */
    private static String cloudLegSummary(CloudLeg leg) {
        String onlineState = "unknown";
        try {
            onlineState = com.overdrive.app.byd.cloud.BydCloudDataProvider.getInstance().getStatusJson()
                    .optString("onlineState", "unknown");
        } catch (Throwable ignored) {
            // The label is cosmetic; the outcome never depends on it.
        }
        return DiLink5GateActuationPolicy.cloudLegSummary(leg.result.outcome.name(), leg.result.displayMessage,
                leg.result.error instanceof java.util.concurrent.TimeoutException, onlineState);
    }

    /** Daemon log exports must explain native signal failures without exposing phone identities. */
    private static void logPhoneDiagnostic(PhoneState phone, JSONObject sample,
                                           ProximityEvaluator.Snapshot evaluated,
                                           boolean eligible, int power, long now) {
        JSONObject reconnect = sample.optJSONObject("reconnect");
        logReconnectDetail(phone, reconnect, now);
        String connection = "native=" + diagnosticCode(sample.optString("connectionState"))
                + " radioKnown=" + diagnosticBoolean(sample, "radioReadKnown")
                + " radioOn=" + diagnosticBoolean(sample, "radioOn")
                + " rssiAvailable=" + (sample.opt("rawRssi") instanceof Number)
                + " evaluator=" + (phone.poweredVisitId != 0 ? "powered" : phone.usingPreheatArrival ? "approach" : "ordinary");
        // Keep ordinary RSSI fluctuations on the existing log budget.
        String transition = phone.preheatSession > 0
                ? connection + " reason=" + diagnosticCode(evaluated.reason) : "";
        boolean changedConnection = !transition.equals(phone.lastConnectionTransition);
        phone.lastConnectionTransition = transition;
        String diagnostic = "connected=" + sample.optBoolean("connected")
                + " reason=" + diagnosticCode(evaluated.reason)
                + " state=" + evaluated.state.name() + " eligible=" + eligible
                + " power=" + power + " reconnect="
                + diagnosticCode(reconnect == null ? "" : reconnect.optString("reason"))
                + " stage=" + diagnosticCode(reconnect == null ? "" : reconnect.optString("errorStage"))
                + " raw=" + evaluated.rawRssi + " filtered=" + evaluated.medianRssi
                + " nearThreshold=" + phone.profile.optInt("nearThreshold", -12)
                + " awayThreshold=" + phone.profile.optInt("awayThreshold", -24)
                + " nearCount=" + evaluated.nearSampleCount + " nearDwellMs=" + evaluated.nearStableForMs
                + " disconnectionCount=" + evaluated.disconnectionSampleCount
                + " disconnectedForMs=" + evaluated.disconnectedForMs
                + " arrivalCandidate=" + evaluated.arrivalCandidate + " lockCandidate=" + evaluated.lockCandidate
                + " evidence=" + diagnosticCode(evaluated.evidenceKind)
                + " connectionKnown=" + diagnosticBoolean(sample, "connectionReadKnown")
                + " evaluatorConnectionKnown=" + evaluated.connectionKnown + " " + connection
                + " preheatSessionActive=" + (phone.preheatSession > 0);
        String parkedLink = parkedLinkSuffix(sample), linkState = parkedLink.replace("_connecting", "_waiting");
        // A phone that was linked, left or had its calls switched shows sooner than a change in signal.
        boolean relinked = !linkState.equals(phone.lastParkedLink);
        if (diagnostic.equals(phone.lastDiagnostic) && !relinked
                || (!changedConnection && now < phone.nextDiagnosticAt - (relinked ? 20_000 : 0))) return;
        phone.lastDiagnostic = diagnostic;
        phone.lastParkedLink = linkState;
        phone.nextDiagnosticAt = now + 30_000;
        int index = 1;
        for (PhoneState value : PHONES.values()) {
            if (value == phone) break;
            index++;
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: phone=" + index
                + " mode=" + com.overdrive.app.camera.dilink5.DiLink5Platform.currentActiveMode()
                + " sdk=" + android.os.Build.VERSION.SDK_INT + " " + diagnostic
                + parkedLink + reconnectErrorSuffix(reconnect));
    }

    /** One line per parked disconnect: what was read before it, how the scan went and what was decided. */
    private static void logWalk(PhoneState phone, JSONObject sample, ProximityEvaluator.Snapshot evaluated,
                                Boolean link, Integer raw, int power, long observed) {
        String readings = phone.walk.note(observed, link, raw, power);
        if (readings == null) return;
        int index = 1;
        for (PhoneState value : PHONES.values()) {
            if (value == phone) break;
            index++;
        }
        String scan = sample.optString("departureScan");
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: phone=" + index + " walk decision="
                + diagnosticCode(evaluated.reason) + " nearThreshold=" + phone.profile.optInt("nearThreshold", -12)
                + " awayThreshold=" + phone.profile.optInt("awayThreshold", -24)
                + " scan=" + (scan.matches("[a-z0-9_,-]{1,64}") ? scan : "none") + " readings=" + readings);
    }

    /** Which link holds the parked phone and whether its calls are off; only where phones are linked without hands-free. */
    private static String parkedLinkSuffix(JSONObject sample) {
        JSONObject reconnect = sample.optJSONObject("reconnect"), audio = sample.optJSONObject("parkedAudio");
        if (reconnect == null || !reconnect.has("link")) return "";
        String detail = audio == null ? "" : audio.optString("detail");
        String end = reconnect.optString("linkEnd"), services = reconnect.optString("linkServices");
        return " link=" + diagnosticCode(reconnect.optString("link"))
                + (end.matches("[a-z0-9_]{1,64}") ? " linkEnd=" + end : "")
                + (services.matches("[a-f0-9_]{1,200}") ? " phoneServices=" + services : "")
                + " audio=" + diagnosticCode(audio == null ? "" : audio.optString("state"))
                + " callsReturned=" + diagnosticInteger(audio, "callsReturned")
                + (detail.matches("[A-Za-z0-9_:]{1,96}") ? " audioDetail=" + detail : "");
    }

    /** Appended only after a reconnect failure, so healthy log lines stay unchanged. */
    private static String reconnectErrorSuffix(JSONObject reconnect) {
        String error = reconnect == null ? "" : reconnect.optString("errorClass");
        return error.matches("[A-Za-z0-9_]{1,64}") ? " error=" + error : "";
    }

    /** Once per failure episode and detail, at most every 30 s per phone: the native text behind the error class. */
    private static void logReconnectDetail(PhoneState phone, JSONObject reconnect, long now) {
        String detail = reconnect == null ? "" : reconnect.optString("errorDetail");
        if (detail.isEmpty()) {
            RECONNECT_DETAIL_LOGGED.remove(phone);
            return;
        }
        Long loggedAt = RECONNECT_DETAIL_LOGGED_AT.get(phone);
        if (detail.equals(RECONNECT_DETAIL_LOGGED.get(phone))
                || loggedAt != null && now >= loggedAt && now - loggedAt < 30_000) return;
        RECONNECT_DETAIL_LOGGED.put(phone, detail);
        RECONNECT_DETAIL_LOGGED_AT.put(phone, now);
        int index = 1;
        for (PhoneState value : PHONES.values()) {
            if (value == phone) break;
            index++;
        }
        String loggable;
        // A diagnostic must never fail the relay that carries the observation.
        try { loggable = loggableReconnectDetail(detail); }
        catch (RuntimeException unavailable) { loggable = "unavailable"; }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: phone=" + index + " reconnectDetail stage="
                + diagnosticCode(reconnect.optString("errorStage")) + reconnectErrorSuffix(reconnect)
                + " detail=\"" + loggable + "\"");
    }

    /** Bounded ASCII (other characters \\u-escaped) without Bluetooth addresses or roster phone names. */
    private static String loggableReconnectDetail(String detail) {
        String text = detail.length() > 2_400 ? detail.substring(0, 2_400) : detail;
        text = text.replaceAll("(?i)(?:[0-9a-fx]{2}[:-]){5}[0-9a-fx]{2}", "<mac>")
                .replaceAll("(?i)(?<![0-9a-f])[0-9a-f]{12}(?![0-9a-f])", "<mac>");
        java.util.List<String> names = new java.util.ArrayList<>();
        for (PhoneState value : PHONES.values()) {
            String name = value.profile.optString("name").trim();
            if (name.length() >= 3) names.add(name);
        }
        // Longest first, so a name that contains another roster name is still removed whole.
        java.util.Collections.sort(names, (left, right) -> right.length() - left.length());
        for (String name : names)
            text = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(name),
                    java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE)
                    .matcher(text).replaceAll("<phone>");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length() && out.length() < 600; i++) {
            char c = text.charAt(i);
            if (c == '"') out.append('\'');
            else if (c >= 0x20 && c <= 0x7E) out.append(c);
            else out.append(String.format(java.util.Locale.US, "\\u%04x", (int) c));
        }
        return out.length() > 600 ? out.substring(0, 600) : out.toString();
    }

    private static String diagnosticCode(String code) {
        return code != null && code.matches("[a-z_]{1,64}") ? code : "unknown";
    }

    private static String diagnosticInteger(JSONObject value, String key) {
        Object scalar = value == null ? null : value.opt(key);
        return scalar instanceof Integer ? scalar.toString() : "unknown";
    }

    private static String diagnosticBoolean(JSONObject value, String key) {
        Object scalar = value == null ? null : value.opt(key);
        return scalar instanceof Boolean ? scalar.toString() : "unknown";
    }

    /** Feeds one accepted reading to the phone's switch-off carry-over; true means adopt the history now. */
    private static boolean observeSwitchOff(com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry carry,
            JSONObject sample, BluetoothConnectionEvidence proof, boolean healthy, boolean connected, int power,
            boolean eligible, long observed, long now, String instance, String modeGeneration,
            long revision, long staleMs, boolean doorsClosed) {
        if (healthy && (power > 0 && connected || eligible && !connected))
            ensureDoorActivityObserver();
        String reason = sample.optString("reason");
        // An unavailable radio read cannot stand in for a witnessed shutdown.
        boolean radioDown = proof != null && proof.radioReadKnown && !proof.radioOn
                && "radio_off".equals(reason);
        long proofTime = healthy && proof != null ? proof.observedAtElapsedMs : observed;
        return carry.observe(proofTime, Math.max(now, SystemClock.elapsedRealtime()), power, eligible,
                instance, modeGeneration, revision, healthy, connected,
                radioDown, doorsClosed, lastDoorActivityElapsed, staleMs);
    }

    /** Called outside STATE; the relay rechecks consent, revision, scope and native freshness afterward. */
    private static boolean readSwitchOffClosures(JSONObject sample, long staleMs) {
        try {
            if (UnifiedConfigManager.isVehicleOnOnlyMode()
                    || !UnifiedConfigManager.isBluetoothKeepAliveEnabled()) return false;
            BluetoothConnectionEvidence proof = BluetoothConnectionEvidence.parse(sample);
            JSONObject reportedRuntime = sample.optJSONObject("runtime");
            String generation = activeModeGeneration();
            if (proof.state != BluetoothConnectionEvidence.State.DISCONNECTED
                    || !proof.healthyAt(SystemClock.elapsedRealtime(), staleMs)
                    || generation == null || !generation.equals(proof.modeGeneration)
                    || reportedRuntime == null || !Boolean.TRUE.equals(reportedRuntime.opt("active")))
                return false;
            ensureDoorActivityObserver();
            if (!doorActivityObserverRegistered) return false;
            int[] closures = BydDataCollector.getInstance().readAllDoorOpenStates();
            if (closures == null || closures.length < 6) return false;
            for (int i = 0; i < 6; i++) if (closures[i] != 0) return false;
            return true;
        } catch (Exception | LinkageError unavailable) {
            // Missing or failed closure reads restart the verified quiet period.
            return false;
        }
    }

    private static void logSwitchOff(PhoneState phone, com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry carry,
                                     JSONObject sample, long observed) {
        String transitions = carry.takeTransitions();
        if (transitions.isEmpty()) return;
        JSONObject reconnect = sample.optJSONObject("reconnect");
        int index = 1;
        for (PhoneState value : PHONES.values()) {
            if (value == phone) break;
            index++;
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: phone=" + index + " switchOff=" + transitions
                + " sinceOffMs=" + carry.sinceOffMs(observed)
                + " reconnect=" + diagnosticCode(reconnect == null ? "" : reconnect.optString("reason"))
                + " failures=" + diagnosticInteger(reconnect, "failures"));
    }

    private static void logSwitchOffNear(PhoneState phone, com.overdrive.app.remoteaccess.SwitchOffNearCarry carry,
                                         long observed) {
        String transitions = carry.takeTransitions();
        if (transitions.isEmpty()) return;
        int index = 1;
        for (PhoneState value : PHONES.values()) {
            if (value == phone) break;
            index++;
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: phone=" + index + " switchOffNear=" + transitions
                + " sinceOffMs=" + carry.sinceOffMs(observed));
    }

    /** B5: door and lid edges for the key search's entry hold; idempotent, never throws. */
    private static void ensureEntryDoorObserver() {
        if (entryDoorObserverRegistered) return;
        try {
            BydDataCollector.getInstance().addDoorStateListener(ENTRY_DOOR_OBSERVER);
            entryDoorObserverRegistered = true;
        } catch (Throwable ignored) {
            // No door counts as used then: after a parked unlock only the hold's time limit ends it.
        }
    }

    /** Door and lid edges for the switch-off carry-over's quiet window; idempotent, never throws. */
    private static void ensureDoorActivityObserver() {
        if (doorActivityObserverRegistered) return;
        try {
            BydDataCollector.getInstance().addDoorStateListener(DOOR_ACTIVITY_OBSERVER);
            doorActivityObserverRegistered = true;
        } catch (Throwable ignored) {
            // Passive recovery remains blocked until both closure reads and edge observation work.
        }
    }

    /** Existing daemon/watchdog lanes share the app's one radio owner. */
    public static boolean reconcileBluetoothKeepAlive() {
        return reconcileBluetoothKeepAlive(false);
    }

    public static boolean reconcileBluetoothKeepAlive(boolean forceDisable) {
        try {
            int power = readVehiclePowerNow();
            RemoteDevViewBridgeClient.Response response = new RemoteDevViewBridgeClient().send(
                    new JSONObject().put("command", "remoteAccess").put("operation", "bluetoothKeepAlive")
                            .put("vehicleOff", power == 0).put("vehicleOn", power > 0)
                            .put("forceDisable", forceDisable));
            JSONObject result = response == null ? null : response.metadata;
            if (result == null || !result.optBoolean("success")) return false;
            JSONObject radio = result.optJSONObject("runtime");
            if (DiLink5Platform.isSelected()) logBluetoothDiagnostic(power, radio);
            if (radio != null) synchronized (STATE) {
                refreshSettings();
                if (runtime == null) runtime = new JSONObject();
                runtime.put("bluetoothRuntime", radio).put("radioOwned", radio.optBoolean("radioOwned"))
                        .put("bluetoothKeepAlive", radio.optBoolean("enabled"));
                changed();
            }
            return radio == null || !radio.optBoolean("cleanupPending");
        } catch (Exception unavailable) { return false; }
    }

    private static void logBluetoothDiagnostic(int power, JSONObject radio) {
        String diagnostic = "power=" + power
                + " radio=" + (radio == null ? -1 : radio.optInt("state", -1))
                + " requested=" + (radio != null && radio.optBoolean("requestedEnabled"))
                + " owned=" + (radio != null && radio.optBoolean("radioOwned"))
                + " error=" + diagnosticCode(radio == null ? "" : radio.optString("error"));
        long now = SystemClock.elapsedRealtime();
        synchronized (STATE) {
            if (diagnostic.equals(lastBluetoothDiagnostic) || now < nextBluetoothDiagnosticAt) return;
            lastBluetoothDiagnostic = diagnostic;
            nextBluetoothDiagnosticAt = now + 30_000;
        }
        com.overdrive.app.daemon.CameraDaemon.log("BluetoothKeepalive: mode=dilink5 " + diagnostic);
    }

    private static boolean sealion7PoweredParkedSupported() {
        return DiLink5Platform.isSelected() && UnifiedConfigManager.cachedUserSelectedVehicleModelIs("sealion7");
    }

    private static boolean requireAwayBeforeDisconnect(JSONObject settings) {
        // Keep a saved restriction in force even if signal measurement becomes unavailable.
        return settings.optBoolean(RemoteAccessSettings.SEALION7_REQUIRE_AWAY_BEFORE_DISCONNECT);
    }

    private static void refreshSettings() throws Exception {
        // `config` is never changed in place, so with the same instance, the same settings source
        // and the same mode generation the comparison below would find them equal again.
        if (matchedSource == null || matchedConfig != config || !matchedSource.isCurrent()
                || requireAwayBeforeDisconnect != requireAwayBeforeDisconnect(config)
                || !java.util.Objects.equals(presenceModeGeneration, DiLink5Platform.currentActiveModeGeneration())) {
            com.overdrive.app.remoteaccess.RemoteAccessSettingsSource source =
                    com.overdrive.app.remoteaccess.RemoteAccessSettingsSource.current();
            JSONObject disk = source != null ? source.settings() : RemoteAccessSettings.read();
            matchedSource = null;
            if (!disk.toString().equals(config.toString())
                    || requireAwayBeforeDisconnect != requireAwayBeforeDisconnect(disk)
                    || !java.util.Objects.equals(presenceModeGeneration, DiLink5Platform.currentActiveModeGeneration())) {
                reset(disk);
            } else if (source != null) {
                matchedSource = source;
                matchedConfig = config;
            }
        }
        syncAutomationRosterLocked();
        // DI5 gate rails: the settings file was read above; the collector call takes
        // diLink5IngressLock after STATE (never the reverse) and must not fail a refresh.
        if (DiLink5Platform.isSelected()) {
            try {
                BydDataCollector collector = BydDataCollector.getInstance();
                collector.setDiLink5LockRails(RemoteAccessSettings.di5LockRails(config));
                collector.setDiLink5CarSvcLockMaxEventAgeSec(
                        RemoteAccessSettings.di5CarSvcLockMaxEventAgeSec(config));
                collector.noteDiLink5LockSettingsFallback(RemoteAccessSettings.di5PersistedFallbackDetail());
            } catch (Throwable ignored) {
                // The gate keeps its previous rail set; settings handling itself is unaffected.
            }
        }
    }

    private static void reset(JSONObject next) throws Exception {
        pendingActuation = null;
        poweredCabinAccess = "unavailable";
        for (PhoneState phone : PHONES.values()) {
            phone.poweredDisconnectedSince = -1;
            phone.poweredPeerAway = false;
            if (!next.optBoolean(RemoteAccessSettings.POWERED_PARKED)) phone.poweredVisit.endRelock("option_disabled");
            if (next.optBoolean(Sealion7Preheat.SETTING) != config.optBoolean(Sealion7Preheat.SETTING))
                phone.preheatArrival.resetEvidence();
            phone.poweredVisit.reset("settings_changed");
            phone.poweredEvaluator.reset();
            if (phone.poweredVisitId != 0) revokePhoneSignal(phone, "settings_changed", true);
            phone.poweredVisitId = 0;
        }
        if (!next.optBoolean(RemoteAccessSettings.POWERED_PARKED)) POWERED_RELOCK.clear("option_disabled");
        JSONObject nextEffective = RemoteAccessSettings.effective(next);
        String nextModeGeneration = DiLink5Platform.currentActiveModeGeneration();
        // A radio-only change (the shared parked Bluetooth switch) keeps BOTH fob evaluators under
        // one predicate: the event evaluator's mode, revision and lock consent are unchanged, and
        // rebuilding it would disarm an armed away_to_near rail until the next fresh absence event.
        boolean radioOnlyChange = java.util.Objects.equals(presenceModeGeneration, nextModeGeneration)
                && KeyFobPresenceEvaluator.canRetainAcrossRadioChange(
                        config, effectiveConfig, next, nextEffective);
        // A1: a generic save that leaves every fob rule unchanged (only the revision and unrelated
        // settings moved) keeps the EVENT evaluator; it adopts the new revision in place.
        boolean fobRulesUnchanged = java.util.Objects.equals(presenceModeGeneration, nextModeGeneration)
                && KeyFobEventEvaluator.canRetainAcrossSettingsChange(effectiveConfig, nextEffective);
        boolean retainPresence = keyFobPresence != null && radioOnlyChange;
        boolean retainKeyFob = keyFob != null && (radioOnlyChange || fobRulesUnchanged);
        // M2 (18 Oct): a phone whose own entry and the shared phone rules (master switch, Learning
        // mode, unlock trigger, timing) are unchanged keeps its PhoneState — evaluator, history and
        // first-connected time — even though another phone was added, removed or edited and the
        // revision moved; relay() adopts the restarted source instance within a short window. A
        // changed or new phone gets a fresh state exactly as before, in the new roster order.
        boolean nextRequireAway = requireAwayBeforeDisconnect(nextEffective);
        boolean phoneRulesUnchanged = requireAwayBeforeDisconnect == nextRequireAway
                && java.util.Objects.equals(presenceModeGeneration, nextModeGeneration)
                && MultiPhoneProximityPolicy.canRetainPhoneRules(effectiveConfig, nextEffective);
        LinkedHashMap<String, PhoneState> retainedPhones = new LinkedHashMap<>();
        if (phoneRulesUnchanged) for (PhoneState phone : PHONES.values()) {
            JSONObject nextProfile = RemoteAccessSettings.phone(nextEffective, phone.profile.getString("address"));
            if (MultiPhoneProximityPolicy.sameProfile(phone.profile, nextProfile))
                retainedPhones.put(phone.profile.getString("address"), phone);
        }
        config = new JSONObject(next.toString());
        effectiveConfig = nextEffective;
        presenceModeGeneration = nextModeGeneration;
        requireAwayBeforeDisconnect = nextRequireAway;
        // 19 Oct: the fob rail runs its own trigger (keyFobUnlockTrigger, default near: the first fresh
        // detection of a locked, off car unlocks); the phones' unlockTrigger no longer selects its mode.
        if (!retainKeyFob)
            keyFob = new KeyFobEventEvaluator(ProximityEvaluator.UnlockTrigger.fromSetting(
                    effectiveConfig.optString("keyFobUnlockTrigger", "near")), effectiveConfig.optLong("revision"),
                    effectiveConfig.optBoolean("keyFobLockEnabled"));
        else keyFob.adoptRevision(effectiveConfig.optLong("revision"));
        if (!retainPresence)
            keyFobPresence = new KeyFobPresenceEvaluator(effectiveConfig.optLong("revision"),
                    effectiveConfig.optLong("keyFobLockWindowMs", 10_000), RemoteAccessSettings.keyFobLockSamples(effectiveConfig));
        PHONES.clear();
        JSONArray phones = effectiveConfig.getJSONArray("phones");
        long adoptUntil = SystemClock.elapsedRealtime() + SOURCE_INSTANCE_ADOPTION_WINDOW_MS;
        for (int i = 0; i < phones.length(); i++) {
            JSONObject profile = phones.getJSONObject(i);
            PhoneState retained = retainedPhones.get(profile.getString("address"));
            if (retained != null) retained.adoptInstanceUntilElapsedMs = adoptUntil;
            PHONES.put(profile.getString("address"),
                    retained != null ? retained : new PhoneState(profile, effectiveConfig));
        }
        runtime = new JSONObject().put("active", false).put("readerRegistered", false).put("radioOwned", false);
        changed();
    }

    /**
     * M2: after a retaining reset() the app restarts its collector (new instanceId, sequence from 1)
     * within a few seconds; a retained phone may adopt that one new instance until this deadline.
     */
    private static final long SOURCE_INSTANCE_ADOPTION_WINDOW_MS = 30_000;

    /**
     * M2 (18 Oct): called by relay() when a phone's observations arrive from a new source instance.
     * Inside the adoption window opened by a retaining reset(), the new instance is adopted onto
     * the retained evaluator, history and first-connected time; every other instance change (an
     * app-process restart, a brand-new phone, a closed window) resets them exactly as before. The
     * generation clock for rule (b) restarts at every instance change, and the previous instance's
     * native proof is never carried over; near evidence is kept because it can only veto.
     */
    private static boolean adoptSourceInstance(PhoneState phone, long now) {
        boolean adopt = phone.adoptInstanceUntilElapsedMs >= 0 && now <= phone.adoptInstanceUntilElapsedMs
                && !phone.sourceInstance.isEmpty();
        phone.adoptInstanceUntilElapsedMs = -1;
        phone.generationStartedElapsedMs = now;
        phone.poweredDisconnectedSince = -1;
        phone.lastProof = null;
        phone.lastProofElapsedMs = -1;
        phone.lastProofHealthy = false;
        if (!adopt) phone.firstConnectedElapsedMs = -1;
        return adopt;
    }

    /**
     * 18 Oct multi-phone bookkeeping, once per accepted observation (caller holds STATE). The
     * evaluator is reset by instance changes and signal revocation, so what the lock consensus
     * needs about an absent phone lives here: whether it ever connected in this monitor
     * generation, when it was last seen connected without departure-eligible Away evidence, and
     * what the app's native reader last said (connection state, radio, mode generation). Also
     * emits the R4 diagnostic exactly once per Near episode that cannot unlock (first connection,
     * no prior confirmed Away) — by roster index only, never a phone name or address.
     */
    private static void notePhoneObservation(PhoneState phone, JSONObject sample, long observed,
            BluetoothConnectionEvidence proof, boolean healthyProof, ProximityEvaluator.Snapshot evaluated) {
        boolean claimedConnected = sample.optBoolean("connected");
        if (claimedConnected && phone.firstConnectedElapsedMs < 0) phone.firstConnectedElapsedMs = observed;
        if (claimedConnected && !(evaluated.state == ProximityEvaluator.State.AWAY && evaluated.departureEligible))
            phone.lastNearEvidenceElapsedMs = observed;
        if (proof != null) {
            phone.lastProof = proof;
            phone.lastProofElapsedMs = observed;
            phone.lastProofHealthy = healthyProof;
        }
        if (!evaluated.firstConnectionNoPriorAway) return;
        int index = 1;
        for (PhoneState value : PHONES.values()) {
            if (value == phone) break;
            index++;
        }
        com.overdrive.app.daemon.CameraDaemon.log("Proximity: phone=" + index
                + " arrivalSuppressed reason=first_connection_no_prior_away state=" + evaluated.state.name()
                + " unlockTrigger=" + diagnosticCode(effectiveConfig.optString("unlockTrigger", "away_to_near"))
                + " raw=" + evaluated.rawRssi + " episodeId=" + evaluated.episodeId
                + " neverConnectedBefore=" + (phone.firstConnectedElapsedMs == observed));
    }

    /**
     * Parked-lane visibility for the app-process collector. {@link #status()} already
     * derives {@code collectorFresh}, but only when a client asks — so a collector that
     * stopped while nobody had the proximity page open left no trace in any export.
     * Logged on change, at most once a minute.
     */
    public static void logCollectorLiveness() {
        try {
            String diagnostic;
            synchronized (STATE) {
                refreshSettings();
                if (!config.optBoolean("enabled")) return;
                long now = SystemClock.elapsedRealtime();
                long latest = -1;
                int phones = 0;
                for (PhoneState phone : PHONES.values()) {
                    if (!phone.profile.optBoolean("enabled")) continue;
                    phones++;
                    long observed = phone.signal.optLong("observedAtElapsedMs", -1);
                    if (observed >= 0 && observed <= now) latest = Math.max(latest, observed);
                }
                if (phones == 0) return;
                long staleMs = effectiveConfig.optLong("staleMs");
                diagnostic = "phones=" + phones
                        + " fresh=" + (latest >= 0 && now - latest <= staleMs)
                        + " ageMs=" + (latest < 0 ? "none" : String.valueOf(now - latest))
                        + " staleMs=" + staleMs;
                if (diagnostic.equals(lastCollectorDiagnostic) || now < nextCollectorDiagnosticAt) return;
                lastCollectorDiagnostic = diagnostic;
                nextCollectorDiagnosticAt = now + 60_000;
            }
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: collector " + diagnostic);
        } catch (Throwable unavailable) {
            // Visibility only: this must never break the parked maintenance lane.
        }
    }

    /** Existing daemon maintenance tick: stale/disabled phone evidence publishes Unknown without a relay. */
    public static void refreshAutomationPresence() {
        try {
            // Most installations leave Proximity off. Do not read settings, vehicle power,
            // or driving sensors from the 5 s daemon tick in that case.
            synchronized (STATE) {
                if (!config.optBoolean("enabled")) return;
            }
            AutomationMotion motion = readAutomationMotion(readVehiclePowerNow());
            synchronized (STATE) {
                if (!config.optBoolean("enabled")) return;
                refreshSettings();
                AUTOMATION_MOTION = motion;
                updateProximityAutomationLocked(SystemClock.elapsedRealtime());
                KEY_FOB_AUTOMATION.bind(keyFob, effectiveConfig.optLong("revision"));
                if (motion.power != 0 || com.overdrive.app.remoteaccess.ProximityAutomationState.moving(
                        motion.movementBlockReason)) KEY_FOB_AUTOMATION.clear();
            }
            publishProximityAutomation();
            publishKeyFobAutomation();
        } catch (Throwable unavailable) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: automation maintenance unavailable: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    private static AutomationMotion readAutomationMotion(int power) {
        long now = SystemClock.elapsedRealtime();
        return new AutomationMotion(now, power, readMovementBlockReason());
    }

    private static String readMovementBlockReason() {
        try {
            // The shared guard uses GPS as a fallback on trims with no hardware speed
            // unit, and already classifies uncertain ACC/gear/speed as unconfirmed.
            return com.overdrive.app.byd.routing.DrivingSafetyGuard.getMovementBlockReason();
        } catch (Throwable unavailable) {
            return "state_unknown";
        }
    }

    private static JSONObject status() throws Exception {
        refreshSettings();
        JSONArray signals = new JSONArray();
        JSONObject value = emptySignal(config.optBoolean("enabled") ? "waiting_for_phone" : "disabled");
        long now = SystemClock.elapsedRealtime();
        long latestObservation = -1;
        for (PhoneState phone : PHONES.values()) {
            ageSignal(phone, now);
            long observed = phone.signal.optLong("observedAtElapsedMs", -1);
            if (phone.profile.optBoolean("enabled") && observed >= 0 && observed <= now)
                latestObservation = Math.max(latestObservation, observed);
            JSONObject snapshot = new JSONObject(phone.signal.toString()).put("enabled", phone.profile.optBoolean("enabled"));
            signals.put(snapshot);
            if (phone.profile.getString("address").equals(config.optString("deviceAddress"))) value = snapshot;
        }
        // A status poll is read-only: only new relay evidence, settings saves and
        // the maintenance tick may advance automation publications.
        // A paused or revoked signal carries no timestamp; the collector is alive while its deliveries are.
        if (lastObservationElapsed <= now) latestObservation = Math.max(latestObservation, lastObservationElapsed);
        JSONArray events = new JSONArray();
        for (JSONObject entry : EVENTS) events.put(entry);
        JSONObject currentRuntime = runtime == null ? new JSONObject() : new JSONObject(runtime.toString());
        boolean collectorFresh = config.optBoolean("enabled") && latestObservation >= 0
                && now - latestObservation <= effectiveConfig.optLong("staleMs");
        currentRuntime.put("collectorFresh", collectorFresh)
                .put("collectorAgeMs", latestObservation < 0 ? JSONObject.NULL : now - latestObservation);
        if (!collectorFresh) {
            currentRuntime.put("active", false).put("readerRegistered", false)
                    .put("reason", !config.optBoolean("enabled") ? "disabled"
                            : latestObservation < 0 ? "waiting_for_collector" : "collector_stale");
        }
        ProximitySafeZonePolicy.Result safeZones = safeZoneSnapshot(effectiveConfig);
        boolean safeZoneBluetoothDisable = cachedParkedBluetoothSafeZoneDisable(lastObservedPower);
        boolean walkAwayLockConfirmed, departureOnly;
        synchronized (STATE) {
            walkAwayLockConfirmed = parkedBluetoothLockConfirmed
                    && parkedBluetoothLockConfirmedAtElapsedMs > 0
                    && lastDoorOpenedElapsed < parkedBluetoothLockConfirmedAtElapsedMs
                    && lastObservedPower == 0;
            departureOnly = walkAwayLockConfirmed && parkedBluetoothDepartureOnly;
        }
        // One platform probe per status, after refreshSettings() above: on D50F it reads the opt-in
        // just saved, so the save response already reports the keyfob as available.
        String keyFobPlatformFailure = KeyFobAccessMonitor.platformFailure();
        boolean keyFobPlatform = keyFobPlatformFailure == null;
        boolean connectedRssi = BluetoothPlatformSupport.connectedRssiSupported();
        JSONObject result = new JSONObject().put("success", true).put("sequence", sequence).put("sessionId", SESSION_ID)
                .put("config", new JSONObject(effectiveConfig.toString()))
                .put("savedConfig", new JSONObject(config.toString())).put("signal", value).put("signals", signals)
                .put("runtime", currentRuntime)
                .put("keyFob", keyFob.current(now).toJson(now, effectiveConfig.optString("unlockTrigger", "away_to_near"))
                        .put("enabled", config.optBoolean("keyFobEnabled"))
                        .put("presence", keyFobPresence.current(now).toJson())
                        .put("keyInsideLocked", RemoteAccessSettings.lockWithKeyInside(effectiveConfig)
                                && KEY_INSIDE.latched()))
                .put("bluetooth", BluetoothRadioStatusReader.cached())
                .put("safeZones", safeZones.toJson())
                .put("parkedBluetooth", new JSONObject()
                        .put("safeZoneFeatureEnabled", effectiveConfig.optBoolean("lockEnabled")
                                && effectiveConfig.optBoolean("keepBluetoothOn")
                                && effectiveConfig.optBoolean("parkedBluetoothSafeZoneEnabled"))
                        .put("walkAwayLockConfirmed", walkAwayLockConfirmed)
                        .put("departureOnly", departureOnly)
                        .put("safeZoneDisableRequested", safeZoneBluetoothDisable))
                .put("devices", pairedDevices == null ? new JSONArray() : pairedDevices)
                .put("events", events).put("lastAction", lastAction)
                .put("allPhonesAway", allPhonesAway(now))
                .put("vehicleOn", collectorFresh && lastObservedPower > 0)
                .put("preheatUnlockActive", collectorFresh && lastObservedPreheat)
                // Why proximity cannot act at all; put(null) leaves the key out.
                .put("blockedBy", com.overdrive.app.remoteaccess.ProximityBlockedBy.of(
                        com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity"),
                        com.overdrive.app.ui.model.ParkedShutdown.isSocCutoffLatched(),
                        UnifiedConfigManager.isVehicleOnOnlyMode(),
                        UnifiedConfigManager.isDi5SentryWithoutKeepAlive()))
                .put("capabilities", new JSONObject()
                        .put("bluetooth", connectedRssi)
                        .put("bluetoothReconnect", BluetoothPlatformSupport.reconnectSupported())
                        .put("sealion7WalkAwaySupported", connectedRssi)
                        .put("sealion7PoweredParkedSupported", sealion7PoweredParkedSupported())
                        .put("poweredCabinAccess", collectorFresh && config.optBoolean(RemoteAccessSettings.POWERED_PARKED)
                                ? poweredCabinAccess : "unavailable")
                        .put(Sealion7Preheat.SETTING, Sealion7Preheat.selected())
                        .put("keyFob", keyFobPlatform)
                        .put("keyFobLock", keyFobPlatform)
                        .put("keyFobUnlockOnly", false).put("maxPhones", 8)
                        .put("actionsLocked", RemoteAccessSettings.actionsLocked()));
        // #1860: the D50F keyfob experiment switch is offered on D50F only.
        if (com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()) {
            result.getJSONObject("capabilities").put("keyFobD50fExperiment", true);
            // The page greys the keyfob switches from this capability; log why, once per change.
            String line = "capability keyFob=" + keyFobPlatform
                    + " reason=" + (keyFobPlatform ? "ok" : keyFobPlatformFailure);
            if (D50F_CAPABILITY_LOG.changed(line))
                com.overdrive.app.daemon.CameraDaemon.log(com.overdrive.app.remoteaccess.KeyFobD50fExperiment.LOG_PREFIX + line);
        }
        // #2370: the DiLink 5 keyfob detection test switch is offered in DiLink 5 mode only.
        if (com.overdrive.app.remoteaccess.KeyFobDi5Probe.offered())
            result.getJSONObject("capabilities").put("keyFobDi5Probe", true);
        return result;
    }

    /** The same aged snapshot is available to integrations without starting a sampler. */
    public static JSONObject currentSignal() throws Exception {
        synchronized (STATE) { return status().getJSONObject("signal"); }
    }

    public static JSONArray currentSignals() throws Exception {
        synchronized (STATE) { return status().getJSONArray("signals"); }
    }

    public static JSONObject currentKeyFob() throws Exception {
        synchronized (STATE) { return status().getJSONObject("keyFob"); }
    }

    private static boolean decisionStillValid(ProximityEvaluator.Snapshot reading, JSONObject settings,
                                              String instance, long serial) throws Exception {
        return decisionStillValid(reading, settings, instance, serial, false);
    }

    private static boolean decisionStillValid(ProximityEvaluator.Snapshot reading, JSONObject settings,
                                               String instance, long serial, boolean sameEpisode) throws Exception {
        long observed;
        String generation;
        synchronized (STATE) {
            PhoneState phone = PHONES.get(reading.address);
            observed = phone != null && phone.sourceSequence == serial
                    ? phone.signal.optLong("observedAtElapsedMs", -1) : -1;
            generation = phone == null ? null : phone.activeModeGeneration;
        }
        return decisionStillValid(reading, settings, instance, serial, observed, generation);
    }

    private static boolean decisionStillValid(ProximityEvaluator.Snapshot reading, JSONObject settings,
                                               String instance, long serial, long originalObserved,
                                               String originalModeGeneration) throws Exception {
        synchronized (STATE) {
            refreshSettings();
            PhoneState phone = PHONES.get(reading.address);
            if (phone == null || !phone.profile.optBoolean("enabled")
                    || !config.optBoolean("keepBluetoothOn")) return false;
            JSONObject signal = phone.signal;
            long now = SystemClock.elapsedRealtime();
            boolean arriving = reading.arrivalCandidate || reading.event == ProximityEvaluator.Event.ARRIVAL;
            if (!reading.arrivalCandidate && !reading.lockCandidate
                    && reading.event == ProximityEvaluator.Event.NONE) return false;
            return !com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")
                    && config.optBoolean("enabled") && config.optLong("revision") == settings.optLong("revision")
                    && BluetoothProximityDecisionGuard.allows(arriving ? "unlock" : "lock",
                        originalObserved, reading.episodeId, instance, serial, originalModeGeneration,
                        signal, phone.sourceInstance, phone.sourceSequence, activeModeGeneration(),
                        now, effectiveConfig.optLong("staleMs"),
                        phone.profile.optInt("nearThreshold", -12), phone.profile.optInt("awayThreshold", -24))
                    && (arriving || lockConsensus(true, now));
        }
    }

    /**
     * Cloud fallback (17 Oct): {@link #decisionStillValid} without the ORIGINAL observation's age bound
     * ({@code BluetoothProximityDecisionGuard.allowsIgnoringObservationAge}); every other guard — same
     * collector instance/serial/episode and mode generation, the action not yet satisfied, a fresh
     * latest reading with no pending candidate that still supports the direction, and the lock
     * consensus — is the same. Used only by the cloud leg of an already-dispatched decision.
     */
    private static boolean decisionStillCurrent(ProximityEvaluator.Snapshot reading, JSONObject settings,
                                                 String instance, long serial,
                                                 String originalModeGeneration) throws Exception {
        synchronized (STATE) {
            refreshSettings();
            PhoneState phone = PHONES.get(reading.address);
            if (phone == null || !phone.profile.optBoolean("enabled")
                    || !config.optBoolean("keepBluetoothOn")) return false;
            JSONObject signal = phone.signal;
            long now = SystemClock.elapsedRealtime();
            boolean arriving = reading.arrivalCandidate || reading.event == ProximityEvaluator.Event.ARRIVAL;
            if (!reading.arrivalCandidate && !reading.lockCandidate
                    && reading.event == ProximityEvaluator.Event.NONE) return false;
            return !com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity")
                    && config.optBoolean("enabled") && config.optLong("revision") == settings.optLong("revision")
                    && BluetoothProximityDecisionGuard.allowsIgnoringObservationAge(arriving ? "unlock" : "lock",
                        reading.episodeId, instance, serial, originalModeGeneration,
                        signal, phone.sourceInstance, phone.sourceSequence, activeModeGeneration(),
                        now, effectiveConfig.optLong("staleMs"),
                        phone.profile.optInt("nearThreshold", -12), phone.profile.optInt("awayThreshold", -24))
                    && (arriving || lockConsensus(true, now));
        }
    }

    private static JSONObject snapshotJson(ProximityEvaluator.Snapshot s) throws Exception {
        return new JSONObject().put("deviceAddress", s.address)
                .put("rawRssi", s.rawRssi == null ? JSONObject.NULL : s.rawRssi)
                .put("filteredRssi", s.medianRssi == null ? JSONObject.NULL : s.medianRssi)
                .put("arrivalFilteredRssi", s.arrivalMedianRssi == null ? JSONObject.NULL : s.arrivalMedianRssi)
                .put("departureFilteredRssi", s.departureMedianRssi == null ? JSONObject.NULL : s.departureMedianRssi)
                .put("filterKind", s.filterKind).put("nearSampleCount", s.nearSampleCount)
                .put("nearStableForMs", s.nearStableForMs).put("nearCandidate", s.nearCandidate)
                .put("departureEligible", s.departureEligible)
                .put("evidenceKind", s.evidenceKind).put("connectionKnown", s.connectionKnown)
                .put("radioOn", s.radioOn).put("disconnectedForMs", s.disconnectedForMs)
                .put("disconnectionSampleCount", s.disconnectionSampleCount)
                .put("arrivalCandidate", s.arrivalCandidate).put("lockCandidate", s.lockCandidate)
                .put("episodeId", s.episodeId)
                .put("state", s.state.name()).put("candidate", s.candidate.name())
                .put("sampleCount", s.sampleCount).put("armed", s.armed)
                .put("ageMs", s.freshnessMs).put("stableForMs", s.stableForMs).put("reason", s.reason);
    }

    private static JSONObject emptySignal(String reason) {
        try { return new JSONObject().put("rawRssi", JSONObject.NULL).put("filteredRssi", JSONObject.NULL)
                .put("arrivalFilteredRssi", JSONObject.NULL).put("departureFilteredRssi", JSONObject.NULL)
                .put("filterKind", "departure").put("nearSampleCount", 0).put("nearStableForMs", 0)
                .put("nearCandidate", false).put("departureEligible", false)
                .put("evidenceKind", "unknown").put("connectionKnown", false).put("radioOn", false)
                .put("arrivalCandidate", false).put("lockCandidate", false).put("episodeId", 0)
                .put("actionSatisfied", false)
                .put("disconnectedForMs", 0).put("disconnectionSampleCount", 0)
                .put("state", "UNKNOWN").put("candidate", "UNKNOWN").put("sampleCount", 0)
                .put("ageMs", JSONObject.NULL).put("connected", false).put("armed", false)
                .put("reason", reason).put("deviceAddress", "").put("deviceName", "")
                .put("timestampMs", JSONObject.NULL).put("stableForMs", 0); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static void pruneCalibration(PhoneState phone, long now) {
        long window = effectiveConfig.optLong("windowMs", 15000);
        while (!phone.calibration.isEmpty() && (now - phone.calibration.peek()[0] > window || phone.calibration.size() > 256))
            phone.calibration.remove();
    }

    private static void ageSignal(PhoneState phone, long now) throws Exception {
        JSONObject signal = phone.signal;
        long observed = signal.optLong("observedAtElapsedMs", -1);
        long age = observed < 0 ? -1 : now - observed;
        signal.put("ageMs", age < 0 ? JSONObject.NULL : age);
        boolean nativeProof = BluetoothConnectionEvidence.hasAny(signal);
        com.overdrive.app.remoteaccess.ProximitySignalAgingPolicy.Revocation revocation =
                com.overdrive.app.remoteaccess.ProximitySignalAgingPolicy.evaluate(
                signal, config.optBoolean("enabled") && phone.profile.optBoolean("enabled"),
                config.optBoolean("keepBluetoothOn")
                        && !UnifiedConfigManager.isVehicleOnOnlyMode()
                        && UnifiedConfigManager.isBluetoothKeepAliveEnabled(),
                phone.lastProof, phone.lastProofHealthy, activeModeGeneration(), now,
                effectiveConfig.optLong("staleMs"));
        if (revocation.required())
            revokePhoneSignal(phone, revocation.reason, nativeProof, revocation.invalidateRecovery);
    }

    private static void revokePhoneSignal(PhoneState phone, String reason, boolean nativeProof) throws Exception {
        revokePhoneSignal(phone, reason, nativeProof, true);
    }

    private static void revokePhoneSignal(PhoneState phone, String reason, boolean nativeProof,
            boolean invalidateRecovery) throws Exception {
        com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry switchOff = SWITCH_OFF_CARRY.get(phone);
        if (invalidateRecovery) {
            phone.poweredDisconnectedSince = -1;
            phone.poweredPeerAway = false;
            phone.poweredVisit.reset(reason);
            phone.poweredEvaluator.reset();
            phone.poweredVisitId = 0;
        }
        if (invalidateRecovery && switchOff != null) switchOff.invalidateProof();
        if (invalidateRecovery && !"vehicle_ineligible".equals(reason)) phone.preheatArrival.resetEvidence();
        phone.evaluator.reset();
        phone.calibration.clear();
        phone.activeModeGeneration = null;
        phone.satisfiedEpisodeId = 0;
        JSONObject revoked = emptySignal(reason).put("deviceAddress", phone.profile.getString("address"))
                .put("deviceName", phone.profile.getString("name")).put("observedAtElapsedMs", -1);
        if (nativeProof) {
            revoked.put("connectionReadKnown", false).put("connectionState", "unknown")
                    .put("radioReadKnown", false).put("connectionObservedAtElapsedMs", -1)
                    .put("connectionModeGeneration", "").put("modeGeneration", JSONObject.NULL);
        } else {
            revoked.remove("connectionKnown");
            revoked.remove("radioOn");
        }
        boolean changedSignal = !revoked.toString().equals(phone.signal.toString());
        phone.signal = revoked;
        if (changedSignal) changed();
    }

    private static String activeModeGeneration() {
        DiLink5Platform.ActiveModeSnapshot mode = DiLink5Platform.currentActiveModeSnapshot();
        return mode != null && DiLink5Platform.isActiveMode(mode.mode) ? mode.generation : null;
    }

    private static boolean allPhonesAway(long now) {
        return MultiPhoneProximityPolicy.allAway(phoneDepartureStates(), now, effectiveConfig.optLong("staleMs"));
    }

    private static java.util.List<MultiPhoneProximityPolicy.Observation> phoneDepartureStates() {
        java.util.List<MultiPhoneProximityPolicy.Observation> states = new java.util.ArrayList<>();
        long now = SystemClock.elapsedRealtime();
        long staleMs = effectiveConfig.optLong("staleMs");
        String generation = activeModeGeneration();
        for (PhoneState phone : PHONES.values()) {
            JSONObject signal = phone.signal;
            ProximityEvaluator.State state;
            try { state = ProximityEvaluator.State.valueOf(signal.optString("state", "UNKNOWN")); }
            catch (IllegalArgumentException unknown) { state = ProximityEvaluator.State.UNKNOWN; }
            // A returning phone blocks locking on its first strong raw reading.
            // Departure evidence uses its longer filter and a current raw Away
            // reading; a deadband sample cannot reuse historical Away values.
            boolean confirmedDisconnection = BluetoothProximityDecisionGuard.confirmedDisconnection(
                    signal, now, effectiveConfig.optLong("staleMs"), generation);
            boolean nativeProof = BluetoothConnectionEvidence.hasAny(signal);
            if (state == ProximityEvaluator.State.AWAY && !confirmedDisconnection
                    && (!signal.optBoolean("departureEligible")
                    || !"UNKNOWN".equals(signal.optString("candidate", "UNKNOWN"))
                    || !signal.optBoolean("connected") || signal.isNull("rawRssi")
                    || signal.optDouble("rawRssi", Double.POSITIVE_INFINITY)
                        > phone.profile.optInt("awayThreshold", -24)
                    || signal.isNull("departureFilteredRssi")
                    || signal.optDouble("departureFilteredRssi", Double.POSITIVE_INFINITY)
                        > phone.profile.optInt("awayThreshold", -24)
                    || nativeProof && !BluetoothProximityDecisionGuard.nativeProofHealthy(
                        signal, now, effectiveConfig.optLong("staleMs"), generation)))
                state = ProximityEvaluator.State.TRANSITION;
            // 18 Oct rules (a)/(b): the app reader's latest native read, kept in PhoneState because the
            // signal of a never-connected phone carries no timestamp and is revoked on every status
            // read. A positive connection read is one relay() accepted as healthy (fresh, radio On,
            // this mode generation) whose state agrees with the signal's connected flag; the radio
            // flag may also come from a read whose connection state was unknown.
            BluetoothConnectionEvidence proof = phone.lastProof;
            boolean proofFresh = proof != null && generation != null && generation.equals(proof.modeGeneration)
                    && BluetoothProximityDecisionGuard.fresh(phone.lastProofElapsedMs, now, staleMs);
            boolean connectionKnown = proofFresh && phone.lastProofHealthy && proof.healthyAt(now, staleMs)
                    && (proof.state == BluetoothConnectionEvidence.State.CONNECTED) == signal.optBoolean("connected");
            boolean radioOn = proofFresh && proof.radioReadKnown && proof.radioOn;
            states.add(new MultiPhoneProximityPolicy.Observation(
                    phone.profile.optBoolean("enabled") && config.optBoolean("keepBluetoothOn"),
                    signal.optBoolean("connected"), !signal.isNull("rawRssi"), state,
                    signal.optLong("observedAtElapsedMs", -1), confirmedDisconnection,
                    connectionKnown, radioOn, phone.firstConnectedElapsedMs < 0,
                    phone.generationStartedElapsedMs, proofFresh ? phone.lastProofElapsedMs : -1,
                    phone.lastNearEvidenceElapsedMs, requireAwayBeforeDisconnect));
        }
        return states;
    }

    /** Reconcile against the entire identity roster, preserving Near across unrelated saves. */
    private static void syncAutomationRosterLocked() throws Exception {
        if (AUTOMATION_ROSTER.equals(PHONES)) return;
        // Invalidate the old roster's departure episode but keep the published edge.
        // A save that evaluates back to Near must not emit Unknown followed by Near.
        PROXIMITY_AUTOMATION.forgetVisit();
        AUTOMATION_ROSTER.clear();
        AUTOMATION_ROSTER.putAll(PHONES);
        // Weak keys allow replaced/removed PhoneState objects and their evidence to be collected.
        for (PhoneState phone : PHONES.values()) automationPhoneLocked(phone);
    }

    private static AutomationPhoneEvidence automationPhoneLocked(PhoneState phone) throws Exception {
        AutomationPhoneEvidence evidence = AUTOMATION_PHONES.get(phone);
        if (evidence == null) {
            evidence = new AutomationPhoneEvidence(phone);
            AUTOMATION_PHONES.put(phone, evidence);
        }
        return evidence;
    }

    /** Build a SEPARATE roster without touching byte-pinned phoneDepartureStates(). */
    private static java.util.List<MultiPhoneProximityPolicy.Observation> automationPhoneDepartureStates(long now)
            throws Exception {
        java.util.List<MultiPhoneProximityPolicy.Observation> states = new java.util.ArrayList<>();
        long staleMs = effectiveConfig.optLong("staleMs");
        String generation = activeModeGeneration();
        for (PhoneState phone : PHONES.values()) {
            AutomationPhoneEvidence evidence = automationPhoneLocked(phone);
            // An action/status vehicle_ineligible revocation does NOT revoke automation evidence.
            // Only the automation channel's own accepted timestamps and native proofs expire it.
            if (evidence.lastAcceptedElapsedMs >= 0 && !BluetoothProximityDecisionGuard.fresh(
                    evidence.lastAcceptedElapsedMs, now, staleMs)) evidence.discard("stale");
            JSONObject signal = evidence.signal;
            ProximityEvaluator.State state;
            try { state = ProximityEvaluator.State.valueOf(signal.optString("state", "UNKNOWN")); }
            catch (IllegalArgumentException unknown) { state = ProximityEvaluator.State.UNKNOWN; }
            boolean confirmedDisconnection = BluetoothProximityDecisionGuard.confirmedDisconnection(
                    signal, now, staleMs, generation);
            boolean nativeProof = BluetoothConnectionEvidence.hasAny(signal);
            if (state == ProximityEvaluator.State.AWAY && !confirmedDisconnection
                    && (!signal.optBoolean("departureEligible")
                    || !"UNKNOWN".equals(signal.optString("candidate", "UNKNOWN"))
                    || !signal.optBoolean("connected") || signal.isNull("rawRssi")
                    || signal.optDouble("rawRssi", Double.POSITIVE_INFINITY)
                        > phone.profile.optInt("awayThreshold", -24)
                    || signal.isNull("departureFilteredRssi")
                    || signal.optDouble("departureFilteredRssi", Double.POSITIVE_INFINITY)
                        > phone.profile.optInt("awayThreshold", -24)
                    || nativeProof && !BluetoothProximityDecisionGuard.nativeProofHealthy(
                        signal, now, staleMs, generation)))
                state = ProximityEvaluator.State.TRANSITION;
            BluetoothConnectionEvidence proof = phone.lastProof;
            boolean proofFresh = proof != null && generation != null && generation.equals(proof.modeGeneration)
                    && BluetoothProximityDecisionGuard.fresh(phone.lastProofElapsedMs, now, staleMs);
            boolean connectionKnown = proofFresh && phone.lastProofHealthy && proof.healthyAt(now, staleMs)
                    && (proof.state == BluetoothConnectionEvidence.State.CONNECTED) == signal.optBoolean("connected");
            boolean radioOn = proofFresh && proof.radioReadKnown && proof.radioOn;
            states.add(new MultiPhoneProximityPolicy.Observation(
                    phone.profile.optBoolean("enabled") && config.optBoolean("keepBluetoothOn"),
                    signal.optBoolean("connected"), !signal.isNull("rawRssi"), state,
                    signal.optLong("observedAtElapsedMs", -1), confirmedDisconnection,
                    connectionKnown, radioOn, phone.firstConnectedElapsedMs < 0,
                    phone.generationStartedElapsedMs, proofFresh ? phone.lastProofElapsedMs : -1,
                    evidence.lastNearEvidenceElapsedMs));
        }
        return states;
    }

    /** Caller holds STATE; signal only, never an actuator or a vehicle power command. */
    private static void updateProximityAutomationLocked(long now) throws Exception {
        syncAutomationRosterLocked();
        AutomationMotion motion = AUTOMATION_MOTION;
        boolean motionFresh = BluetoothProximityDecisionGuard.fresh(motion.observed, now, 10_000);
        // No published transition during movement. Throw away the old visit AND the
        // accumulated Bluetooth evidence so stopping in P cannot replay a driving-time
        // Near (or turn a dead phone into an Away). New parked samples must requalify.
        if (motionFresh && com.overdrive.app.remoteaccess.ProximityAutomationState.moving(
                motion.movementBlockReason)) {
            PROXIMITY_AUTOMATION.holdWhileMoving();
            lastAutomationMovementAt = now;
            automationUnconfirmedSince = -1;
            for (PhoneState phone : PHONES.values())
                automationPhoneLocked(phone).discard("moving");
            return;
        }
        boolean safe = motionFresh && com.overdrive.app.remoteaccess.ProximityAutomationState.safeForPresence(
                motion.power, motion.movementBlockReason);
        boolean enabled = RemoteAccessSettings.publishesPresence(effectiveConfig);
        // An unconfirmed gate read (legacy gear freshness race, GPS gap) is no evidence either
        // way: hold the published state and the visit until it outlasts one evidence lease.
        if (enabled && !safe) {
            if (automationUnconfirmedSince < 0) automationUnconfirmedSince = now;
            if (now - automationUnconfirmedSince < effectiveConfig.optLong("staleMs")) return;
        } else {
            automationUnconfirmedSince = -1;
        }
        boolean near = false, away = false;
        java.util.function.BooleanSupplier departing = () -> false;
        if (enabled && safe) {
            java.util.List<MultiPhoneProximityPolicy.Observation> phones = automationPhoneDepartureStates(now);
            long staleMs = effectiveConfig.optLong("staleMs");
            int power = motion.power;
            departing = () -> automationPhonesStillDepartingLocked(phones, now, staleMs, power);
            noteAutomationPhoneHoldsLocked(phones, now, staleMs);
            // An expired collector/phone lease invalidates the earlier visit even if
            // a future source generation reports all phones Away after the restart.
            for (PhoneState phone : PHONES.values()) {
                if (phone.profile.optBoolean("enabled") && !BluetoothProximityDecisionGuard.fresh(
                        automationPhoneLocked(phone).lastAcceptedElapsedMs, now, staleMs)) {
                    PROXIMITY_AUTOMATION.forgetVisit();
                    break;
                }
            }
            near = MultiPhoneProximityPolicy.anyConfirmedNear(phones, now, staleMs);
            away = MultiPhoneProximityPolicy.allAway(phones, now, staleMs);
            if (away) {
                boolean fobDetection = config.optBoolean("keyFobEnabled") && KeyFobAccessMonitor.platformSupported();
                boolean fobConfigured = fobDetection && config.optBoolean("keyFobLockEnabled");
                boolean fobDetected = fobDetection && (hasFreshKeyFobApproach(now) || hasFreshKeyFobPresence(now));
                // allowsLock requires power=0. While on, omit ONLY the optional absence
                // wait for the read-only signal; a detected physical key still vetoes.
                boolean waitForKey = motion.power == 0 && effectiveConfig.optBoolean(
                        RemoteAccessSettings.LOCK_WAITS_FOR_KEY_ABSENCE_KEY,
                        RemoteAccessSettings.LOCK_WAITS_FOR_KEY_ABSENCE_DEFAULT);
                away = MultiPhoneProximityPolicy.consensus(true, fobDetected,
                        RemoteAccessSettings.lockWithKeyInside(effectiveConfig),
                        RemoteAccessSettings.phonePriority(effectiveConfig), fobConfigured,
                        waitForKey, fobConfigured && keyFobPresence.allowsLock(now), phones, now, staleMs);
            }
        }
        // After driving, phones requalify Near: hold the published state for one evidence lease
        // instead of Near -> Unknown -> Near at every stop in Park.
        if (lastAutomationMovementAt >= 0) {
            if (enabled && safe && near) {
                lastAutomationMovementAt = -1;
            } else if (enabled && safe && now - lastAutomationMovementAt < effectiveConfig.optLong("staleMs")) {
                return;
            } else {
                lastAutomationMovementAt = -1;
            }
        }
        // Disabled or uncertain motion also invalidates the prior visit. A stale
        // collector must not leave a departure latched indefinitely.
        if (!enabled || !safe) PROXIMITY_AUTOMATION.forgetVisit();
        String next = PROXIMITY_AUTOMATION.observe(near, away, now, departing);
        if (next != null) PROXIMITY_AUTOMATION_EVENTS.addLast(next);
    }

    /** Caller holds STATE. Feed each phone's latest sample to its Away hold, in PHONES order. */
    private static void noteAutomationPhoneHoldsLocked(
            java.util.List<MultiPhoneProximityPolicy.Observation> phones, long now, long staleMs) throws Exception {
        int index = 0;
        for (PhoneState phone : PHONES.values()) {
            MultiPhoneProximityPolicy.Observation observation = phones.get(index++);
            AutomationPhoneEvidence evidence = automationPhoneLocked(phone);
            Object raw = evidence.signal.opt("rawRssi");
            evidence.hold.note(MultiPhoneProximityPolicy.awayForLock(observation, now, staleMs),
                    observation.connected, evidence.lastAcceptedElapsedMs,
                    raw instanceof Number ? ((Number) raw).intValue() : null,
                    phone.profile.optInt("awayThreshold", -24));
        }
    }

    /**
     * Caller holds STATE. Whether a started Away may ride out this reading: the key half of the Away
     * consensus still passes (same inputs as its call above), and every enabled phone is still
     * confirmed away or still reads as leaving. {@code phones} is automationPhoneDepartureStates(),
     * in PHONES order.
     */
    private static boolean automationPhonesStillDepartingLocked(
            java.util.List<MultiPhoneProximityPolicy.Observation> phones, long now, long staleMs, int power) {
        try {
            boolean fobDetection = config.optBoolean("keyFobEnabled") && KeyFobAccessMonitor.platformSupported();
            boolean fobConfigured = fobDetection && config.optBoolean("keyFobLockEnabled");
            boolean fobDetected = fobDetection && (hasFreshKeyFobApproach(now) || hasFreshKeyFobPresence(now));
            boolean waitForKey = power == 0 && effectiveConfig.optBoolean(
                    RemoteAccessSettings.LOCK_WAITS_FOR_KEY_ABSENCE_KEY,
                    RemoteAccessSettings.LOCK_WAITS_FOR_KEY_ABSENCE_DEFAULT);
            if (!MultiPhoneProximityPolicy.keysAllowAway(fobDetected,
                    RemoteAccessSettings.lockWithKeyInside(effectiveConfig), fobConfigured, waitForKey,
                    fobConfigured && keyFobPresence.allowsLock(now))) return false;
            boolean any = false;
            int index = 0;
            for (PhoneState phone : PHONES.values()) {
                MultiPhoneProximityPolicy.Observation observation = phones.get(index++);
                if (!observation.enabled) continue;
                any = true;
                if (MultiPhoneProximityPolicy.awayForLock(observation, now, staleMs)) continue;
                AutomationPhoneEvidence evidence = automationPhoneLocked(phone);
                JSONObject signal = evidence.signal;
                Double median = signal.isNull("departureFilteredRssi") ? null
                        : signal.optDouble("departureFilteredRssi", Double.POSITIVE_INFINITY);
                if (!evidence.hold.leaving(signal.optString("state", "UNKNOWN"), signal.optString("reason", ""),
                        signal.optString("candidate", "UNKNOWN"), median,
                        phone.profile.optInt("awayThreshold", -24))) return false;
            }
            return any;
        } catch (Exception unavailable) {
            return false;
        }
    }

    /** Drain in evidence order; never hold STATE while entering the automation engine. */
    private static void publishProximityAutomation() {
        synchronized (AUTOMATION_PUBLICATION) {
            while (true) {
                String next;
                synchronized (STATE) { next = PROXIMITY_AUTOMATION_EVENTS.pollFirst(); }
                if (next == null) return;
                try {
                    com.overdrive.app.automation.Automations.update(
                            com.overdrive.app.automation.condition.BydEvent.PROXIMITY_PRESENCE, next, true);
                } catch (Throwable unavailable) {
                    com.overdrive.app.daemon.CameraDaemon.log(
                            "Proximity: automation publication unavailable: "
                                    + unavailable.getClass().getSimpleName());
                }
            }
        }
    }

    /** Caller holds STATE. Do not expose an actuator-capable signal on detection-only platforms. */
    private static boolean keyFobAutomationEnabledLocked() {
        return effectiveConfig.optBoolean("enabled") && effectiveConfig.optBoolean("keyFobEnabled")
                && !effectiveConfig.optBoolean("dryRun", true) && !RemoteAccessSettings.actionsLocked()
                && !com.overdrive.app.camera.DiLink100Platform.isByd100f()
                && !(com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()
                        && RemoteAccessSettings.keyFobD50fExperiment(effectiveConfig))
                && !UnifiedConfigManager.isVehicleOnOnlyMode()
                && !com.overdrive.app.config.ServiceModeFeatureGate.isPaused("proximity");
    }

    /** Read the latest evidence under STATE, then enter Automations outside that lock. */
    private static void publishKeyFobAutomation() {
        try {
            if (!com.overdrive.app.automation.Automations.isEventReferenced(
                    com.overdrive.app.automation.condition.BydEvent.KEY_FOB_PROXIMITY)) return;
            synchronized (AUTOMATION_PUBLICATION) {
                String value;
                long deadline;
                boolean lost;
                synchronized (STATE) {
                    KEY_FOB_AUTOMATION.bind(keyFob, effectiveConfig.optLong("revision"));
                    if (!keyFobAutomationEnabledLocked()) KEY_FOB_AUTOMATION.clear();
                    value = KEY_FOB_AUTOMATION.current(SystemClock.elapsedRealtime());
                    deadline = KEY_FOB_AUTOMATION.expiresAt();
                    lost = KEY_FOB_AUTOMATION.sourceLost();
                }
                long now = SystemClock.elapsedRealtime();
                if (lost) {
                    com.overdrive.app.automation.Automations.update(
                            com.overdrive.app.automation.condition.BydEvent.KEY_FOB_PROXIMITY, "unknown", true);
                } else if ("unknown".equals(value) || deadline <= now) {
                    com.overdrive.app.automation.Automations.expireState(
                            com.overdrive.app.automation.condition.BydEvent.KEY_FOB_PROXIMITY);
                } else {
                    com.overdrive.app.automation.Automations.updateExpiring(
                            com.overdrive.app.automation.condition.BydEvent.KEY_FOB_PROXIMITY, value,
                            System.currentTimeMillis() + deadline - now);
                }
            }
        } catch (Throwable unavailable) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: key fob automation publication unavailable: "
                    + unavailable.getClass().getSimpleName());
        }
    }

    private static boolean lockConsensus(boolean phoneDeparture, long now) {
        if (phoneDeparture) {
            for (PhoneState phone : PHONES.values()) {
                if (!phone.profile.optBoolean("enabled")) continue;
                if (phone.switchOffVisit.awaitingDeparture()) return false;
                com.overdrive.app.remoteaccess.SwitchOffRadioDropCarry carry = SWITCH_OFF_CARRY.get(phone);
                if (carry != null && carry.requiresLockGuard()
                        && !carry.lockEvidenceValid(now, lastDoorActivityElapsed)) return false;
            }
        }
        boolean fobDetection = config.optBoolean("keyFobEnabled") && KeyFobAccessMonitor.platformSupported();
        boolean fobConfigured = fobDetection && config.optBoolean("keyFobLockEnabled");
        if (RemoteAccessSettings.lockWithKeyInside(effectiveConfig) || RemoteAccessSettings.phonePriority(effectiveConfig))
            return priorityLockConsensus(phoneDeparture, now, fobDetection, fobConfigured);
        if (fobDetection && (hasFreshKeyFobApproach(now) || hasFreshKeyFobPresence(now))) return false;
        // 20 Oct: a phone departure waits for confirmed key absence only with lockWaitsForKeyAbsence (Advanced,
        // off by default and in normal mode); the fresh key approach/presence veto above still applies.
        return MultiPhoneProximityPolicy.canLock(phoneDeparture,
                !phoneDeparture || (fobConfigured && RemoteAccessSettings.lockWaitsForKeyAbsence(effectiveConfig)),
                fobConfigured && keyFobPresence.allowsLock(now), phoneDepartureStates(), now,
                effectiveConfig.optLong("staleMs"));
    }

    /** lockConsensus with phone priority or key-inside consent on (see MultiPhoneProximityPolicy.consensus). */
    private static boolean priorityLockConsensus(boolean phoneDeparture, long now, boolean fobDetection,
                                                 boolean fobConfigured) {
        boolean keyDetected = fobDetection && (hasFreshKeyFobApproach(now) || hasFreshKeyFobPresence(now));
        boolean keyInside = RemoteAccessSettings.lockWithKeyInside(effectiveConfig);
        boolean fobAway = fobConfigured && keyFobPresence.allowsLock(now);
        boolean consensus = MultiPhoneProximityPolicy.consensus(phoneDeparture, keyDetected, keyInside,
                RemoteAccessSettings.phonePriority(effectiveConfig), fobConfigured,
                effectiveConfig.optBoolean(RemoteAccessSettings.LOCK_WAITS_FOR_KEY_ABSENCE_KEY,
                        RemoteAccessSettings.LOCK_WAITS_FOR_KEY_ABSENCE_DEFAULT),
                fobAway, phoneDepartureStates(), now, effectiveConfig.optLong("staleMs"));
        // A CAN detection is fresh for only 5 s, so a key left inside is often not "detected": with the
        // consent, a phone lock latches unless the key search confirmed the key gone.
        if (consensus && phoneDeparture && keyInside && !fobAway) KEY_INSIDE.noteKeyBypass(now);
        return consensus;
    }

    /** Phone priority would veto a keyfob departure lock now: a trusted phone is confirmed Near. Caller holds STATE. */
    private static boolean phonePriorityVetoesFobLock(long now) {
        return RemoteAccessSettings.phonePriority(effectiveConfig)
                && MultiPhoneProximityPolicy.anyConfirmedNear(phoneDepartureStates(), now,
                        effectiveConfig.optLong("staleMs"));
    }

    /** The key-inside latch holds only while its consent is on; turning the consent off clears it. */
    private static boolean keyInsideHolds(JSONObject settings) {
        if (!RemoteAccessSettings.lockWithKeyInside(settings)) {
            if (KEY_INSIDE.clear())
                com.overdrive.app.daemon.CameraDaemon.log("Proximity: key-inside lock cleared reason=setting_off");
            return false;
        }
        return KEY_INSIDE.latched();
    }

    private static boolean hasFreshKeyFobPresence(long now) {
        KeyFobPresenceEvaluator.Snapshot presence = keyFobPresence.current(now);
        return presence.fresh && "PRESENT".equals(presence.state);
    }

    private static boolean hasFreshKeyFobApproach(long now) {
        KeyFobEventEvaluator.Snapshot passive = keyFob.current(now);
        return passive.fresh && "NEAR".equals(passive.state);
    }

    /** A2: a lock OverDrive dispatched and confirmed was gated by confirmed cabin absence (lockConsensus),
     *  so it is the car's own "key not found": seed the away_to_near rail with a 15 s quiet period. */
    private static void seedKeyFobArmingAfterProximityLock(ActionDecision decision) {
        if (DiLink5Platform.isSelected()) return;
        // Locked past a detected key: the key is inside, so absence must not be seeded.
        if (decision.requiresBluetooth && KEY_INSIDE.onPhoneLockDispatched(SystemClock.elapsedRealtime())
                || KEY_INSIDE.latched()) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: fob armingSeeded source=" + decision.source
                    + " skipped=key_left_inside");
            return;
        }
        try {
            boolean applied;
            long quietMs;
            synchronized (STATE) {
                refreshSettings();
                if (keyFobAutomationEnabledLocked()) {
                    KEY_FOB_AUTOMATION.bind(keyFob, effectiveConfig.optLong("revision"));
                    KEY_FOB_AUTOMATION.confirmedLock(SystemClock.elapsedRealtime(),
                            RemoteAccessSettings.postLockQuietMs(effectiveConfig));
                }
                if (!config.optBoolean("keyFobEnabled") || !KeyFobAccessMonitor.platformSupported()
                        || !config.optBoolean("keyFobLockEnabled")) return;
                // S4 (18 Oct): the quiet period is the postLockQuietMs setting (10 s default), read live
                // from the effective configuration; KeyFobEventEvaluator.POST_LOCK_QUIET_MS stays the
                // evaluator's own default.
                quietMs = RemoteAccessSettings.postLockQuietMs(effectiveConfig);
                applied = keyFob.seedAbsence(SystemClock.elapsedRealtime(), quietMs);
            }
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: fob armingSeeded source=" + decision.source
                    + " applied=" + applied + " quietMs=" + quietMs);
        } catch (Throwable ignored) {
            // Seeding is an optimisation on the confirmed path; it must never surface an error.
        }
    }

    /**
     * A3: a phone departure whose only blocker is that the car is already locked (the key search is
     * paused while locked) says so instead of blaming a nearby key; otherwise today's text. Decision
     * logic is unchanged: this only picks the recorded message.
     */
    private static String phoneLockBlockedText() {
        try {
            synchronized (STATE) {
                if (config.optBoolean("keyFobEnabled") && config.optBoolean("keyFobLockEnabled")
                        && "presence_search_paused_locked".equals(
                                keyFobPresence.current(SystemClock.elapsedRealtime()).reason))
                    return "Driver door is already locked; the key fob search is paused while locked";
                // M4 (18 Oct): when a phone, not the fob, vetoed the consensus, name it and say why.
                if (phoneVetoesLock(SystemClock.elapsedRealtime()))
                    return blockingPhoneText(SystemClock.elapsedRealtime());
            }
        } catch (Throwable ignored) {
            // Fall through to the existing text.
        }
        return "Every active Bluetooth phone must confirm Away; a nearby key prevents locking";
    }

    /**
     * M4: the fob rules of lockConsensus did not block (no fresh fob approach or presence, and a
     * configured fob search allows locking) and at least one enabled phone fails the lock
     * consensus. Caller holds STATE; text selection only, no decision or state change.
     */
    private static boolean phoneVetoesLock(long now) {
        boolean fobDetection = config.optBoolean("keyFobEnabled") && KeyFobAccessMonitor.platformSupported();
        boolean fobConfigured = fobDetection && config.optBoolean("keyFobLockEnabled");
        if (fobDetection && (hasFreshKeyFobApproach(now) || hasFreshKeyFobPresence(now))) return false;
        if (fobConfigured && !keyFobPresence.allowsLock(now)) return false;
        return blockingPhoneText(now) != null;
    }

    /**
     * M4: names the first enabled phone (roster order) that fails the lock consensus and the
     * reason it does, or null when every enabled phone is Away. The phone name reaches the Activity
     * list and the daemon action log, as the owner asked for.
     */
    private static String blockingPhoneText(long now) {
        java.util.List<MultiPhoneProximityPolicy.Observation> states = phoneDepartureStates();
        long staleMs = effectiveConfig.optLong("staleMs");
        int index = 0;
        for (PhoneState phone : PHONES.values()) {
            MultiPhoneProximityPolicy.Observation observation = index < states.size() ? states.get(index) : null;
            index++;
            if (observation == null || !observation.enabled
                    || MultiPhoneProximityPolicy.awayForLock(observation, now, staleMs)) continue;
            String name = phone.profile.optString("name", "Trusted phone");
            if (observation.connected && observation.state == ProximityEvaluator.State.NEAR)
                return name + " is near";
            if (observation.connected)
                return name + " is connected but not confirmed away";
            if (observation.neverConnected) {
                long sinceMs = observation.monitorStartedElapsedMs < 0 ? 0
                        : Math.max(0, now - observation.monitorStartedElapsedMs);
                String since = sinceMs >= 60_000 ? sinceMs / 60_000 + " min" : sinceMs / 1_000 + " s";
                return name + " has not connected since " + since + "; bring it to the car once or disable it";
            }
            return name + " is disconnected but not confirmed away";
        }
        return null;
    }

    /**
     * Key-inside latch bookkeeping from a fob observation (caller holds STATE): a key search that confirmed
     * absence voids a pending bypass, the car seen unlocked clears the latch, and the car seen locked right
     * after OverDrive's own lock that passed a detected key sets it.
     */
    private static void noteKeyInsideObservation(int driverLock, JSONObject settings,
                                                 KeyFobPresenceEvaluator.Snapshot presence) {
        boolean latched = keyInsideHolds(settings);
        if (!RemoteAccessSettings.lockWithKeyInside(settings)) return;
        long now = SystemClock.elapsedRealtime();
        if (presence != null && presence.lockCandidate) KEY_INSIDE.cancelBypass();
        if (driverLock == 1) {
            if (KEY_INSIDE.onCarSeenUnlocked(now))
                com.overdrive.app.daemon.CameraDaemon.log("Proximity: key-inside lock cleared reason=car_unlocked");
        } else if (driverLock == 2 && "lock".equals(lastActionKind) && lastActionElapsed >= 0
                && now - lastActionElapsed <= com.overdrive.app.remoteaccess.KeyInsideLock.BYPASS_WINDOW_MS
                && !latched && KEY_INSIDE.onPhoneLockDispatched(now)) {
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: key-inside lock set reason=car_locked");
        }
    }

    /** #1860: when the latest proximity unlock went out (elapsed realtime), for owner-unlock attribution. */
    private static volatile long proximityUnlockDispatchedAtMs = Long.MAX_VALUE;

    /**
     * #1860: a confirmed unlock the owner performed (key button or door handle after our command) is
     * recorded as theirs, not as OverDrive's. Returns true when it recorded the outcome.
     */
    private static boolean recordOwnerUnlockIfAny(ActionDecision decision, JSONObject settings) throws Exception {
        if (!"unlock".equals(decision.action)) return false;
        String kind = com.overdrive.app.remoteaccess.OwnerUnlockSignal.since(proximityUnlockDispatchedAtMs);
        if (kind == null) return false;
        String text = com.overdrive.app.remoteaccess.OwnerUnlockSignal.outcomeText(kind);
        decision.satisfied();
        recordAction(decision.action, "unconfirmed", text);
        notifyOutcome(decision, settings, "unconfirmed", text);
        return true;
    }

    /** B4: make sure door edges are observed from the first proximity unlock on; idempotent, never throws. */
    private static void noteProximityUnlockDispatched(BydDataCollector collector) {
        if (KEY_INSIDE.clear())
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: key-inside lock cleared reason=unlock_sent");
        if (doorOpenObserverRegistered) return;
        try {
            collector.addDoorStateListener(DOOR_OPEN_OBSERVER);
            doorOpenObserverRegistered = true;
        } catch (Throwable ignored) {
            // Without door edges the grace simply lasts the full configured relockGraceMs.
        }
    }

    /** Register door edges for the optional parked-radio latch without marking an unlock dispatch. */
    private static void registerDoorOpenObserver(BydDataCollector collector) {
        if (DiLink5Platform.isSelected() || doorOpenObserverRegistered) return;
        try {
            collector.addDoorStateListener(DOOR_OPEN_OBSERVER);
            doorOpenObserverRegistered = true;
        } catch (Throwable ignored) {
            // Without door edges the safe-zone override remains unavailable.
        }
    }

    /** An explicit user/automation Bluetooth-ON command supersedes the parked safe-zone latch. */
    public static void noteBluetoothExplicitlyEnabled() {
        synchronized (STATE) {
            parkedBluetoothLockConfirmed = false;
            parkedBluetoothDepartureOnly = false;
            parkedBluetoothLockConfirmedAtElapsedMs = -1;
            parkedBluetoothSafeZoneDisableDirective = false;
            parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
            parkedBluetoothExplicitOnOverride = true;
        }
    }

    /**
     * Only this process may authorize parked Bluetooth suppression: it owns the
     * confirmed phone-lock latch, selected zone geometry and GPS snapshots.
     * Unknown power/location/door/lock state always returns the normal keep-alive path.
     */
    private static boolean computeParkedBluetoothSafeZoneDisable(int power) {
        if (power != 0) {
            synchronized (STATE) {
                parkedBluetoothLockConfirmed = false;
                parkedBluetoothDepartureOnly = false;
                parkedBluetoothLockConfirmedAtElapsedMs = -1;
                parkedBluetoothSafeZoneDisableDirective = false;
                parkedBluetoothSafeZoneDirectiveAtElapsedMs = -1;
                parkedBluetoothExplicitOnOverride = false;
            }
            return false;
        }
        final JSONObject settingsSnapshot;
        final long lockConfirmedAt;
        final boolean departureOnly;
        synchronized (STATE) {
            try {
                refreshSettings();
                if (!config.optBoolean("enabled") || !config.optBoolean("lockEnabled")
                        || !config.optBoolean("keepBluetoothOn")
                        || !config.optBoolean("parkedBluetoothSafeZoneEnabled")) {
                    // reset() stays frozen: the option or a prerequisite switched off forgets the latch here.
                    parkedBluetoothLockConfirmed = false;
                    parkedBluetoothDepartureOnly = false;
                    parkedBluetoothLockConfirmedAtElapsedMs = -1;
                    parkedBluetoothExplicitOnOverride = false;
                    return false;
                }
                if (parkedBluetoothLockConfirmed
                        && !(config + "|" + presenceModeGeneration).equals(parkedBluetoothLockConfirmedScope)) {
                    // Any settings or mode change since the walk-away lock voids it (the old reset() hook).
                    parkedBluetoothLockConfirmed = false;
                    parkedBluetoothDepartureOnly = false;
                    parkedBluetoothLockConfirmedAtElapsedMs = -1;
                    return false;
                }
                // #715: with the key left inside, the phone is the only automatic way back in.
                if (parkedBluetoothExplicitOnOverride
                        || UnifiedConfigManager.isVehicleOnOnlyMode()
                        || !parkedBluetoothLockConfirmed || lastObservedPower != 0
                        || parkedBluetoothLockConfirmedAtElapsedMs <= 0
                        || RemoteAccessSettings.lockWithKeyInside(config) && KEY_INSIDE.latched())
                    return false;
                lockConfirmedAt = parkedBluetoothLockConfirmedAtElapsedMs;
                departureOnly = parkedBluetoothDepartureOnly;
                if (lastDoorOpenedElapsed >= lockConfirmedAt) {
                    parkedBluetoothLockConfirmed = false;
                    parkedBluetoothDepartureOnly = false;
                    parkedBluetoothLockConfirmedAtElapsedMs = -1;
                    return false;
                }
                settingsSnapshot = new JSONObject(effectiveConfig.toString());
            } catch (Throwable unavailable) {
                return false;
            }
        }
        // A departure-only latch has no lock to lose, so door edges are its return signal on every platform.
        if ((departureOnly || !DiLink5Platform.isSelected()) && !doorOpenObserverRegistered) return false;
        // Verify the live vehicle before consulting GPS so an unlock/door-open cycle
        // outside the selected zones also invalidates the old walk-away confirmation.
        if (departureOnly ? !parkedClosuresShut() : !parkedVehicleStillLocked()) {
            synchronized (STATE) {
                parkedBluetoothLockConfirmed = false;
                parkedBluetoothDepartureOnly = false;
                parkedBluetoothLockConfirmedAtElapsedMs = -1;
            }
            return false;
        }
        ProximitySafeZonePolicy.Result safeZones = safeZoneSnapshot(settingsSnapshot);
        if (!safeZones.shouldDisableBluetooth()) return false;
        synchronized (STATE) {
            try {
                refreshSettings();
                if (!parkedBluetoothLockConfirmed || lastObservedPower != 0
                        || parkedBluetoothLockConfirmedAtElapsedMs != lockConfirmedAt
                        || parkedBluetoothDepartureOnly != departureOnly
                        || config.optLong("revision") != settingsSnapshot.optLong("revision")) return false;
                if (lastDoorOpenedElapsed >= lockConfirmedAt) {
                    parkedBluetoothLockConfirmed = false;
                    parkedBluetoothDepartureOnly = false;
                    parkedBluetoothLockConfirmedAtElapsedMs = -1;
                    return false;
                }
                return safeZones.shouldDisableBluetooth();
            } catch (Throwable unavailable) {
                return false;
            }
        }
    }

    /** Read live lock and all bodywork closures outside STATE; unavailable data fails open. */
    private static boolean parkedVehicleStillLocked() {
        try {
            BydDataCollector collector = BydDataCollector.getInstance();
            int lockState = DiLink5Platform.isSelected()
                    ? collector.readDiLink5GateDoorLockEvidence().state
                    : collector.readDoorLockState();
            if (lockState != BydDataCollector.DOOR_STATE_LOCK) return false;
            return parkedClosuresShut();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** All six bodywork closures read shut; the lock state is not read. Unavailable data fails open. */
    private static boolean parkedClosuresShut() {
        try {
            int[] doors = BydDataCollector.getInstance().readAllDoorOpenStates();
            return doors != null && doors.length >= 6
                    && DiLink5GateActuationPolicy.doorBlockReason(doors) == null;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Status is a short-lived snapshot of the last camera-daemon relay decision. */
    private static boolean cachedParkedBluetoothSafeZoneDisable(int power) {
        if (power != 0) return false;
        synchronized (STATE) {
            long age = SystemClock.elapsedRealtime() - parkedBluetoothSafeZoneDirectiveAtElapsedMs;
            return parkedBluetoothSafeZoneDisableDirective
                    && parkedBluetoothSafeZoneDirectiveAtElapsedMs >= 0
                    && age >= 0 && age <= 15_000L
                    && config.optBoolean("enabled") && config.optBoolean("lockEnabled")
                    && config.optBoolean("keepBluetoothOn")
                    && config.optBoolean("parkedBluetoothSafeZoneEnabled")
                    && !UnifiedConfigManager.isVehicleOnOnlyMode()
                    && parkedBluetoothLockConfirmed
                    && parkedBluetoothLockConfirmedAtElapsedMs > 0
                    && lastObservedPower == 0
                    && lastDoorOpenedElapsed < parkedBluetoothLockConfirmedAtElapsedMs;
        }
    }

    /** Existing in-memory geometry and GPS only; never starts a GPS service or observer. */
    private static ProximitySafeZonePolicy.Result safeZoneSnapshot(JSONObject settings) {
        boolean master = settings.optBoolean("enabled");
        boolean lock = settings.optBoolean("restrictLockToOutsideSafeZones");
        boolean unlock = settings.optBoolean("restrictUnlockToOutsideSafeZones");
        boolean bluetooth = settings.optBoolean("parkedBluetoothSafeZoneEnabled");
        java.util.List<String> ids = new java.util.ArrayList<>();
        JSONArray selected = settings.optJSONArray("proximitySafeZoneIds");
        if (selected != null) for (int i = 0; i < selected.length(); i++)
            ids.add(selected.optString(i, ""));
        java.util.List<ProximitySafeZonePolicy.Zone> zones = new java.util.ArrayList<>();
        ProximitySafeZonePolicy.Fix position = null, parked = null;
        try {
            // A configured selection can be labeled from existing memory even
            // while disabled. The default empty selection does no zone work.
            if (!ids.isEmpty()) for (com.overdrive.app.surveillance.SafeLocationManager.ZoneSnapshot zone
                    : com.overdrive.app.surveillance.SafeLocationManager.getInstance().getGeometrySnapshot()) {
                zones.add(new ProximitySafeZonePolicy.Zone(zone.id, zone.name,
                        zone.latitude, zone.longitude, zone.radiusMeters, zone.geometryValid));
            }
            if (master && (lock || unlock || bluetooth)) {
                com.overdrive.app.monitor.GpsMonitor.GpsFixSnapshot fix =
                        com.overdrive.app.monitor.GpsMonitor.getInstance().getFixSnapshot();
                if (fix != null && fix.hasLocation())
                    position = new ProximitySafeZonePolicy.Fix(fix.latitude, fix.longitude,
                            fix.accuracy, com.overdrive.app.monitor.GpsMonitor.fixAgeMs(fix));
                com.overdrive.app.monitor.ParkedPosition.Fix standing =
                        ProximitySafeZonePolicy.liveUsable(position) ? null
                                : com.overdrive.app.monitor.ParkedPosition.get().current();
                if (standing != null)
                    parked = new ProximitySafeZonePolicy.Fix(standing.latitude, standing.longitude,
                            standing.accuracyM,
                            standing.ageMs(SystemClock.elapsedRealtime(), System.currentTimeMillis()),
                            standing.driftM);
            }
        } catch (Exception unavailable) {
            position = null;
            parked = null;
            zones.clear();
        }
        return ProximitySafeZonePolicy.evaluate(master, lock, unlock, bluetooth, ids, zones, position, parked);
    }

    private static String safeZoneMessage(String reason) {
        switch (reason) {
            case "inside_safe_zone": return "Automatic action paused inside a selected safe zone";
            case "safe_zone_boundary": return "Automatic action paused near a safe-zone boundary";
            case "safe_zone_missing": return "A selected safe zone was removed; review the safe-zone selection";
            case "safe_zone_invalid": return "Selected safe-zone geometry is unavailable or invalid";
            case "no_safe_zones_selected": return "Choose a safe zone before restricting automatic actions";
            case "gps_fix_stale": return withoutParkedPosition("Automatic action paused because the GPS fix is stale");
            case "gps_accuracy_poor": return withoutParkedPosition("Automatic action paused because GPS accuracy is insufficient");
            case "disabled": return "Proximity is disabled";
            default: return withoutParkedPosition("Automatic action paused until a fresh, reliable GPS position is available");
        }
    }

    private static String withoutParkedPosition(String message) {
        try {
            return message + "; no parked position ("
                    + com.overdrive.app.monitor.ParkedPosition.get().unavailableReason() + ")";
        } catch (Throwable unavailable) {
            return message;
        }
    }

    private static void notifyOutcome(ActionDecision decision, JSONObject settings,
                                      String result, String reason) {
        RemoteAccessNotifications.publish(settings.optLong("revision"), decision.action, result, reason,
                decision.deviceName, decision.source);
    }

    private static void recordAction(String action, String result, String message) throws Exception {
        // S2: a confirm job remembers the last result it recorded (its log line; whether a terminal
        // outcome exists when its sequence is cut short). Thread-confined, no lock needed.
        Thread current = Thread.currentThread();
        if (current instanceof ConfirmJob) ((ConfirmJob) current).lastResult = result;
        synchronized (STATE) {
            long now = SystemClock.elapsedRealtime();
            boolean repeatableStatus = "blocked".equals(result) || "dry_run".equals(result)
                    || "confirmed".equals(result) && message.startsWith("Driver door is already ");
            if (repeatableStatus && action.equals(lastAction.optString("action"))
                    && result.equals(lastAction.optString("status"))
                    && message.equals(lastAction.optString("reason"))
                    && lastRecordedActionElapsed >= 0 && now >= lastRecordedActionElapsed
                    && now - lastRecordedActionElapsed < 60_000) return;
            lastRecordedActionElapsed = now;
            lastAction = new JSONObject().put("action", action).put("status", result).put("reason", message)
                    .put("timestampMs", System.currentTimeMillis()).put("confirmationScope", "driver_door");
            // Display-only translation code beside the unchanged English reason.
            com.overdrive.app.remoteaccess.RemoteAccessMessageCodes.annotate(lastAction, "reason", message);
            event("action", message);
            EVENTS.peekFirst().put("action", action).put("result", result);
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: action=" + action
                    + " result=" + result + " reason=" + message);
        }
    }
    private static void event(String type, String message) throws Exception {
        EVENTS.addFirst(com.overdrive.app.remoteaccess.RemoteAccessMessageCodes.annotate(new JSONObject().put("timestampMs", System.currentTimeMillis())
                .put("type", type).put("message", message), "message", message));
        while (EVENTS.size() > 40) EVENTS.removeLast();
        if (!"action".equals(type))
            com.overdrive.app.daemon.CameraDaemon.log("Proximity: event=" + type + " reason=" + message);
        changed();
    }
    private static void changed() { sequence++; STATE.notifyAll(); }
    private static JSONObject error(String message) throws Exception {
        return com.overdrive.app.remoteaccess.RemoteAccessMessageCodes.annotate(new JSONObject().put("success", false).put("error", message), "error", message);
    }
    private static long queryLong(String path, String key, long fallback) {
        String[] pieces = path.split("\\?", 2);
        if (pieces.length == 2) for (String part : pieces[1].split("&"))
            if (part.startsWith(key + "=")) try { return Long.parseLong(part.substring(key.length() + 1)); }
            catch (NumberFormatException ignored) {}
        return fallback;
    }
    private static void rememberNonce(String nonce, long timestamp) {
        long cutoff = System.currentTimeMillis() - RemoteDevViewBridgeAuth.MAX_CLOCK_SKEW_MS;
        Iterator<Map.Entry<String, Long>> iterator = NONCES.entrySet().iterator();
        while (iterator.hasNext()) if (iterator.next().getValue() < cutoff) iterator.remove();
        if (NONCES.containsKey(nonce)) throw new SecurityException("Observation replay refused");
        if (NONCES.size() >= 512) throw new SecurityException("Too many signal envelopes");
        NONCES.put(nonce, timestamp);
    }
}
