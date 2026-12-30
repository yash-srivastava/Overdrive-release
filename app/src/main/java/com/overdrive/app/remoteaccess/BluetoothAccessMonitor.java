package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Build;
import android.os.IInterface;
import android.os.SystemClock;
import android.util.Log;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.remote.RemoteDevViewBridgeAuth;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.util.DaemonHttpClient;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.OutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Arrays;
import java.util.Collections;
import java.lang.reflect.Field;

/**
 * Collector in the real app process, controlled by the existing authenticated bridge.
 * Disabled means no feature worker, receiver, timer, scan, wake lock or GATT client.
 */
public final class BluetoothAccessMonitor {
    private static final String TAG = "BluetoothAccessMonitor";
    private static final long CONNECTED_INTERVAL_MS = 1000;
    private static volatile BluetoothAccessMonitor instance;
    private final JSONObject config;
    private final Context context;
    private final String instanceId = UUID.randomUUID().toString();
    private final List<PhoneWorker> workers = new ArrayList<>();
    private final AtomicInteger activeWorkers = new AtomicInteger();
    private final BluetoothPhoneReconnectController reconnect;
    private final PhoneBeaconScan beacons;
    /** Parked phones are linked without hands-free, so calls and music stay on them. */
    private final boolean plainLink;
    private volatile boolean running = true;
    private PoweredParkedCabin poweredCabin;

    static JSONObject poweredCabinSample() {
        return poweredCabinSample(false);
    }

    private static JSONObject poweredCabinSample(boolean learning) {
        BluetoothAccessMonitor monitor = instance;
        if (monitor == null || !monitor.running || !monitor.config.optBoolean(RemoteAccessSettings.POWERED_PARKED)
                || !DiLink5Platform.isSelected() || !UnifiedConfigManager.cachedUserSelectedVehicleModelIs("sealion7"))
            return null;
        synchronized (monitor) {
            if (!monitor.running) return null;
            String problem = PoweredParkedCabin.accessProblem(monitor.context);
            if (problem != null && !learning) {
                try { return new JSONObject().put("unavailable", problem); }
                catch (org.json.JSONException invalid) { return null; }
            }
            if (monitor.poweredCabin == null) monitor.poweredCabin = new PoweredParkedCabin();
            return monitor.poweredCabin.read(monitor.context, problem, learning);
        }
    }

    private BluetoothAccessMonitor(Context context, JSONObject config, PhoneBeaconScan beacons) {
        this.config = config;
        this.context = context.getApplicationContext();
        this.beacons = beacons;
        JSONArray phones = RemoteAccessSettings.effective(config).optJSONArray("phones");
        if (phones != null) for (int i = 0; i < phones.length(); i++) {
            JSONObject phone = phones.optJSONObject(i);
            if (phone != null && phone.optBoolean("enabled")) workers.add(new PhoneWorker(phone));
        }
        activeWorkers.set(workers.size());
        List<String> approvedPhones = new ArrayList<>();
        for (PhoneWorker worker : workers) approvedPhones.add(worker.address);
        plainLink = RemoteAccessSettings.parkedPhoneAudioOff(config) && ParkedPlainLink.supported();
        if (plainLink) ParkedPlainLink.load(this.context);
        reconnect = new BluetoothPhoneReconnectController(approvedPhones,
                new AndroidBluetoothPhoneReconnect(this.context, plainLink), this::reconnectBlockReason,
                new BluetoothPhoneReconnectController.Clock() {
                    @Override public long elapsedRealtime() { return SystemClock.elapsedRealtime(); }
                    @Override public long wallTimeMillis() { return System.currentTimeMillis(); }
                });
    }

    static boolean hasCollector() { return instance != null; }

    /** One startup read; a disabled feature never schedules a config poll. */
    public static void resumeIfEnabled(Context context) {
        if (RemoteAccessSettings.read().optBoolean("enabled")
                && !com.overdrive.app.config.ServiceModeFeatureGate.isPausedInConfig("proximity")) {
            try {
                JSONObject result = command(context, new JSONObject().put("operation", "apply"));
                if (!result.optBoolean("success"))
                    Log.w(TAG, "Monitoring could not resume: " + result.optString("error", "unavailable"));
            } catch (Exception unavailable) {
                Log.w(TAG, "Monitoring could not resume: " + unavailable.getClass().getSimpleName());
            }
        }
    }

    public static synchronized JSONObject command(Context context, JSONObject request) throws Exception {
        String operation = request.optString("operation");
        if ("devices".equals(operation))
            return new JSONObject().put("success", true).put("devices", devices());
        if ("beacon".equals(operation)) {
            UnifiedConfigManager.forceReload();
            PhoneBeaconScan scan = instance == null ? new PhoneBeaconScan(context) : instance.beacons;
            return new JSONObject().put("success", scan.configure(RemoteAccessSettings.read().getJSONArray("phones"), request));
        }
        if ("apply".equals(operation)) {
            // Service Mode stops both app-process collectors without touching the
            // user's saved trusted phones, keyfobs or master toggle.
            if (com.overdrive.app.config.ServiceModeFeatureGate.isPausedInConfig("proximity")) {
                stop();
                KeyFobAccessMonitor.stop();
                KeyFobDi5Probe.stop("service_mode");
                return new JSONObject().put("success", true).put("paused", true)
                        .put("runtime", runtime(context))
                        .put("keyFobRuntime", KeyFobAccessMonitor.runtime());
            }
            JSONObject settings = RemoteAccessSettings.read();
            KeyFobAccessMonitor.apply(context, settings);
            // #2370: the DiLink 5 detection test has its own switch; it does not need the master switch.
            KeyFobDi5Probe.apply(context, settings);
            JSONArray phones = settings.getJSONArray("phones");
            boolean hasEnabledPhone = false;
            for (int i = 0; i < phones.length(); i++)
                hasEnabledPhone |= phones.getJSONObject(i).optBoolean("enabled");
            if (instance != null && (!settings.optBoolean("enabled")
                    || !settings.optBoolean("keepBluetoothOn")
                    || !hasEnabledPhone
                    || !sameMonitorConfig(settings, instance.config)
                    || !instance.running)) stop();
            if (settings.optBoolean("enabled") && instance != null && !instance.running)
                return new JSONObject().put("success", false).put("error", "Previous monitor is still stopping")
                        .put("runtime", runtime(context));
            PhoneBeaconScan scan = instance == null ? new PhoneBeaconScan(context) : instance.beacons;
            if (instance == null) scan.configure(phones, null);
            if (settings.optBoolean("enabled") && settings.optBoolean("keepBluetoothOn")
                    && hasEnabledPhone && instance == null) {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                BondedSnapshot paired = readBonded(adapter);
                boolean radioOn = radioOn(adapter);
                for (int i = 0; i < phones.length(); i++) {
                    JSONObject phone = phones.getJSONObject(i);
                    if (phone.optBoolean("enabled")
                            && BluetoothMonitorStartupPolicy.decide(radioOn, paired.available,
                                paired.find(phone.getString("address")) != null)
                                == BluetoothMonitorStartupPolicy.Decision.REJECT_UNPAIRED) {
                        Log.w(TAG, "Monitoring rejected: a trusted phone is no longer paired");
                        return new JSONObject().put("success", false).put("error", "A trusted phone is no longer paired")
                                .put("runtime", runtime(context));
                    }
                }
                instance = new BluetoothAccessMonitor(context, settings, scan);
                for (PhoneWorker worker : instance.workers) worker.thread.start();
                Log.i(TAG, "Monitoring started for " + instance.workers.size()
                        + " trusted phone(s); radio=" + (radioOn ? "on" : "waiting"));
            }
            if (instance != null && instance.running) armProcessKeepAlive(context);
            return new JSONObject().put("success", true).put("runtime", runtime(context))
                    .put("keyFobRuntime", KeyFobAccessMonitor.runtime()).put("devices", devices());
        }
        if ("stop".equals(operation)) {
            stop();
            KeyFobAccessMonitor.stop();
            return new JSONObject().put("success", true).put("runtime", runtime(context))
                    .put("keyFobRuntime", KeyFobAccessMonitor.runtime());
        }
        return new JSONObject().put("success", false).put("error", "Unknown monitor operation");
    }

    /**
     * The collector only samples while this process lives, and nothing used to keep it
     * alive on proximity's own account: it free-rode on the surveillance daemon's
     * revival chain, so with the daemon off there was no keep-alive at all and a killed
     * process left the feature silently dead. Enabling proximity now arms the same two
     * mechanisms directly.
     *
     * <p>Gate G6 is deliberately untouched. {@code schedule(context)} reads
     * {@code isVehicleOnOnlyMode()} itself and cancels rather than arms in that mode, so
     * this adds no parked wake-ups where the user asked for none — proximity is already
     * ineligible there anyway ({@code eligible} requires {@code !isVehicleOnOnlyMode()}).
     */
    private static void armProcessKeepAlive(Context context) {
        try {
            com.overdrive.app.services.DaemonKeepaliveService.Companion
                    .start(context.getApplicationContext());
        } catch (Throwable unavailable) {
            Log.w(TAG, "Keep-alive service unavailable: " + unavailable.getClass().getSimpleName());
        }
        try {
            com.overdrive.app.receiver.ProcessRevivalReceiver.Companion
                    .schedule(context.getApplicationContext());
        } catch (Throwable unavailable) {
            Log.w(TAG, "Revival alarms unavailable: " + unavailable.getClass().getSimpleName());
        }
    }

    public static synchronized void stop() {
        BluetoothAccessMonitor current = instance;
        if (current == null) return;
        current.running = false;
        synchronized (current) {
            if (current.poweredCabin != null) current.poweredCabin.close();
        }
        current.beacons.close();
        current.reconnect.stop();
        restoreParkedPhoneAudio(current.context);
        Log.i(TAG, "Monitoring stopping for " + current.workers.size() + " trusted phone(s)");
        for (PhoneWorker worker : current.workers) {
            worker.thread.interrupt();
            if (worker.departureScan != null) worker.departureScan.stop();
            HttpURLConnection connection = worker.relay;
            if (connection != null) connection.disconnect();
            worker.releaseReader();
        }
        long deadline = SystemClock.elapsedRealtime() + 2000;
        for (PhoneWorker worker : current.workers) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            try { worker.thread.join(remaining); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); break; }
        }
        boolean stopped = true;
        for (PhoneWorker worker : current.workers) stopped &= !worker.thread.isAlive();
        if (stopped) instance = null;
    }

    /** True while a running collector keeps this parked phone's audio on the phone. */
    static boolean parkedPhoneAudioWanted(Context context, String address) {
        BluetoothAccessMonitor current = instance;
        if (current == null || !current.running) return false;
        boolean watched = false;
        for (PhoneWorker worker : current.workers) watched |= worker.address.equalsIgnoreCase(address);
        if (!watched) return false;
        try {
            JSONObject persisted = RemoteAccessSettings.read();
            return persisted.optBoolean("enabled") && persisted.optBoolean("keepBluetoothOn")
                    && RemoteAccessSettings.parkedPhoneAudioOff(persisted)
                    && !com.overdrive.app.config.ServiceModeFeatureGate.isPausedInConfig("proximity")
                    && parkedPower(context, null) == 0;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Vehicle power, where remote climate in a parked, empty car still counts as off. */
    static int parkedPower(Context context, Integer known) {
        int power = known != null ? known : VehiclePowerReader.readNow(context);
        return power > 0 && AcParkedProximity.allowsUnlockFromAppProcess(power) ? 0 : power;
    }

    /** App start: undo a parked-audio change a crash or kill left behind. Never blocks. */
    public static void restoreParkedPhoneAudioOnStartup(Context context) {
        AndroidParkedPhoneAudio.restoreOnStartup(context);
    }

    private static void restoreParkedPhoneAudio(Context context) {
        try {
            AndroidParkedPhoneAudio.shared(context)
                    .restoreAllAsync(address -> parkedPhoneAudioWanted(context, address));
        } catch (Throwable unavailable) {
            Log.w(TAG, "Parked phone audio restore unavailable: " + unavailable.getClass().getSimpleName());
        }
    }

    private static JSONObject runtime(Context context) throws Exception {
        BluetoothAccessMonitor current = instance;
        JSONObject radio = SharedBluetoothKeepAliveController.runtime(context);
        boolean registered = false;
        boolean stopping = false;
        if (current != null) for (PhoneWorker worker : current.workers)
            {
                registered |= worker.reader != null && worker.reader.isRegistered();
                stopping |= !current.running && worker.thread.isAlive();
            }
        return new JSONObject().put("active", current != null && current.running)
                .put("readerRegistered", registered)
                .put("phoneCount", current == null ? 0 : current.workers.size())
                .put("radioOwned", radio.optBoolean("radioOwned"))
                .put("bluetoothKeepAlive", radio.optBoolean("enabled"))
                .put("bluetoothRuntime", radio).put("cleanupPending", stopping);
    }

    private static boolean sameMonitorConfig(JSONObject first, JSONObject second) {
        try {
            JSONObject a = new JSONObject(first.toString()), b = new JSONObject(second.toString());
            // Radio intent is shared across pages. Changing it never creates a
            // second sampler; each tick reads the common controller.
            a.remove("keepBluetoothOn");
            b.remove("keepBluetoothOn");
            return a.toString().equals(b.toString());
        } catch (Exception invalid) { return false; }
    }

    /** Reads shared consent and this monitor's generation again at each reconnect boundary. */
    private String reconnectBlockReason() {
        if (!running) return "master_off";
        try {
            UnifiedConfigManager.forceReload();
            JSONObject persisted = RemoteAccessSettings.read();
            if (!running || !persisted.optBoolean("enabled")
                    || com.overdrive.app.config.ServiceModeFeatureGate.isPausedInConfig("proximity")) return "master_off";
            if (!sameMonitorConfig(persisted, config)) return "settings_changed";
            if (!persisted.optBoolean("keepBluetoothOn")) return "shared_bluetooth_off";
            if (UnifiedConfigManager.isVehicleOnOnlyMode()) return "vehicle_on_only";
            int power = VehiclePowerReader.readNow(context);
            // Remote preconditioning only: keep sampling so an arrival can
            // unlock. This runs in the app process, so the remote session is
            // read from the daemon over the loopback channel (cached, see
            // AcParkedProximity). A departure sampled here still cannot lock:
            // dispatch keeps the strict power gate for locks.
            if (power > 0 && AcParkedProximity.allowsUnlockFromAppProcess(power)) return null;
            return power == 0 ? null : power > 0 ? "vehicle_on" : "power_unknown";
        } catch (Throwable unavailable) { return "settings_unavailable"; }
    }

    private JSONObject reconnectSnapshot(String address) throws Exception {
        BluetoothPhoneReconnectController.Snapshot value = reconnect.snapshot(address);
        JSONObject json = new JSONObject().put("state", value.state).put("reason", value.reason)
                .put("lastAttemptMs", value.lastAttemptMs).put("retryInMs", value.retryInMs)
                .put("attemptCount", value.attemptCount)
                .put("errorStage", value.errorStage).put("errorClass", value.errorClass)
                .put("failures", reconnect.failures(address));
        beacons.describe(address, json);
        if (plainLink) json.put("link", ParkedPlainLink.describe(address))
                .put("linkEnd", ParkedPlainLink.lastEnd(address)).put("linkServices", ParkedPlainLink.services(address));
        if (!value.errorDetail.isEmpty()) json.put("errorDetail", value.errorDetail);
        return json;
    }

    /** Consent is reread at each native connection-proof boundary. */
    private boolean collectorAuthorized() {
        if (!running) return false;
        try {
            UnifiedConfigManager.forceReload();
            JSONObject persisted = RemoteAccessSettings.read();
            return running && !com.overdrive.app.config.ServiceModeFeatureGate.isPausedInConfig("proximity")
                    && persisted.optBoolean("enabled")
                    && persisted.optBoolean("keepBluetoothOn")
                    && sameMonitorConfig(persisted, config);
        } catch (Exception | LinkageError unavailable) { return false; }
    }

    private final class PhoneWorker {
        private final String address;
        private final Thread thread;
        private volatile BluetoothRssiReader reader;
        private volatile HttpURLConnection relay;
        private long observationSequence;
        private long nextDiagnosticAt;
        private String lastDiagnostic;
        // This worker's latest camera-daemon safe-zone directive; never shared with another phone's worker.
        private boolean safeZoneBluetoothDisable;
        private boolean poweredVisitActive;
        private long safeZoneBluetoothDirectiveAtElapsedMs = -1L;

        private final DepartureScan departureScan;
        private long retreatAt = -1;

        PhoneWorker(JSONObject phone) {
            address = phone.optString("address");
            departureScan = config.optBoolean(RemoteAccessSettings.SEALION7_REQUIRE_AWAY_BEFORE_DISCONNECT)
                    && config.optBoolean("lockEnabled") && DiLink5Platform.isSelected()
                    ? new DepartureScan(address, phone.optInt("nearThreshold", -12)) : null;
            thread = new Thread(this::collect, "OverDrive-Proximity-" + workers.size());
            thread.setDaemon(true);
        }

    private void collect() {
        try {
            while (running && !Thread.currentThread().isInterrupted()) {
                long cycleStartedMs = SystemClock.elapsedRealtime();
                // Restores/imports also revoke monitoring without relying on a web client.
                JSONObject persisted = RemoteAccessSettings.read();
                if (com.overdrive.app.config.ServiceModeFeatureGate.isPausedInConfig("proximity")
                        || !persisted.optBoolean("enabled") || !persisted.optBoolean("keepBluetoothOn")
                        || !sameMonitorConfig(persisted, config)) {
                    Log.i(TAG, "Phone worker stopping: " + (persisted.optBoolean("enabled")
                            ? "settings changed" : "master off"));
                    break;
                }
                Integer raw = null;
                boolean connected = false;
                String reason = "disconnected";
                BluetoothConnectionStateReader.Snapshot connectionProof =
                        BluetoothConnectionStateReader.Snapshot.unknown("connection_state_unavailable");
                BluetoothAdapter observedAdapter = null;
                // The post-relay safe-zone reconcile reuses this sample's power read and lease state.
                Integer radioPower = null;
                JSONObject radioAfter = null;
                try {
                    JSONObject radio = SharedBluetoothKeepAliveController.runtime(context);
                    if (radio.optBoolean("enabled") || radio.optBoolean("radioOwned")
                            || radio.optBoolean("cleanupPending") || radio.optBoolean("safeZoneDisabled")) {
                        int power = VehiclePowerReader.readNow(context);
                        radioAfter = SharedBluetoothKeepAliveController.reconcile(context, power == 0, power > 0, false);
                        radioPower = power;
                        if (radio.optBoolean("safeZoneDisabled") && !radioAfter.optBoolean("safeZoneDisabled"))
                            reconnect.radioRestored();
                    }
                    observedAdapter = BluetoothAdapter.getDefaultAdapter();
                    connectionProof = BluetoothConnectionStateReader.read(
                            context, observedAdapter, address,
                            BluetoothAccessMonitor.this::collectorAuthorized);
                    connected = connectionProof.connected();
                    if (!connectionProof.connectionReadKnown) {
                        releaseReader();
                        reason = connectionProof.reason;
                    } else if (!connected) {
                        releaseReader();
                        if (connectionProof.unprovenLink) reason = "link_not_encrypted";
                    } else {
                        BluetoothRssiReader current = reader;
                        if (current == null) {
                            synchronized (this) {
                                if (!running) break;
                                current = new BluetoothRssiReader(context, address);
                                reader = current;
                            }
                        }
                        raw = current.read();
                        reason = raw == null ? "rssi_unavailable" : "reading";
                        if (raw == null) releaseReader();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable unavailable) {
                    releaseReader();
                    reason = unavailable instanceof UnsupportedOperationException
                            ? "unsupported_platform" : "rssi_unavailable";
                }
                long observedAtElapsedMs = SystemClock.elapsedRealtime();
                if (!running || Thread.currentThread().isInterrupted()) break;
                if (!collectorAuthorized()) break;
                // RSSI registration/read may wait. Do not publish native proof
                // across a radio, adapter or committed-mode change during it.
                try {
                    DiLink5Platform.ActiveModeSnapshot mode = DiLink5Platform.currentActiveModeSnapshot();
                    if (observedAdapter == null
                            || observedAdapter != BluetoothAdapter.getDefaultAdapter()
                            || observedAdapter.getState() != BluetoothAdapter.STATE_ON
                            || !connectionProof.matchesCommittedMode(mode)) {
                        connectionProof = BluetoothConnectionStateReader.Snapshot.unknown(
                                "connection_binding_changed");
                        raw = null;
                        connected = false;
                        reason = connectionProof.reason;
                        releaseReader();
                    }
                } catch (Exception | LinkageError unavailable) {
                    connectionProof = BluetoothConnectionStateReader.Snapshot.unknown(
                            "connection_state_unavailable");
                    raw = null;
                    connected = false;
                    reason = connectionProof.reason;
                    releaseReader();
                }
                if (plainLink) followPlainLink(connectionProof, connected, radioPower);
                if (departureScan != null)
                    retreatAt = departureScan.update(observedAdapter, radioPower, raw, connectionProof);
                beacons.update(observedAdapter, radioPower);
                boolean expedite = beacons.take(address, connectionProof.connectionReadKnown && !connected);
                try { reconnect.tick(address, connected, expedite); }
                catch (Throwable unavailable) { reconnect.stopAfterUnexpectedFailure(unavailable); }
                if (!running || Thread.currentThread().isInterrupted()) break;
                submitParkedPhoneAudio(persisted, radioPower, connected, connectionProof);
                reportDiagnostic(reason);
                boolean directiveReceived = publish(raw, connected, reason, observedAtElapsedMs, connectionProof, radioPower);
                // A successful authenticated relay response refreshes the camera-daemon
                // decision. Watchdog reconciles carry no decision and cannot overwrite it.
                // Only a live directive or suppression lease needs this second reconcile,
                // and it reuses the power read taken before sampling.
                try {
                    if (directiveReceived && (safeZoneBluetoothDisable || radioAfter != null
                            && (radioAfter.optBoolean("safeZoneDisabled")
                                    || radioAfter.optBoolean("safeZoneDirectiveActive")))) {
                        int power = radioPower != null ? radioPower : VehiclePowerReader.readNow(context);
                        JSONObject after = SharedBluetoothKeepAliveController.reconcile(
                                context, power == 0, power > 0, false, true, safeZoneBluetoothDisable,
                                safeZoneBluetoothDirectiveAtElapsedMs);
                        if (radioAfter != null && radioAfter.optBoolean("safeZoneDisabled")
                                && !after.optBoolean("safeZoneDisabled")) reconnect.radioRestored();
                    }
                } catch (Throwable unavailable) {
                    // The watchdog and next phone tick retry; stale directives expire in the shared lease.
                }
                // Include native checks and reporting in both sample budgets.
                // Connected phones need fresh samples for approach confirmation;
                // keep powered visits and unproven links on the connected sampling cadence.
                // reconnect.tick independently enforces the shared three-second retry spacing.
                long intervalMs = connected || connectionProof.unprovenLink || poweredVisitActive ? CONNECTED_INTERVAL_MS
                        : BluetoothPhoneReconnectController.RETRY_INTERVAL_MS;
                long sleepMs = Math.max(100, intervalMs
                        - (SystemClock.elapsedRealtime() - cycleStartedMs));
                if (connected || !connectionProof.connectionReadKnown || !beacons.scanning(address)) {
                    Thread.sleep(sleepMs);
                } else {
                    long deadline = SystemClock.elapsedRealtime() + sleepMs;
                    if (beacons.awaitHint(address, deadline)) {
                        // Keep the normal evidence schedule. Only the paired reconnect may run early.
                        try {
                            BluetoothConnectionStateReader.Snapshot live = BluetoothConnectionStateReader.read(
                                    context, BluetoothAdapter.getDefaultAdapter(), address,
                                    BluetoothAccessMonitor.this::collectorAuthorized);
                            if (beacons.take(address, live.connectionReadKnown && !live.connected()
                                    && VehiclePowerReader.readNow(context) == 0)) {
                                reconnect.tick(address, false, true);
                            }
                        } catch (RuntimeException | LinkageError unavailable) {
                            // The regular tick still owns recovery.
                        }
                        Thread.sleep(Math.max(0, deadline - SystemClock.elapsedRealtime()));
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            releaseReader();
            if (departureScan != null) departureScan.stop();
            if (activeWorkers.decrementAndGet() == 0) {
                running = false;
                synchronized (BluetoothAccessMonitor.this) {
                    if (poweredCabin != null) poweredCabin.close();
                }
                beacons.close();
                reconnect.stop();
                restoreParkedPhoneAudio(context);
                Log.i(TAG, "Monitoring workers stopped");
            }
        }
    }

    /**
     * Drops a plain link Bluetooth no longer has, adds one beside a connection the parked car made in another way or
     * where one just ended with the phone here, and gives the phone back to the car at power-on.
     */
    private void followPlainLink(BluetoothConnectionStateReader.Snapshot proof, boolean connected, Integer knownPower) {
        try {
            if (proof.radioReadKnown && !proof.radioOn
                    || proof.connectionReadKnown && !connected && !proof.unprovenLink) ParkedPlainLink.lost(address);
            boolean link = connected ? ParkedPlainLink.shouldJoin(address)
                    : proof.connectionReadKnown && ParkedPlainLink.shouldRelink(address);
            if (!link && !ParkedPlainLink.inUse(address)) return;
            int power = parkedPower(context, knownPower);
            if (power <= 0) {
                if (link && reconnectBlockReason() == null) ParkedPlainLink.link(context, address, connected);
                return;
            }
            ParkedPlainLink.forgetRefusals(address);
            if (ParkedPlainLink.takeForHandBack(address)) AndroidParkedPhoneAudio.handBack(context, address);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Plain phone link unavailable: " + unavailable.getClass().getSimpleName());
        }
    }

    /**
     * Hands this tick to the parked-audio guard, which works on its own thread. Its result never
     * feeds back into proximity: a failure here cannot block sampling, locking or unlocking.
     */
    private void submitParkedPhoneAudio(JSONObject persisted, Integer knownPower, boolean connected,
            BluetoothConnectionStateReader.Snapshot proof) {
        try {
            final Integer power = knownPower;
            AndroidParkedPhoneAudio.shared(context).submit(address,
                    RemoteAccessSettings.parkedPhoneAudioOff(persisted),
                    () -> running && instance == BluetoothAccessMonitor.this,
                    () -> parkedPower(context, power), connected,
                    !plainLink || !ParkedPlainLink.accepted(address) ? ParkedPhoneAudioGuard.Link.NONE
                            : ParkedPlainLink.held(address) ? ParkedPhoneAudioGuard.Link.HELD
                            : ParkedPlainLink.known(address) && !connected && !proof.unprovenLink
                                    && proof.connectionReadKnown && proof.radioOn
                                    ? ParkedPhoneAudioGuard.Link.KNOWN : ParkedPhoneAudioGuard.Link.AWAY);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Parked phone audio unavailable: " + unavailable.getClass().getSimpleName());
        }
    }

    private void reportDiagnostic(String reason) {
        BluetoothPhoneReconnectController.Snapshot state = reconnect.snapshot(address);
        String diagnostic = reason + "; reconnect=" + state.reason
                + (state.errorStage.isEmpty() ? "" : "; stage=" + state.errorStage)
                + (state.errorClass.isEmpty() ? "" : "; error=" + state.errorClass);
        long now = SystemClock.elapsedRealtime();
        if (!diagnostic.equals(lastDiagnostic) && now >= nextDiagnosticAt) {
            lastDiagnostic = diagnostic;
            nextDiagnosticAt = now + 30_000;
            Log.i(TAG, "Phone observation: " + diagnostic);
        }
    }

    private boolean publish(Integer raw, boolean connected, String reason, long observedAtElapsedMs,
            BluetoothConnectionStateReader.Snapshot connectionProof, Integer power) {
        HttpURLConnection connection = null;
        poweredVisitActive = false;
        try {
            JSONObject radio = SharedBluetoothKeepAliveController.runtime(context);
            JSONObject observation = new JSONObject().put("command", "remoteAccessObservation")
                    .put("instanceId", instanceId).put("observationSequence", ++observationSequence)
                    .put("revision", config.optLong("revision")).put("deviceAddress", address)
                    .put("rawRssi", raw == null ? JSONObject.NULL : raw)
                    .put("connected", connected).put("reason", reason)
                    .put("connectionReadKnown", connectionProof.connectionReadKnown)
                    .put("connectionState", connectionProof.connectionState)
                    .put("radioReadKnown", connectionProof.radioReadKnown)
                    .put("radioOn", connectionProof.radioOn)
                    .put("connectionObservedAtElapsedMs", connectionProof.connectionObservedAtElapsedMs)
                    .put("connectionModeGeneration", connectionProof.connectionModeGeneration)
                    .put("reconnect", reconnectSnapshot(address))
                    .put("parkedAudio", parkedAudioSnapshot())
                    .put("observedAtElapsedMs", observedAtElapsedMs)
                    .put("runtime", new JSONObject().put("active", running)
                            .put("readerRegistered", reader != null && reader.isRegistered())
                            .put("radioOwned", radio.optBoolean("radioOwned"))
                            .put("bluetoothKeepAlive", radio.optBoolean("enabled"))
                            .put("bluetoothRuntime", radio));
            if (config.optBoolean(RemoteAccessSettings.POWERED_PARKED) && (power == null || power > 0))
                observation.put("poweredCabin", poweredCabinSample(config.optBoolean("dryRun")));
            if (retreatAt >= 0) observation.put("bleRetreatAtElapsedMs", retreatAt);
            if (departureScan != null) observation.put("departureScan", departureScan.summary());
            byte[] bytes = RemoteDevViewBridgeAuth.sign(observation).getBytes(StandardCharsets.UTF_8);
            connection = DaemonHttpClient.open("/api/remote-access/relay", "POST", 1500, 7000);
            relay = connection;
            if (!running) return false;
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            int status = connection.getResponseCode();
            InputStream input = status >= 200 && status < 400
                    ? connection.getInputStream() : connection.getErrorStream();
            if (input == null) return false;
            JSONObject response;
            try (InputStream in = input; ByteArrayOutputStream bytesOut = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = in.read(buffer)) != -1) bytesOut.write(buffer, 0, count);
                response = new JSONObject(new String(bytesOut.toByteArray(), StandardCharsets.UTF_8));
            }
            if (!response.optBoolean("success")) return false;
            poweredVisitActive = response.optBoolean("poweredVisitActive");
            safeZoneBluetoothDisable = response.optBoolean("safeZoneBluetoothDisable", false);
            safeZoneBluetoothDirectiveAtElapsedMs = response.optLong("safeZoneBluetoothDirectiveAtElapsedMs", -1L);
            return safeZoneBluetoothDirectiveAtElapsedMs >= 0;
        } catch (Exception ignored) {
            // Daemon loss is unknown, never a departure. Only enabled ticks retry.
            return false;
        } finally {
            relay = null;
            if (connection != null) connection.disconnect();
        }
    }

    private JSONObject parkedAudioSnapshot() {
        try { return AndroidParkedPhoneAudio.shared(context).snapshot(address); }
        catch (Throwable unavailable) { return new JSONObject(); }
    }

    private synchronized void releaseReader() {
        BluetoothRssiReader current = reader;
        reader = null;
        if (current != null) current.close();
    }
    }

    public static JSONArray devices() throws Exception {
        JSONArray result = new JSONArray();
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return result;
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded != null) for (BluetoothDevice device : bonded) {
            String name = device.getName();
            result.put(new JSONObject().put("address", device.getAddress().toUpperCase(Locale.US))
                    .put("name", name == null || name.trim().isEmpty() ? "Paired device" : name)
                    .put("connected", adapter.isEnabled() && connected(device, adapter)));
        }
        return result;
    }

    static BluetoothDevice findBonded(String address) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        return readBonded(adapter).find(address);
    }

    /** Only a list of other paired devices proves it: a Bluetooth service that isn't ready lists none at all. */
    static boolean unpaired(String address) {
        BondedSnapshot paired = readBonded(BluetoothAdapter.getDefaultAdapter());
        return paired.available && paired.devices.iterator().hasNext() && paired.find(address) == null;
    }

    private static boolean radioOn(BluetoothAdapter adapter) {
        try { return adapter != null && adapter.getState() == BluetoothAdapter.STATE_ON; }
        catch (RuntimeException unavailable) { return false; }
    }

    private static final class BondedSnapshot {
        final boolean available;
        final Iterable<BluetoothDevice> devices;

        BondedSnapshot(boolean available, Iterable<BluetoothDevice> devices) {
            this.available = available;
            this.devices = devices;
        }

        BluetoothDevice find(String address) {
            for (BluetoothDevice device : devices)
                if (device != null && address.equalsIgnoreCase(device.getAddress())) return device;
            return null;
        }
    }

    private static BondedSnapshot readBonded(BluetoothAdapter adapter) {
        if (!radioOn(adapter)) return new BondedSnapshot(false, Collections.emptyList());
        try {
            Iterable<BluetoothDevice> devices;
            if (Build.VERSION.SDK_INT == 29) {
                // The API29 wrapper can return an empty set when its service is absent.
                // A direct Binder read preserves that failure as unknown instead of unpaired.
                Field field = BluetoothAdapter.class.getDeclaredField("mService");
                field.setAccessible(true);
                Object service = field.get(adapter);
                if (!(service instanceof IInterface) || ((IInterface) service).asBinder() == null
                        || !((IInterface) service).asBinder().isBinderAlive())
                    return new BondedSnapshot(false, Collections.emptyList());
                Object value = Class.forName("android.bluetooth.IBluetooth")
                        .getMethod("getBondedDevices").invoke(service);
                if (!(value instanceof BluetoothDevice[]))
                    return new BondedSnapshot(false, Collections.emptyList());
                devices = Arrays.asList((BluetoothDevice[]) value);
            } else {
                Set<BluetoothDevice> value = adapter.getBondedDevices();
                if (value == null) return new BondedSnapshot(false, Collections.emptyList());
                devices = value;
            }
            return radioOn(adapter) ? new BondedSnapshot(true, devices)
                    : new BondedSnapshot(false, Collections.emptyList());
        } catch (Exception unavailable) {
            return new BondedSnapshot(false, Collections.emptyList());
        }
    }

    static boolean connected(BluetoothDevice device, BluetoothAdapter adapter) {
        try { return Boolean.TRUE.equals(BluetoothDevice.class.getMethod("isConnected").invoke(device)); }
        catch (Exception ignored) {}
        try {
            Object values = adapter.getClass().getMethod("getConnectDevices").invoke(adapter);
            if (values instanceof Iterable) for (Object value : (Iterable<?>) values)
                if (value instanceof BluetoothDevice
                        && device.getAddress().equalsIgnoreCase(((BluetoothDevice) value).getAddress())) return true;
        } catch (Exception ignored) {}
        return false;
    }
}
