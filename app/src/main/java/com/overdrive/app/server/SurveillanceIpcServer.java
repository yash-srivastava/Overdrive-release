package com.overdrive.app.server;

import com.overdrive.app.storage.removable.RemovableStorageFs;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.remote.RemoteDevViewBridgeAuth;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * IPC server for surveillance configuration.
 * Listens on port 19877 for surveillance config commands from the app UI.
 * 
 * SOTA: Uses thread pool to prevent thread exhaustion under load.
 */
public class SurveillanceIpcServer implements Runnable {
    private static final String TAG = "SurveillanceIPC";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);
    private static final String DILINK5_INGRESS_SESSION = UUID.randomUUID().toString();
    private static final Map<String, Long> DILINK5_INGRESS_NONCES =
            new LinkedHashMap<>();
    private static final int DILINK5_INGRESS_NONCE_LIMIT = 512;
    
    private final int port;
    // volatile: written by the run() thread on every (re)bind, read+closed by
    // stop() on the shutdown thread. Without volatile, stop() could see a stale
    // reference and fail to close the LIVE listen socket — leaving accept()
    // blocked and the server thread leaked on shutdown. The rebind loop
    // reassigns this more often than the old single-shot bind, so safe
    // publication matters.
    private volatile ServerSocket serverSocket;
    private volatile boolean running = true;

    /** Consecutive bind failures, reset on a successful bind. */
    private int bindFailures;

    // Cached thread pool (not fixed): persistent clients (IMU + GPS sidecars,
    // peer daemons) now hold a worker blocked in readLine() for the life of
    // their connection, so a fixed-8 pool could be saturated by a handful of
    // long-lived holders + a burst of one-shot callers, starving the accept
    // dispatch. A cached pool grows on demand and reaps idle threads after 60s,
    // so steady state is ~one thread per live persistent connection plus
    // transient threads for one-shot commands — no artificial ceiling, no idle
    // cost when nothing is connected. Localhost JSON traffic, so thread count
    // stays small in practice (a few persistent + brief one-shots).
    private final ExecutorService threadPool = Executors.newCachedThreadPool();

    // ABRP integration references (set by CameraDaemon)
    private static volatile com.overdrive.app.abrp.AbrpConfig abrpConfig;
    private static volatile com.overdrive.app.abrp.AbrpTelemetryService abrpService;

    public static void setAbrpReferences(com.overdrive.app.abrp.AbrpConfig config, com.overdrive.app.abrp.AbrpTelemetryService service) {
        abrpConfig = config;
        abrpService = service;
    }

    /**
     * Reset path used by the bulk Reset Data feature: deletes the ABRP token,
     * persists the change, and stops the running telemetry service so cached
     * RAM credentials don't keep uploading after the user wiped them.
     * Mirrors the proven sequence in {@link #handleDeleteAbrpToken}.
     *
     * @return true if the reset ran (token cleared + persisted)
     */
    public static boolean resetAbrpForBulkWipe() {
        if (abrpConfig == null) return false;
        abrpConfig.deleteToken();
        abrpConfig.save();
        if (abrpService != null && abrpService.isRunning()) {
            abrpService.stop();
        }
        return true;
    }

    // MQTT integration reference (set by CameraDaemon)
    private static volatile com.overdrive.app.mqtt.MqttConnectionManager mqttManager;

    public static void setMqttManager(com.overdrive.app.mqtt.MqttConnectionManager manager) {
        mqttManager = manager;
    }

    /** Reconcile long-lived processes after any vehicle-mode transition. */
    public static void requestAppVehicleModeSync(
            String previousMode, String activeMode) {
        if (com.overdrive.app.camera.dilink5.DiLink5Platform
                .isSameMode(previousMode, activeMode)) {
            return;
        }
        if (isDiLink5Mode(previousMode) && !isDiLink5Mode(activeMode)) {
            com.overdrive.app.monitor.ChargingDetector.getInstance()
                    .clearExternalVerdict();
        }
        if (!isDiLink5Mode(previousMode) && isDiLink5Mode(activeMode)) {
            Thread grants = new Thread(() -> {
                if (!com.overdrive.app.util.BydDataCacheWhitelist
                        .applyViaDaemonWhenReady()) {
                    logger.warn("DiLink 5 background access was not applied: "
                            + com.overdrive.app.util.BydDataCacheWhitelist
                                    .getLastApplyFailure());
                }
            }, "DiLink5BackgroundAccess");
            grants.setDaemon(true);
            grants.start();
        }
        try {
            new ProcessBuilder(
                    "am",
                    "start-foreground-service",
                    "-a",
                    com.overdrive.app.services.DaemonKeepaliveService
                            .ACTION_VEHICLE_MODE_SYNC,
                    "-n",
                    "com.overdrive.app/.services.DaemonKeepaliveService",
                    "--es",
                    com.overdrive.app.services.DaemonKeepaliveService
                            .EXTRA_ACTIVE_MODE,
                    activeMode)
                    .start();
        } catch (Exception e) {
            logger.warn("Could not request app vehicle-mode sync: " + e.getMessage());
        }
    }

    private static final java.util.concurrent.ExecutorService di5AccSyncExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "DiLink5AccSync");
                t.setDaemon(true);
                return t;
            });

    private static final com.overdrive.app.byd.assist.DiLink5ProducerAccSync.DaemonDispatcher
            di5AccSyncDispatcher =
                    new com.overdrive.app.byd.assist.DiLink5ProducerAccSync.DaemonDispatcher(
                            new com.overdrive.app.byd.assist.DiLink5ProducerAccSync.Transport() {
                                @Override
                                public boolean isDiLink5Selected() {
                                    return com.overdrive.app.camera.dilink5.DiLink5Platform
                                            .isSelected();
                                }

                                @Override
                                public boolean isParkedShutdownMode() {
                                    return com.overdrive.app.config.UnifiedConfigManager
                                            .isParkedSentryHoldSuppressedSnapshot();
                                }

                                @Override
                                public boolean isAppProcessAlive() {
                                    return isDiLink5AppProcessAlive();
                                }

                                @Override
                                public boolean dispatch(boolean accOn) {
                                    return dispatchDiLink5AccSyncIntent(accOn);
                                }

                                @Override
                                public void sleepMs(long millis) {
                                    try {
                                        Thread.sleep(millis);
                                    } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                    }
                                }

                                @Override
                                public void onDeliveryFailed(boolean accOn, int attempts) {
                                    logger.warn("Could not notify app DI5 ACC state ("
                                            + accOn + ") after " + attempts + " attempts");
                                }
                            },
                            di5AccSyncExecutor);

    /**
     * Push the daemon's authoritative ACC state to the app-process DiLink 5 producer.
     *
     * <p>Some DiLink 5 firmwares do not deliver {@code com.byd.action.ACC_ON/ACC_OFF} broadcasts
     * to the app process, and the app UID cannot run {@code dumpsys car_service} to probe ACC on
     * its own — leaving {@code appAcc} permanently stuck at its cold {@code true} default. Coalesces
     * rapid flips so only the latest state is dispatched, retries once on failure or timeout, and
     * in Vehicle-ON-only parked-shutdown mode delivers {@code ACC OFF} whenever the app process is
     * alive (so the producer advances its ignition cycle and stands down) without cold-waking an
     * already-dead app.
     */
    public static void notifyDiLink5ProducerAccState(boolean accOn) {
        di5AccSyncDispatcher.notifyAccState(accOn);
    }

    /** Wait briefly for any in-flight DiLink 5 ACC sync push to finish before daemon shutdown. */
    public static void awaitPendingDiLink5AccSync(long timeoutMs) {
        di5AccSyncDispatcher.awaitIdle(timeoutMs);
    }

    private static boolean isDiLink5AppProcessAlive() {
        Process proc = null;
        try {
            proc = new ProcessBuilder("pidof", "com.overdrive.app")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            return finished && proc.exitValue() == 0;
        } catch (Exception e) {
            logger.debug("Could not probe com.overdrive.app liveness: " + e.getMessage());
            return false;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    private static boolean dispatchDiLink5AccSyncIntent(boolean accOn) {
        Process proc = null;
        try {
            proc = new ProcessBuilder(
                    "am",
                    "start-foreground-service",
                    "-a",
                    com.overdrive.app.services.DaemonKeepaliveService
                            .ACTION_DI5_ACC_SYNC,
                    "-n",
                    "com.overdrive.app/.services.DaemonKeepaliveService",
                    "--ez",
                    com.overdrive.app.services.DaemonKeepaliveService
                            .EXTRA_ACC_ON,
                    Boolean.toString(accOn))
                    .start();
            boolean finished = proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                logger.warn("Timed out notifying app DI5 ACC state (" + accOn + ")");
                return false;
            }
            int exit = proc.exitValue();
            if (exit != 0) {
                logger.warn("App DI5 ACC state notify (" + accOn + ") exited " + exit);
                return false;
            }
            return true;
        } catch (Exception e) {
            logger.warn("Could not notify app DI5 ACC state (" + accOn + "): "
                    + e.getMessage());
            return false;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
        }
    }

    private static boolean isDiLink5Mode(String mode) {
        return "dilink5".equalsIgnoreCase(mode);
    }

    // The server the daemon runs, for its own HTTP handlers' commands (dispatchInProcess).
    private static volatile SurveillanceIpcServer inProcess;

    /**
     * Runs {@code request} as a connection's command runs (handleCommand), for the daemon's own HTTP
     * handlers (ABRP and MQTT, through DaemonIpcHttpProxy). They used to send it over TCP to this same
     * process, which this port no longer takes from the shell UID; their HTTP routes have already
     * checked the caller. Null when no server runs.
     */
    static JSONObject dispatchInProcess(JSONObject request) {
        SurveillanceIpcServer server = inProcess;
        return server != null ? server.handleCommand(request, false) : null;
    }

    public SurveillanceIpcServer(int port) {
        this.port = port;
        inProcess = this;
    }
    
    @Override
    public void run() {
        // DURABILITY: bind in a RETRY loop, never let a bind failure kill the
        // server thread. This is the config-write + sidecar lifeline (port 19877):
        // app-process config writes route through it for atomic durability, and
        // the IMU/GPS sidecars + peer daemons hold persistent connections to it.
        // If the daemon crashes and respawns into a transient EADDRINUSE (the old
        // listen socket / a client connection still in TIME_WAIT from the killed
        // predecessor), a single-shot bind would throw, the thread would return,
        // and 19877 would stay DEAD for the entire life of this daemon process —
        // every app config write would silently fall back to the truncation-prone
        // local path and the sidecars could never reconnect. So we mirror the
        // proven TcpCommandServer/HttpServer pattern: outer while(running) loop,
        // setReuseAddress(true) BEFORE bind (the immediate-bind constructor can't
        // do that), BindException → sleep+retry, and a listen-socket error breaks
        // the inner accept loop to rebind rather than dying. Idempotent: the next
        // iteration closes any half-open serverSocket before re-binding.
        while (running) {
            try {
                if (serverSocket != null && !serverSocket.isClosed()) {
                    try { serverSocket.close(); } catch (Exception ignored) {}
                }
                ServerSocket ss = new ServerSocket();   // unbound — lets us set reuse first
                ss.setReuseAddress(true);
                ss.bind(new java.net.InetSocketAddress(
                        InetAddress.getByName("127.0.0.1"), port), 50);
                serverSocket = ss;
                bindFailures = 0;
                logger.info("Surveillance IPC server listening on 127.0.0.1:" + port);

                while (running && !serverSocket.isClosed()) {
                    try {
                        Socket client = serverSocket.accept();
                        // Offload to the cached thread pool (persistent clients
                        // hold a worker for their connection lifetime). If stop()
                        // raced us and called threadPool.shutdownNow(), execute()
                        // throws RejectedExecutionException — close the just-
                        // accepted client so its FD isn't leaked (matters only if
                        // stop() is ever used for an in-process restart; on the
                        // current SIGKILL/process-exit shutdown the kernel reclaims
                        // it anyway, but this keeps the pattern correct).
                        try {
                            threadPool.execute(() -> handleClient(client));
                        } catch (java.util.concurrent.RejectedExecutionException rej) {
                            try { client.close(); } catch (Exception ignored) {}
                        }
                    } catch (java.net.SocketException se) {
                        // Listen socket closed/errored (shutdown, or transient) —
                        // leave the accept loop and let the outer loop rebind
                        // (unless we're shutting down).
                        if (running) {
                            logger.warn("IPC accept socket error — rebinding: " + se.getMessage());
                        }
                        break;
                    } catch (Exception e) {
                        // Per-accept transient (e.g. EMFILE) — log and keep accepting.
                        if (running) {
                            logger.error("Error accepting client", e);
                        }
                    }
                }
                // Inner accept loop exited via a listen-socket SocketException
                // (not shutdown). Back off before the outer loop rebinds so a
                // recurring transient listener error can't hot-spin a core
                // (close→bind→accept→throw→repeat). Mirrors TcpCommandServer's
                // post-inner-loop sleep. Skipped on shutdown (running==false).
                if (running) {
                    sleepQuietly(1000);
                }
            } catch (java.net.BindException be) {
                // Port still held by a just-killed predecessor's TIME_WAIT, or a
                // racing respawn. Retry — do NOT die. The watchdog's respawn delay
                // plus this backoff comfortably exceeds localhost TIME_WAIT.
                if (running) {
                    logger.warn("IPC port " + port + " in use — retrying in 3s: " + be.getMessage());
                    // A second failure is not TIME_WAIT — name the holder once per episode.
                    if (++bindFailures == 2) {
                        logger.warn("IPC port " + port + " held by " + PortOwner.describe(port));
                    }
                    sleepQuietly(3000);
                }
            } catch (Exception e) {
                if (running) {
                    logger.error("IPC server bind/loop error — retrying in 3s", e);
                    sleepQuietly(3000);
                }
            }
        }
        // Clean shutdown exit.
        if (serverSocket != null && !serverSocket.isClosed()) {
            try { serverSocket.close(); } catch (Exception ignored) {}
        }
        logger.info("Surveillance IPC server stopped");
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
    
    private void handleClient(Socket client) {
        try {
            // The caller is the UID owning the peer socket, read at once while the client is
            // connected: the main app may send everything, the shell UID only what OverDrive's
            // daemons send (IpcCallerPolicy), any other UID nothing.
            int peerUid = PeerUid.of(client);
            IpcCallerPolicy.Caller caller = IpcCallerPolicy.callerOf(peerUid);
            if (caller == IpcCallerPolicy.Caller.REFUSED) {
                if (IpcCallerPolicy.logNow(peerUid, "connect", System.currentTimeMillis())) {
                    logger.warn("IPC: refused a connection from uid "
                            + (peerUid == PeerUid.UNKNOWN ? "unknown" : String.valueOf(peerUid))
                            + ": not OverDrive's app or daemons (logged once a minute)");
                }
                client.close();
                return;
            }
            // Read timeout: bounds how long a worker waits for the NEXT line on
            // an idle-but-open connection. A client that opens the socket and
            // never sends would otherwise pin a worker forever. 30s (raised
            // from 5s) accommodates persistent clients — the hot sidecars (IMU
            // ~10/s, GPS ~1/s) now hold ONE connection and stream many commands
            // over it instead of reconnecting per message, so the worker legitimately
            // blocks between bursts; 30s is well above their inter-message gap
            // yet still reaps a truly dead half-open socket. Per-message clients
            // are unaffected — they send one line, read the reply, close, and
            // our readLine() then returns null (EOF) so we exit the loop at once.
            client.setSoTimeout(30_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
            PrintWriter out = new PrintWriter(client.getOutputStream(), true);

            // Loop over newline-delimited commands so a single persistent socket
            // can carry a stream of requests. Backward-compatible with the old
            // one-shot clients: they close after one exchange → readLine() == null
            // → loop ends. This converts ~10 TCP connect/teardown per second
            // (IMU) + ~1/s (GPS) into ZERO once the connection is established.
            String line;
            while ((line = readClientLine(in)) != null) {
                // Skip blank/whitespace lines instead of feeding them to the
                // JSON parser. A connect-then-send-empty-line probe (and the
                // brief window between a client's connect and its first write)
                // yields "" here; new JSONObject("") throws
                // "End of input at character 0", which under the per-connection
                // loop was logged ~3x/sec as "Error handling client". Treat an
                // empty line as a keep-alive no-op, not a malformed command.
                if (line.trim().isEmpty()) {
                    continue;
                }
                // A browser's request (a page posting to this port from the app's own WebView) is never
                // a command, and its JSON body would otherwise run after its ignored head: close.
                if (looksLikeHttpRequest(line)) {
                    if (IpcCallerPolicy.logNow(peerUid, "http", System.currentTimeMillis())) {
                        logger.warn("IPC: closed an HTTP request from uid " + peerUid + " (logged once a minute)");
                    }
                    break;
                }
                // A SINGLE malformed command must not tear down the whole
                // (now persistent) connection or spam the log — catch per-line,
                // reply with an error, and keep serving the next command.
                try {
                    // IMU batches (about 10 a second while driving) in the sidecar's exact shape skip the
                    // JSON tree; any other line, or an odd batch, is parsed as JSON below.
                    com.overdrive.app.roadsense.detect.ImuFrameCodec.Decoded imuBatch =
                            caller == IpcCallerPolicy.Caller.MAIN_APP
                                    ? com.overdrive.app.roadsense.detect.ImuFrameCodec.decodeLine(line) : null;
                    if (imuBatch != null) {
                        handleImuBatch(imuBatch, out);
                        continue;
                    }
                    JSONObject request = new JSONObject(line);
                    boolean diLink5Authenticated = false;
                    if (request.has("signature") && request.has("request")) {
                        RemoteDevViewBridgeAuth.AuthenticatedRequest authenticated =
                                RemoteDevViewBridgeAuth.verify(line);
                        if (!rememberNonce(
                                authenticated.nonce,
                                authenticated.timestampMs)) {
                            throw new SecurityException("vehicle ingress replay rejected");
                        }
                        request = authenticated.request;
                        String signedCommand = request.optString("command", "");
                        if (!"DILINK5_TELEMETRY".equals(signedCommand)
                                && !"DILINK5_VEHICLE_EVENT".equals(signedCommand)
                                && !"DILINK5_DYNAMICS".equals(signedCommand)
                                && !"DILINK5_TURN".equals(signedCommand)
                                && !"DILINK5_HELLO".equals(signedCommand)) {
                            throw new SecurityException("signed command is not a vehicle ingress");
                        }
                        diLink5Authenticated = true;
                    }
                    String refusal = diLink5Authenticated ? null : IpcCallerPolicy.refusal(
                            caller, request.optString("command", ""), request);
                    if (refusal != null) {
                        String refused = request.optString("command", "");
                        if (refused.length() > 64) refused = refused.substring(0, 64) + "...";
                        if (IpcCallerPolicy.logNow(peerUid, refused, System.currentTimeMillis())) {
                            logger.warn("IPC: refused " + refused + " from uid " + peerUid + ": " + refusal
                                    + " (logged once a minute)");
                        }
                        JSONObject denied = new JSONObject();
                        denied.put("success", false);
                        denied.put("error", "Not permitted for this caller");
                        out.println(denied.toString());
                        continue;
                    }
                    if (caller == IpcCallerPolicy.Caller.MAIN_APP
                            && "DEBUG_STREAM".equals(request.optString("command"))) {
                        com.overdrive.app.diagnostics.DaemonFeed.serve(client, in, out, request);
                        return;
                    }
                    if ("DETERRENT_INPUT_CAPTURE".equals(
                            request.optString("command", ""))) {
                        handleDeterrentInputCapture(client, in, out, request);
                        return;
                    }
                    JSONObject response = handleCommand(request, diLink5Authenticated);
                    // handleCommand returns null for fire-and-forget streaming
                    // commands (IMU_BATCH ~10/s, UPDATE_GPS ~1/s) whose sidecar
                    // clients never read the reply — skip the per-message
                    // JSONObject build + toString + write syscall on the hot path,
                    // and stop accumulating unread ack bytes in the socket buffer.
                    if (response != null) {
                        out.println(response.toString());
                    }
                } catch (Exception invalid) {
                    logger.debug("IPC: ignoring invalid command line: "
                            + invalid.getMessage());
                }
            }

            client.close();
        } catch (java.net.SocketTimeoutException ste) {
            // Idle persistent client (no command within the window) or a stuck
            // half-open socket — close and free the worker. The client's
            // reconnect-on-failure path re-establishes when it next has data.
            try { client.close(); } catch (Exception ignored) {}
        } catch (Exception e) {
            logger.error("Error handling client", e);
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    // A peer that resets while we wait for its next command has disconnected,
    // just like EOF. Do not hide unrelated socket or command-handler failures.
    static String readClientLine(BufferedReader in) throws IOException {
        try {
            return in.readLine();
        } catch (SocketException e) {
            if ("Connection reset".equals(e.getMessage())
                    || "Connection reset by peer".equals(e.getMessage())) {
                return null;
            }
            throw e;
        }
    }

    /** An HTTP/1.x request line ("POST /x HTTP/1.1"): a method token, a space, and " HTTP/". */
    static boolean looksLikeHttpRequest(String line) {
        int space = line.indexOf(' ');
        if (space <= 0 || space > 10) return false;
        for (int i = 0; i < space; i++) {
            char c = line.charAt(i);
            if (c < 'A' || c > 'Z') return false;
        }
        return line.indexOf(" HTTP/", space) > space;
    }

    /**
     * handleCommand's IMU_BATCH case for a batch ImuFrameCodec.decodeLine already read: no reply, unless
     * the pipeline throws, which is reported as handleCommand reports a failed command.
     */
    private void handleImuBatch(
            com.overdrive.app.roadsense.detect.ImuFrameCodec.Decoded batch, PrintWriter out) {
        try {
            com.overdrive.app.roadsense.RoadSenseController rs =
                    com.overdrive.app.daemon.CameraDaemon.getRoadSense();
            if (rs != null) {
                rs.onImuBatch(batch);
            }
        } catch (Exception e) {
            logger.error("Error handling IPC command", e);
            JSONObject response = new JSONObject();
            try {
                response.put("success", false);
                response.put("error", e.getMessage());
            } catch (Exception ignored) {}
            out.println(response.toString());
        }
    }

    /**
     * Holds one authenticated Activity connection for the visual session.
     * EOF is the process/focus-death signal; DISMISS is the in-band tap signal.
     * No config file heartbeat is needed.
     */
    private void handleDeterrentInputCapture(
            Socket client, BufferedReader in, PrintWriter out, JSONObject request) {
        long captureId = 0;
        try {
            captureId = com.overdrive.app.surveillance.ScreenDeterrent
                    .openInputCapture(request.optString("token", ""));
            JSONObject response = new JSONObject();
            response.put("success", captureId != 0);
            out.println(response.toString());
            if (captureId == 0 || out.checkError()) return;

            // Poll daemon-side ownership so cleanup closes the peer even when
            // the persisted UCM gate cannot be cleared. The Activity then
            // releases input after its short visual-teardown grace instead of
            // blocking the screen until its 60s absolute ceiling.
            client.setSoTimeout(1_000);
            while (com.overdrive.app.surveillance.ScreenDeterrent
                    .isInputCaptureActive(captureId)) {
                try {
                    String message = in.readLine();
                    if (message == null) break;
                    if ("DISMISS".equals(message)) {
                        com.overdrive.app.surveillance.ScreenDeterrent
                                .dismissInputCapture(captureId);
                    }
                } catch (java.net.SocketTimeoutException idle) {
                    // Expected while the focused Activity holds an idle socket.
                }
            }
        } catch (Exception e) {
            logger.debug("Deterrent input-capture socket closed: " + e.getMessage());
        } finally {
            if (captureId != 0) {
                com.overdrive.app.surveillance.ScreenDeterrent
                        .closeInputCapture(captureId);
            }
            try { client.close(); } catch (Exception ignored) {}
        }
    }
    
    /** The longest argument list and argument a feature's Telegram command is given. */
    private static final int FEATURE_COMMAND_MAX_ARGS = 16;
    private static final int FEATURE_COMMAND_MAX_ARG = 128;

    /** {@code FEATURE_COMMAND}: {"name":"lights","args":["/lights","on"]} to {"handled":bool,"text":reply}. */
    private static void handleFeatureCommand(JSONObject request, JSONObject response) throws Exception {
        String name = request.optString("name", "");
        org.json.JSONArray raw = request.optJSONArray("args");
        int n = raw == null ? 0 : Math.min(raw.length(), FEATURE_COMMAND_MAX_ARGS);
        String[] args = new String[Math.max(1, n)];
        args[0] = "/" + name;
        for (int i = 0; i < n; i++) {
            String a = raw.optString(i, "");
            args[i] = a.length() > FEATURE_COMMAND_MAX_ARG ? a.substring(0, FEATURE_COMMAND_MAX_ARG) : a;
        }
        String reply = com.overdrive.app.telegram.TelegramCommands.run(name, args);
        response.put("success", true);
        response.put("handled", reply != null);
        if (reply != null) response.put("text", reply);
    }

    private JSONObject handleCommand(
            JSONObject request, boolean diLink5Authenticated) {
        JSONObject response = new JSONObject();
        
        try {
            String command = request.optString("command", "");
            
            switch (command) {
                case "DILINK5_HELLO":
                    if (!diLink5Authenticated) return null;
                    response.put("success", true);
                    response.put("session", DILINK5_INGRESS_SESSION);
                    boolean accAuthoritative =
                            com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative();
                    response.put("accAuthoritative", accAuthoritative);
                    if (accAuthoritative) {
                        response.put("accOn", com.overdrive.app.monitor.AccMonitor.isAccOn());
                    }
                    return response;

                case "DILINK5_TELEMETRY": {
                    if (!diLink5Authenticated
                            || !hasCurrentDiLink5IngressSession(request)) {
                        return null;
                    }
                    JSONObject data = request.optJSONObject("data");
                    if (request.optInt("protocol", -1) == 1 && data != null) {
                        JSONArray encodedDoorStates = request.optJSONArray("doorStates");
                        int[] doorStates = null;
                        if (encodedDoorStates != null && encodedDoorStates.length() == 7) {
                            doorStates = new int[encodedDoorStates.length()];
                            for (int i = 0; i < doorStates.length; i++) {
                                Object encoded = encodedDoorStates.opt(i);
                                long value = exactDoorReadValue(encoded, -1L);
                                doorStates[i] = value == 0L || value == 1L
                                        ? (int) value
                                        : com.overdrive.app.byd.BydVehicleData.UNAVAILABLE;
                            }
                        }
                        JSONArray encodedDoorReadTimes =
                                request.optJSONArray("doorStatesObservedElapsedMs");
                        long[] doorReadTimes = null;
                        if (encodedDoorReadTimes != null && encodedDoorReadTimes.length() == 7) {
                            doorReadTimes = new long[7];
                            for (int i = 0; i < doorReadTimes.length; i++) {
                                doorReadTimes[i] = exactDoorReadValue(
                                        encodedDoorReadTimes.opt(i), 0L);
                            }
                        }
                        com.overdrive.app.byd.BydVehicleData snapshot =
                                com.overdrive.app.byd.BydVehicleData.fromJson(data);
                        // Stage 0 diagnostic echo; never allowed to disturb the telemetry path.
                        try {
                            com.overdrive.app.byd.BydDataCollector.getInstance()
                                    .noteDiLink5ProducerLockDiag(request.opt("lockDiag"));
                        } catch (Throwable ignored) {
                            // diagnostics only
                        }
                        com.overdrive.app.byd.BydDataCollector.getInstance()
                                .acceptDiLink5Telemetry(
                                        snapshot,
                                        request.optLong("sourceEpoch", 0L),
                                        request.optLong("sequence", 0L),
                                        request.optLong("sentElapsedMs", 0L),
                                        request.optLong(
                                                "dynamicsObservedElapsedMs",
                                                0L),
                                        request.optBoolean("charging", false),
                                        request.optInt("energyFeedback", -1),
                                        request.optInt(
                                                "doorLockState",
                                                com.overdrive.app.byd.BydDataCollector
                                                        .DOOR_STATE_INVALID),
                                        request.optLong(
                                                "doorLockObservedElapsedMs",
                                                0L),
                                        doorStates,
                                        doorReadTimes,
                                        // Per-rail lock readings (single ingress): a malformed
                                        // entry is dropped by the decoder, a wholly unusable or
                                        // absent array decodes to null -> legacy pair.
                                        com.overdrive.app.byd.BydDataCollector
                                                .decodeDiLink5LockReadings(
                                                        request.optJSONArray("lockReadings")));
                    }
                    return null;
                }

                case "DILINK5_DYNAMICS": {
                    // #1869: app-process car adapter speed/gear sample; preferred over the
                    // car_service dump while fresh (CarSvcTelemetry), never stored in the app.
                    if (!diLink5Authenticated
                            || !hasCurrentDiLink5IngressSession(request)
                            || !com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                        return null;
                    }
                    long receivedAt = android.os.SystemClock.elapsedRealtime();
                    com.overdrive.app.byd.dilink5.DiLink5AdapterDynamics.accept(
                            request.optLong("sourceEpoch", 0L),
                            request.optLong("sequence", 0L),
                            com.overdrive.app.byd.dilink5.DiLink5AdapterDynamics.decode(
                                    request, receivedAt),
                            receivedAt);
                    return null;
                }

                case "DILINK5_TURN": {
                    // #1604: the app producer's per-tick turn read for the blind-spot trigger; its own
                    // numbering, so it never displaces or is displaced by a vehicle event.
                    if (!diLink5Authenticated
                            || !hasCurrentDiLink5IngressSession(request)) {
                        return null;
                    }
                    if (request.optInt("protocol", -1) == 1) {
                        com.overdrive.app.byd.BydDataCollector.getInstance()
                                .acceptDiLink5Turn(
                                        request.optInt("turn", -1),
                                        request.optLong("sourceEpoch", 0L),
                                        request.optLong("sequence", 0L),
                                        request.optLong("sentElapsedMs", 0L));
                    }
                    return null;
                }

                case "DILINK5_VEHICLE_EVENT": {
                    if (!diLink5Authenticated
                            || !hasCurrentDiLink5IngressSession(request)) {
                        return null;
                    }
                    if (request.optInt("protocol", -1) == 1) {
                        com.overdrive.app.byd.BydDataCollector.getInstance()
                                .acceptDiLink5VehicleEvent(
                                        request.optString("event", ""),
                                        request.optInt("area", 0),
                                        request.optInt("value", 0),
                                        request.optLong("sourceEpoch", 0L),
                                        request.optLong("sequence", 0L),
                                        request.optLong("sentElapsedMs", 0L));
                    }
                    return null;
                }

                // ==================== TELEGRAM DAEMON COMMANDS ====================
                // These commands are sent by TelegramBotDaemon for remote control
                
                case "START": {
                    // Start surveillance (from Telegram /start command).
                    // Persist result is load-bearing — the ACC-OFF arm dispatch
                    // re-reads it, so a failed write means nothing arms. Telling
                    // the user "enabled" there is the bug this reports instead.
                    boolean accOn = com.overdrive.app.monitor.AccMonitor.isAccOn();
                    if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(true)) {
                        logger.warn("Failed to persist surveillanceEnabled=true via Telegram IPC");
                        response.put("success", false);
                        response.put("error", Messages.get("errors.surveillance_setting_save_failed"));
                        break;
                    }
                    if (!accOn) {
                        // Arm off this thread: a cold pipeline start can far outlast the
                        // bot's 5 s reply wait, which it reports as a failed /start.
                        new Thread(() -> {
                            try {
                                CameraDaemon.enableSurveillanceOnRequest();   // fires OEM recalc
                            } catch (Throwable t) {
                                logger.warn("Telegram surveillance arm failed: " + t.getMessage());
                            }
                        }, "TelegramSurveillanceArm").start();
                        logger.info("Surveillance arm dispatched via Telegram IPC");
                    } else {
                        logger.info("Surveillance preference saved via Telegram — will activate on ACC OFF");
                        // OEM resolver reads isSurveillanceEnabled into survSuppressed
                        try { com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc(); }
                        catch (Throwable ignored) {}
                    }
                    boolean deferred = accOn || !CameraDaemon.isAccOffAdmitted();
                    response.put("success", true);
                    response.put("enabled", true);
                    response.put("deferred", deferred);
                    response.put("message", deferred
                            ? "Surveillance will start when the vehicle is next turned off"
                            : "Surveillance enabled");
                    break;
                }

                case "STOP": {
                    // Stop surveillance (from Telegram /stop command). ACC-gated:
                    // nothing is armed while ACC is ON, and the pipeline call
                    // would re-apply the dashcam layout under a live recording.
                    boolean accOn = com.overdrive.app.monitor.AccMonitor.isAccOn();
                    if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(false)) {
                        logger.warn("Failed to persist surveillanceEnabled=false via Telegram IPC");
                        response.put("success", false);
                        response.put("error", Messages.get("errors.surveillance_setting_save_failed"));
                        break;
                    }
                    if (!accOn) {
                        CameraDaemon.disableSurveillance();   // fires OEM recalc
                    } else {
                        try { com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc(); }
                        catch (Throwable ignored) {}
                    }
                    logger.info("Surveillance stopped via Telegram IPC");
                    response.put("success", true);
                    response.put("enabled", false);
                    response.put("deferred", accOn);
                    response.put("message", Messages.get("ipc.surveillance_stopped"));
                    break;
                }
                    
                case "POWER_NOTICE": {
                    // A battery protection acted in AccSentryDaemon; publish it here, where the
                    // notification sinks live. Only the known kinds are accepted.
                    String kind = request.optString("kind", "");
                    String detail = request.optString("detail", "");
                    String title;
                    String body;
                    if (com.overdrive.app.power.PowerNotice.KIND_LOW_12V_STOP.equals(kind)) {
                        title = Messages.get("notifications.power_notice_low_12v_title");
                        body = Messages.get("notifications.power_notice_low_12v_body");
                    } else if (com.overdrive.app.power.PowerNotice.KIND_EMPTY_12V_PARK_END.equals(kind)) {
                        title = Messages.get("notifications.power_notice_empty_12v_title");
                        body = Messages.get("notifications.power_notice_empty_12v_body");
                    } else if (com.overdrive.app.power.PowerNotice.KIND_SOC_CUTOFF.equals(kind)) {
                        title = Messages.get("notifications.power_notice_soc_title");
                        // The English detail stays in data; the body words the numbers when they came.
                        String shown = detail;
                        if (request.has("soc") && request.has("cutoff")) {
                            String key = "notifications.power_notice_soc_detail";
                            String worded = Messages.get(key, String.valueOf(request.optLong("soc")),
                                    String.valueOf(request.optLong("cutoff")));
                            if (!key.equals(worded)) shown = worded;
                        }
                        body = shown.isEmpty()
                                ? Messages.get("notifications.power_notice_soc_body")
                                : Messages.get("notifications.power_notice_soc_body_with_detail", shown);
                    } else {
                        response.put("success", false);
                        response.put("error", "unknown notice kind");
                        break;
                    }
                    try {
                        org.json.JSONObject data = new org.json.JSONObject();
                        data.put("kind", kind);
                        if (!detail.isEmpty()) data.put("detail", detail);
                        com.overdrive.app.notifications.NotificationBus.get().publish(
                                new com.overdrive.app.notifications.NotificationEvent(
                                        "vehicle.health.battery",
                                        com.overdrive.app.notifications.NotificationEvent.Severity.WARN,
                                        title, body, "power-" + kind,
                                        "/surveillance.html", data));
                        if (com.overdrive.app.power.PowerNotice.KIND_EMPTY_12V_PARK_END.equals(kind)) {
                            CameraDaemon.endParkOnceLatched();
                        }
                        response.put("success", true);
                    } catch (Throwable t) {
                        response.put("success", false);
                        response.put("error", String.valueOf(t.getMessage()));
                    }
                    break;
                }

                case "STATUS": {
                    // Get surveillance status (from Telegram /status command)
                    // Read from persisted config (not in-memory flag which can get stale)
                    boolean enabled = com.overdrive.app.config.UnifiedConfigManager.isSurveillanceEnabled();
                    boolean active = CameraDaemon.isSurveillanceActive();
                    response.put("success", true);
                    response.put("enabled", enabled);
                    response.put("active", active);
                    response.put("recording", active);
                    logger.info("Status requested via Telegram IPC: enabled=" + enabled + ", active=" + active);
                    break;
                }
                
                // ==================== APP UI COMMANDS ====================
                // These commands are sent by the app UI for configuration
                
                case "ENABLE_SURVEILLANCE":
                    // Persist preference only — surveillance will auto-start on next ACC OFF
                    if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(true)) {
                        logger.warn("Failed to persist surveillanceEnabled=true via app-UI IPC");
                        response.put("success", false);
                        response.put("error", Messages.get("errors.surveillance_setting_save_failed"));
                        break;
                    }
                    // OEM resolver: survSuppressed depends on master toggle.
                    try { com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc(); }
                    catch (Throwable ignored) {}
                    logger.info("Surveillance preference set to ENABLED (will activate on ACC OFF)");
                    response.put("success", true);
                    response.put("enabled", true);
                    // This door NEVER arms directly (persist-only by design), so the
                    // effect is always deferred to the next ACC OFF.
                    response.put("deferred", true);
                    break;

                case "DISABLE_SURVEILLANCE": {
                    // Persist preference and stop if currently running. ACC-gated
                    // teardown — see the STOP case above for why.
                    boolean accOn = com.overdrive.app.monitor.AccMonitor.isAccOn();
                    if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(false)) {
                        logger.warn("Failed to persist surveillanceEnabled=false via app-UI IPC");
                        response.put("success", false);
                        response.put("error", Messages.get("errors.surveillance_setting_save_failed"));
                        break;
                    }
                    if (!accOn) {
                        CameraDaemon.disableSurveillance();   // fires OEM recalc internally
                    } else {
                        try { com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc(); }
                        catch (Throwable ignored) {}
                    }
                    logger.info("Surveillance preference set to DISABLED and stopped");
                    response.put("success", true);
                    response.put("enabled", false);
                    response.put("deferred", accOn);
                    break;
                }
                
                case "GET_CONFIG":
                    response.put("success", true);
                    response.put("config", getDefaultConfig());
                    break;

                // Device-local About screen: return the VIN already held by the daemon's
                // bodywork snapshot over the existing localhost IPC boundary. This deliberately
                // has no HTTP route, so the identifier is not exposed through a tunnel/web UI.
                // The response is never logged; the app masks it until an explicit reveal.
                case "GET_VEHICLE_IDENTITY": {
                    com.overdrive.app.byd.BydVehicleData data =
                            com.overdrive.app.byd.BydDataCollector.getInstance().getData();
                    response.put("success", data != null);
                    if (data != null && data.vin != null && !data.vin.trim().isEmpty()) {
                        response.put("vin", data.vin.trim());
                    }
                    break;
                }
                    
                case "SET_CONFIG": {
                    JSONObject config = request.optJSONObject("config");
                    String applyError = (config != null) ? applyConfig(config) : null;
                    if (applyError != null) {
                        // A load-bearing write failed (see applyConfig). AccSentryDaemon
                        // keys its retry loop on success=false, so reporting honestly
                        // here is what lets the arm actually be retried.
                        response.put("success", false);
                        response.put("error", applyError);
                        break;
                    }
                    response.put("success", true);
                    response.put("message", "Config updated");
                    if (config != null && config.optBoolean("accOff", false)
                            && config.optBoolean("heldStateReplay", false)
                            && com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                        long newerOn = com.overdrive.app.monitor.AccMonitor.newerDiLink5IgnitionOnAfter(
                                config.optLong("accEdgeElapsedMs", 0L));
                        if (newerOn > 0L) response.put("newerAccOnElapsedMs", newerOn);
                    }
                    break;
                }

                // Generic config write forwarded by the APP process (UID 10xxx)
                // via UnifiedConfigManager.routeWriteIfApp. The app cannot do an
                // atomic tmp+rename in sticky /data/local/tmp/, so it hands the
                // write to us (shell UID 2000) and we apply it in-process, where
                // saveConfigInternal takes the atomic path. This is the fix for
                // the truncation-on-kill total-settings-wipe.
                case "UPDATE_SECTION": {
                    String s = request.optString("section", "");
                    JSONObject data = request.optJSONObject("data");
                    boolean ok = false;
                    // Service Mode state (and its preset) is owned by the daemon's dedicated manager.
                    if (ServiceModeManager.ownsSection(s)) {
                        response.put("success", false);
                        response.put("error", "Service Mode state uses its dedicated API");
                        break;
                    }
                    // (the device secret is the daemon's to keep: no forwarded write sets it)
                    if ("auth".equals(s) && data != null) {
                        data.remove("deviceSecret");
                        data.remove("handedOff");
                    }
                    if (!s.isEmpty() && data != null) {
                        synchronized (CONFIG_LOCK) {
                            // forceReload BEFORE merge so an app-forwarded delta
                            // merges against fresh on-disk state, preserving the
                            // forceReload-before-merge invariant the cross-UID
                            // writers (RoadSenseOverlayService) rely on — ext4
                            // mtime has 1s granularity and our cache could
                            // otherwise hide a peer daemon's write.
                            com.overdrive.app.config.UnifiedConfigManager.forceReload();
                            ok = com.overdrive.app.config.UnifiedConfigManager
                                    .updateSection(s, data);
                            if (ok && "nativeShell".equals(s) && data.has("locale")) {
                                LocaleManager.invalidateCaches();
                            }
                        }
                    }
                    response.put("success", ok);
                    break;
                }

                case "UPDATE_VALUES": {
                    String s = request.optString("section", "");
                    JSONObject values = request.optJSONObject("values");
                    boolean ok = false;
                    if (ServiceModeManager.ownsSection(s)) {
                        response.put("success", false);
                        response.put("error", "Service Mode state uses its dedicated API");
                        break;
                    }
                    if (!s.isEmpty() && values != null) {
                        java.util.Map<String, Object> map = new java.util.HashMap<>();
                        java.util.Iterator<String> it = values.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            map.put(k, values.get(k));
                        }
                        if ("auth".equals(s)) {
                            map.remove("deviceSecret");
                            map.remove("handedOff");
                        }
                        synchronized (CONFIG_LOCK) {
                            com.overdrive.app.config.UnifiedConfigManager.forceReload();
                            ok = com.overdrive.app.config.UnifiedConfigManager
                                    .updateValues(s, map);
                            if (ok && "nativeShell".equals(s)
                                    && map.containsKey("locale")) {
                                LocaleManager.invalidateCaches();
                            }
                        }
                    }
                    response.put("success", ok);
                    break;
                }

                // ==================== CONFIG BACKUP / RESTORE ====================
                // Single core lives in ConfigBackupService; web + app + Telegram
                // all reach it through these two commands (no duplicated logic).

                // Build a backup bundle (settings + device-id snapshot). Read-only.
                // NOT public-mode gated (unlike update install): the owner opted to
                // allow backup/restore over the tunnel, relying on JWT auth alone —
                // /api/backup/* is a non-public path so AuthMiddleware enforces a
                // token in every mode. The bundle carries credentials, so the UI
                // warns to keep the file private.
                case "EXPORT_CONFIG": {
                    // includeTrips opts the (location-bearing) trip history into
                    // the bundle; default settings-only.
                    boolean includeTrips = request.optBoolean("includeTrips", false);
                    // the login code only for a caller holding a session (this port takes any local app)
                    boolean withSecret = com.overdrive.app.auth.AuthManager
                            .validateJwt(request.optString("jwt", "")).valid;
                    JSONObject bundle = com.overdrive.app.config.ConfigBackupService.buildBundle(
                            com.overdrive.app.updater.AppUpdater.getInstalledVersion(),
                            deviceModelString(),
                            System.currentTimeMillis(),
                            includeTrips,
                            withSecret);
                    response.put("success", true);
                    response.put("bundle", bundle);
                    break;
                }

                // Transactional whole-config restore. The atomic write + single
                // coordinated listener reload live in ConfigBackupService /
                // UnifiedConfigManager.saveConfig. CONFIG_LOCK serialises against
                // peer UPDATE_SECTION/UPDATE_VALUES writers in this JVM; the
                // file lock inside saveConfig serialises across daemon JVMs.
                case "REPLACE_CONFIG": {
                    // NOT public-mode gated — owner opted to allow remote restore
                    // over the tunnel (JWT-gated; confirm=true still required by the
                    // HTTP handler).
                    JSONObject bundle = request.optJSONObject("bundle");
                    if (bundle == null) {
                        response.put("success", false);
                        response.put("error", "missing bundle");
                        break;
                    }
                    com.overdrive.app.config.ConfigBackupService.ApplyResult res;
                    boolean withSecret = com.overdrive.app.auth.AuthManager
                            .validateJwt(request.optString("jwt", "")).valid;
                    synchronized (CONFIG_LOCK) {
                        com.overdrive.app.config.UnifiedConfigManager.forceReload();
                        res = com.overdrive.app.config.ConfigBackupService.applyBundle(
                                bundle,
                                com.overdrive.app.updater.AppUpdater.getInstalledVersion(),
                                deviceModelString(),
                                withSecret);
                    }
                    response.put("success", res.getSuccess());
                    response.put("message", res.getMessage());
                    response.put("warnings", new org.json.JSONArray(res.getWarnings()));
                    response.put("restartRequired", res.getRestartRequired());
                    break;
                }

                case "GET_STATUS":
                    response.put("success", true);
                    response.put("status", getSurveillanceStatus());
                    break;
                    
                // ==================== VEHICLE DATA COMMANDS ====================
                // These commands provide access to BYD vehicle telemetry
                
                case "GET_VEHICLE_DATA":
                    response.put("success", true);
                    response.put("data", getVehicleData());
                    break;
                    
                case "GET_BATTERY_VOLTAGE":
                    response.put("success", true);
                    response.put("data", getBatteryVoltageData());
                    break;
                    
                case "GET_BATTERY_POWER":
                    response.put("success", true);
                    response.put("data", getBatteryPowerData());
                    break;
                    
                case "GET_BATTERY_SOC":
                    response.put("success", true);
                    response.put("data", getBatterySocData());
                    break;
                    
                case "GET_CHARGING_STATE":
                    response.put("success", true);
                    response.put("data", getChargingStateData());
                    break;
                    
                case "GET_CHARGING_POWER":
                    response.put("success", true);
                    response.put("data", getChargingPowerData());
                    break;
                    
                case "GET_DRIVING_RANGE":
                    response.put("success", true);
                    response.put("data", getDrivingRangeData());
                    break;
                    
                case "GET_ROI":
                    response.put("success", true);
                    response.put("roi", getRoiData());
                    break;
                    
                case "SET_ROI":
                    JSONObject roiData = request.optJSONObject("roi");
                    if (roiData != null) {
                        applyRoi(roiData);
                    }
                    response.put("success", true);
                    response.put("message", "ROI updated");
                    break;
                
                // ==================== SAFE LOCATION COMMANDS ====================
                
                case "GET_SAFE_LOCATIONS":
                    response = com.overdrive.app.surveillance.SafeLocationManager.getInstance().getStatusJson();
                    response.put("success", true);
                    break;
                    
                case "ADD_SAFE_LOCATION": {
                    JSONObject zoneData = request.optJSONObject("zone");
                    if (zoneData != null) {
                        com.overdrive.app.surveillance.SafeLocation zone =
                            com.overdrive.app.surveillance.SafeLocationManager.getInstance().addZone(zoneData);
                        response.put("success", zone != null);
                        if (zone != null) response.put("zone", zone.toJson());
                        else response.put("error", Messages.get("errors.zones_max_reached", 10));
                    } else {
                        response.put("success", false);
                        response.put("error", Messages.get("errors.zones_missing_data"));
                    }
                    break;
                }
                    
                case "UPDATE_SAFE_LOCATION": {
                    String zoneId = request.optString("id", null);
                    JSONObject updates = request.optJSONObject("updates");
                    if (zoneId != null && updates != null) {
                        boolean updated = com.overdrive.app.surveillance.SafeLocationManager.getInstance()
                            .updateZone(zoneId, updates);
                        response.put("success", updated);
                    } else {
                        response.put("success", false);
                        response.put("error", Messages.get("errors.missing_id_or_updates"));
                    }
                    break;
                }
                    
                case "DELETE_SAFE_LOCATION": {
                    String zoneId = request.optString("id", null);
                    if (zoneId != null) {
                        boolean removed = com.overdrive.app.surveillance.SafeLocationManager.getInstance()
                            .removeZone(zoneId);
                        response.put("success", removed);
                    } else {
                        response.put("success", false);
                        response.put("error", Messages.get("errors.missing_id"));
                    }
                    break;
                }
                    
                case "TOGGLE_SAFE_LOCATIONS": {
                    boolean enabled = request.optBoolean("enabled", true);
                    com.overdrive.app.surveillance.SafeLocationManager.getInstance().setFeatureEnabled(enabled);
                    response.put("success", true);
                    response.put("enabled", enabled);
                    break;
                }
                
                // ==================== GPS SIDECAR COMMANDS ====================
                // GPS data from LocationSidecarService (app writes via IPC, daemon writes to file)
                
                case "UPDATE_GPS":
                    handleGpsUpdate(request);
                    // Fire-and-forget: LocationSidecarService writes the fix and
                    // never reads the ack. Return null so handleClient skips the
                    // reply write (saves a serialize + write syscall ~1/s).
                    return null;

                // ==================== ROADSENSE ====================
                // Batched IMU frames from the app-side RoadSense sidecar (D-023).
                // Feed straight into the daemon-side RoadSenseController pipeline.
                case com.overdrive.app.roadsense.detect.ImuFrameCodec.COMMAND: { // "IMU_BATCH"
                    com.overdrive.app.roadsense.RoadSenseController rs =
                            com.overdrive.app.daemon.CameraDaemon.getRoadSense();
                    if (rs != null) {
                        // Pass the ALREADY-PARSED request straight to the codec —
                        // no request.toString() + re-parse round-trip of the
                        // nested-array batch (~10/s on the IPC reader thread).
                        rs.onImuBatch(request);
                    }
                    // Fire-and-forget: RoadSenseImuSidecarService never reads the
                    // ack. Return null so handleClient skips the reply write
                    // (saves a JSONObject build + serialize + write ~10/s).
                    return null;
                }

                // Sidecar diagnostics: log-only, capped and rate-limited by the controller.
                case com.overdrive.app.roadsense.detect.ImuFrameCodec.STATUS_COMMAND: { // "IMU_STATUS"
                    com.overdrive.app.roadsense.RoadSenseController rs =
                            com.overdrive.app.daemon.CameraDaemon.getRoadSense();
                    if (rs != null) {
                        rs.onImuStatus(request.optString("m", ""));
                    }
                    return null;
                }

                // Live overlay state for the app overlays (read-only, in-memory).
                case com.overdrive.app.roadsense.warn.RoadSenseOverlayChannel.COMMAND: // "ROADSENSE_OVERLAY"
                    return com.overdrive.app.roadsense.warn.RoadSenseOverlayChannel.INSTANCE
                            .reply(request.optString("v", ""), response);

                // ==================== ABRP COMMANDS ====================
                case "SET_ABRP_CONFIG":
                    handleSetAbrpConfig(request, response);
                    break;

                case "GET_ABRP_CONFIG":
                    handleGetAbrpConfig(response);
                    break;

                case "GET_ABRP_STATUS":
                    handleGetAbrpStatus(response);
                    break;

                case "DELETE_ABRP_TOKEN":
                    handleDeleteAbrpToken(response);
                    break;

                // ==================== MQTT COMMANDS ====================
                case "GET_MQTT_CONNECTIONS":
                    handleGetMqttConnections(response);
                    break;

                case "ADD_MQTT_CONNECTION":
                    handleAddMqttConnection(request, response);
                    break;

                case "UPDATE_MQTT_CONNECTION":
                    handleUpdateMqttConnection(request, response);
                    break;

                case "DELETE_MQTT_CONNECTION":
                    handleDeleteMqttConnection(request, response);
                    break;

                case "GET_MQTT_STATUS":
                    handleGetMqttStatus(response);
                    break;

                case "GET_MQTT_TELEMETRY":
                    handleGetMqttTelemetry(response);
                    break;

                // ==================== TELEMETRY OVERLAY COMMANDS ====================

                case "SET_TELEMETRY_OVERLAY": {
                    boolean enabled = request.optBoolean("enabled", false);
                    JSONObject overlayConfig = new JSONObject();
                    overlayConfig.put("enabled", enabled);
                    com.overdrive.app.config.UnifiedConfigManager.setTelemetryOverlay(overlayConfig);
                    // Notify pipeline
                    com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
                    if (pipeline != null) {
                        pipeline.setOverlayEnabled(enabled);
                    }
                    response.put("success", true);
                    response.put("enabled", enabled);
                    break;
                }

                case "GET_TELEMETRY_OVERLAY": {
                    JSONObject overlayConfig = com.overdrive.app.config.UnifiedConfigManager.getTelemetryOverlay();
                    response.put("success", true);
                    response.put("enabled", overlayConfig.optBoolean("enabled", false));
                    break;
                }

                // ==================== UPDATE COMMANDS ====================
                // Telegram daemon delegates here because AppUpdater needs the
                // app Context (PackageManager, SharedPreferences) which only
                // exists in CameraDaemon's process.

                case "CHECK_UPDATE":
                    handleCheckUpdate(response);
                    break;

                case "LIST_VERSIONS":
                    handleListVersions(response);
                    break;

                case "GET_CHANNEL":
                    handleGetChannel(response);
                    break;

                case "SET_CHANNEL":
                    handleSetChannel(request, response);
                    break;

                case "INSTALL_UPDATE":
                    handleInstallUpdate(request, response);
                    break;

                case "GET_UPDATE_PROGRESS":
                    handleGetUpdateProgress(response);
                    break;

                case "UPLOAD_LOG":
                    handleUploadLog(request, response);
                    break;

                case "PARKING_STATUS":
                    // Telegram /where: the open (or latest) parking session.
                    // Same JSON the HTTP API serves, so both surfaces agree.
                    ParkingApiHandler.fillStatus(response);
                    response.put("success", true);
                    break;

                case "FEATURE_COMMAND":
                    // A Telegram command a feature added (TelegramCommands); "handled" false when none did.
                    handleFeatureCommand(request, response);
                    break;

                default:
                    logger.warn("Unknown IPC command: " + command);
                    response.put("success", false);
                    response.put("error", Messages.get("errors.unknown_command", command));
            }
        } catch (Exception e) {
            logger.error("Error handling IPC command", e);
            try {
                response.put("success", false);
                response.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        
        return response;
    }

    private static boolean hasCurrentDiLink5IngressSession(JSONObject request) {
        return request != null
                && DILINK5_INGRESS_SESSION.equals(
                        request.optString("session", ""));
    }

    static synchronized boolean rememberNonce(String nonce, long timestampMs) {
        long cutoff = System.currentTimeMillis()
                - RemoteDevViewBridgeAuth.MAX_CLOCK_SKEW_MS;
        Iterator<Map.Entry<String, Long>> entries =
                DILINK5_INGRESS_NONCES.entrySet().iterator();
        while (entries.hasNext()) {
            if (entries.next().getValue() >= cutoff) break;
            entries.remove();
        }
        if (nonce == null || nonce.isEmpty()
                || DILINK5_INGRESS_NONCES.containsKey(nonce)) {
            return false;
        }
        DILINK5_INGRESS_NONCES.put(nonce, timestampMs);
        while (DILINK5_INGRESS_NONCES.size() > DILINK5_INGRESS_NONCE_LIMIT) {
            Iterator<String> oldest = DILINK5_INGRESS_NONCES.keySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
        }
        return true;
    }
    
    /**
     * Apply configuration changes to surveillance system.
     * Updates both the running engine (if available) AND persists to config file.
     * Config is ALWAYS persisted even if surveillance is not running.
     *
     * synchronized: the IPC server runs an 8-thread pool; without serialization,
     * two concurrent SET_CONFIG requests (web UI + Telegram daemon, say) could
     * each load + mutate + save their own snapshot, losing the other's update.
     * Lock granularity is class-wide (CONFIG_LOCK) because the persisted file
     * is shared state, not instance state.
     */
    private static final Object CONFIG_LOCK = new Object();

    /**
     * @return null on success, or a human-readable reason when a LOAD-BEARING
     *         write failed and the caller must not acknowledge the change.
     *         Only the surveillance master toggle reports this way today: the
     *         ACC-OFF arm dispatch re-reads the persisted flag, so a silently
     *         dropped write means surveillance never arms on the next park.
     */
    private String applyConfig(JSONObject config) {
        synchronized (CONFIG_LOCK) { return applyConfigLocked(config); }
    }

    private String applyConfigLocked(JSONObject config) {
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                CameraDaemon.getGpuPipeline();
            
            // Sentry may be null if surveillance is not running - that's OK
            com.overdrive.app.surveillance.SurveillanceEngineGpu sentry = null;
            if (pipeline != null) {
                sentry = pipeline.getSentry();
            }
            
            // Get or create SurveillanceConfig for persistence
            // Even if sentry is null, we still want to persist the config
            com.overdrive.app.surveillance.SurveillanceConfig sentryConfig = null;
            if (sentry != null) {
                sentryConfig = sentry.getConfig();
            }
            if (sentryConfig == null) {
                // Load from file or create new
                try {
                    com.overdrive.app.surveillance.SurveillanceConfigManager configManager =
                        new com.overdrive.app.surveillance.SurveillanceConfigManager();
                    if (configManager.configExists()) {
                        sentryConfig = configManager.loadConfig();
                        logger.info("Loaded existing config from file for update");
                    } else {
                        sentryConfig = new com.overdrive.app.surveillance.SurveillanceConfig();
                        logger.info("Created new config for persistence");
                    }
                } catch (Exception e) {
                    sentryConfig = new com.overdrive.app.surveillance.SurveillanceConfig();
                    logger.error("Failed to load config, using defaults", e);
                }
            }
            
            boolean configChanged = false;
            
            // Handle surveillance storage type change (INTERNAL, SD_CARD, USB)
            if (config.has("surveillanceStorageType")) {
                String typeStr = config.getString("surveillanceStorageType").toUpperCase(java.util.Locale.ROOT);
                com.overdrive.app.storage.StorageManager storageManager =
                    com.overdrive.app.storage.StorageManager.getInstance();
                com.overdrive.app.storage.StorageManager.StorageType type;
                switch (typeStr) {
                    case "SD_CARD": type = com.overdrive.app.storage.StorageManager.StorageType.SD_CARD; break;
                    case "USB":     type = com.overdrive.app.storage.StorageManager.StorageType.USB;     break;
                    default:        type = com.overdrive.app.storage.StorageManager.StorageType.INTERNAL;
                }
                boolean success = storageManager.setSurveillanceStorageType(type);
                if (success) {
                    logger.info("Surveillance storage type set to " + type + " via IPC");
                    if (sentry != null) {
                        sentry.setEventOutputDir(storageManager.getSurveillanceDir());
                        logger.info("Updated sentry output dir: " + storageManager.getSurveillanceDir().getAbsolutePath());
                    }
                } else {
                    logger.warn("Failed to set surveillance storage to " + type + " - not available");
                }
            }
            
            // Handle surveillance storage limit change
            if (config.has("surveillanceLimitMb")) {
                long limitMb = config.getLong("surveillanceLimitMb");
                com.overdrive.app.storage.StorageManager storageManager =
                    com.overdrive.app.storage.StorageManager.getInstance();
                storageManager.setSurveillanceLimitMb(limitMb);
                logger.info("Surveillance limit set to " + storageManager.getSurveillanceLimitMb() + " MB via IPC");
                // Trigger async cleanup
                new Thread(() -> storageManager.ensureSurveillanceSpace(0), "SurvLimitCleanup").start();
            }
            
            // Check if enabled state changed
            if (config.has("enabled")) {
                boolean enabled = config.getBoolean("enabled");
                // Persist to unified config so ACC OFF respects user preference.
                // A failed write means the ACC-OFF arm dispatch (which re-reads the
                // persisted flag) will not see this intent — surface it rather than
                // acknowledging a change that won't survive.
                if (!com.overdrive.app.config.UnifiedConfigManager.setSurveillanceEnabled(enabled)) {
                    logger.warn("Failed to persist surveillanceEnabled=" + enabled + " via IPC");
                    return Messages.get("errors.surveillance_setting_save_failed");
                }
                if (enabled) {
                    // RACE CONDITION FIX: Only enable surveillance if ACC is actually OFF.
                    // AccSentryDaemon's retry loop may send this IPC after ACC turned ON.
                    if (!com.overdrive.app.monitor.AccMonitor.isAccOn()) {
                        CameraDaemon.enableSurveillance();   // fires OEM recalc
                        logger.info("Surveillance enabled via IPC");
                    } else {
                        logger.info("Surveillance preference saved via IPC — but ACC is ON, not activating");
                        try { com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc(); }
                        catch (Throwable ignored) {}
                    }
                } else if (!com.overdrive.app.monitor.AccMonitor.isAccOn()) {
                    // ACC-gated like the other preference doors: nothing is armed
                    // while ACC is ON. (The stopSurveillance primitive below is a
                    // session stop, not a preference change, and stays unconditional
                    // so battery protection can always tear a live sentry down.)
                    CameraDaemon.disableSurveillance();   // fires OEM recalc
                    logger.info("Surveillance disabled via IPC");
                } else {
                    logger.info("Surveillance preference disabled via IPC — ACC is ON, nothing armed to stop");
                    try { com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc(); }
                    catch (Throwable ignored) {}
                }
            }
            
            // Stop surveillance without persisting preference (battery protection, session stop)
            if (config.has("stopSurveillance") && config.getBoolean("stopSurveillance")) {
                CameraDaemon.disableSurveillance();
                logger.info("Surveillance stopped via IPC (preference preserved)");
            }
            
            // Handle ACC state if provided
            if (config.has("accOff")) {
                boolean accOff = config.getBoolean("accOff");
                long edgeElapsedMs = config.optLong("accEdgeElapsedMs", 0L);
                boolean heldStateReplay = config.optBoolean("heldStateReplay", false);
                boolean applied = CameraDaemon.onSentryAccStateChanged(accOff, edgeElapsedMs, heldStateReplay);
                logger.info(applied
                        ? "ACC state changed via IPC: " + (accOff ? "OFF" : "ON")
                        : "Ignored stale held ACC OFF IPC (edgeElapsedMs=" + edgeElapsedMs + ")");
            }
            
            // Handle gear state if provided
            if (config.has("gear")) {
                int gear = config.getInt("gear");
                CameraDaemon.onGearChanged(gear);
                logger.info("Gear changed via IPC: " + com.overdrive.app.recording.RecordingModeManager.gearToString(gear));
            }
            
            // Handle sensitivity setting (maps to minObjectSize)
            if (config.has("sensitivity")) {
                String sensitivity = config.optString("sensitivity", "MEDIUM").toUpperCase();
                float minSize;
                switch (sensitivity) {
                    case "LOW":
                        minSize = 0.02f;  // 2% - detect distant objects
                        break;
                    case "HIGH":
                        minSize = 0.15f;  // 15% - only close objects
                        break;
                    case "MEDIUM":
                    default:
                        minSize = 0.08f;  // 8% - balanced
                        break;
                }
                applyObjectFilters(config, sentryConfig, sentry, minSize);
                configChanged = true;

                logger.info("Sensitivity set to " + sensitivity + " (minObjectSize=" + minSize + ")");
            }
            
            // Apply object detection filters (direct minObjectSize override)
            if (config.has("minObjectSize") || config.has("aiConfidence") ||
                config.has("detectPerson") || config.has("detectCar") || config.has("detectBike") ||
                config.has("detectAnimal")) {

                float minSize = (float) config.optDouble("minObjectSize", sentryConfig.getMinObjectSize());
                applyObjectFilters(config, sentryConfig, sentry, minSize);
                configChanged = true;

                logger.info("Object filters applied (sentry " + (sentry != null ? "running" : "not running") + ")");
            }
            
            // Handle pre/post record seconds
            if (config.has("preRecordSeconds") || config.has("preEventBufferSeconds")) {
                int preRecordSeconds = config.has("preRecordSeconds") 
                    ? config.optInt("preRecordSeconds", 5)
                    : config.optInt("preEventBufferSeconds", 5);
                
                // Apply to running engine if available
                if (sentry != null) {
                    sentry.setPreRecordSeconds(preRecordSeconds);
                }
                
                sentryConfig.setPreRecordSeconds(preRecordSeconds);
                configChanged = true;
                logger.info("Pre-record seconds set to: " + preRecordSeconds);
            }
            
            if (config.has("postRecordSeconds") || config.has("postEventBufferSeconds")) {
                int postRecordSeconds = config.has("postRecordSeconds")
                    ? config.optInt("postRecordSeconds", 10)
                    : config.optInt("postEventBufferSeconds", 10);
                
                // Apply to running engine if available
                if (sentry != null) {
                    sentry.setPostRecordSeconds(postRecordSeconds);
                }
                
                sentryConfig.setPostRecordSeconds(postRecordSeconds);
                configChanged = true;
                logger.info("Post-record seconds set to: " + postRecordSeconds);
            }
            
            // Handle recording quality / legacy bitrate setting.
            // Prefer the canonical `recordingQuality` (ECONOMY..MAX); accept the
            // legacy `bitrate` (LOW/MEDIUM/HIGH) only as a fallback.
            String tierIn = null;
            if (config.has("recordingQuality")) {
                tierIn = config.optString("recordingQuality", "").toUpperCase(java.util.Locale.ROOT);
            } else if (config.has("bitrate")) {
                String legacy = config.optString("bitrate", "").toUpperCase(java.util.Locale.ROOT);
                switch (legacy) {
                    case "LOW":    tierIn = "ECONOMY"; break;
                    case "MEDIUM": tierIn = "STANDARD"; break;
                    case "HIGH":   tierIn = "HIGH"; break;
                    default:       tierIn = null; break;
                }
            }
            if (tierIn != null && !tierIn.isEmpty()) {
                CameraDaemon.setRecordingQuality(tierIn);
                HttpServer.setRecordingBitrateStatic(tierIn);  // legacy alias setter; takes any string
                logger.info("Recording quality set to: " + tierIn);
            }
            
            // Handle codec setting
            if (config.has("codec")) {
                String codec = config.optString("codec", "H264").toUpperCase(java.util.Locale.ROOT);
                if (codec.equals("H264") || codec.equals("H265")) {
                    CameraDaemon.setRecordingCodec(codec);
                    // Also update HttpServer's static setting for web UI sync
                    HttpServer.setRecordingCodecStatic(codec);
                    logger.info("Recording codec set to: " + codec);
                }
            }
            
            // Persist recording settings to file so web UI can read them
            if (config.has("recordingQuality") || config.has("bitrate") || config.has("codec")) {
                HttpServer.persistSettingsStatic();
            }
            
            // SOTA: Handle flash immunity setting (0=OFF, 1=LOW, 2=MEDIUM, 3=HIGH)
            if (config.has("flashImmunity")) {
                int flashImmunity = config.optInt("flashImmunity", 2);
                
                // Apply to running engine if available
                if (sentry != null) {
                    sentry.setFlashImmunity(flashImmunity);
                }
                
                sentryConfig.setFlashImmunity(flashImmunity);
                configChanged = true;
                logger.info("Flash immunity set to: " + flashImmunity);
            }
            
            // SOTA: Handle distance preset (1-5 slider value)
            // Distance ONLY controls minObjectSize (AI detection range)
            // Block size is LOCKED at 32. Motion sensitivity is handled separately.
            if (config.has("distance")) {
                int distance = config.optInt("distance", 3);
                
                SurveillanceConfigSliders.Distance preset = SurveillanceConfigSliders.Distance.forSlider(distance);
                float minObjectSize = preset.minObjectSize;

                // Only update minObjectSize - don't touch motion sensitivity settings
                sentryConfig.setMinObjectSize(minObjectSize);
                configChanged = true;
                
                // Apply to running engine if available
                if (sentry != null) {
                    float confidence = sentryConfig.getAiConfidence();
                    boolean detectPerson = sentryConfig.isDetectPerson();
                    boolean detectCar = sentryConfig.isDetectCar();
                    boolean detectBike = sentryConfig.isDetectBike();
                    boolean detectAnimal = sentryConfig.isDetectAnimal();
                    sentry.setObjectFilters(minObjectSize, confidence, detectPerson, detectCar, detectBike, detectAnimal);
                }
                
                logger.info(String.format("Distance set via IPC: %s (minObjectSize=%.0f%%)",
                    preset.label, minObjectSize * 100));
            }
            
            // SOTA: Handle motion sensitivity slider (1-5) - SEPARATE from distance
            // Controls requiredBlocks and densityThreshold for motion detection
            // Block size is LOCKED at 32
            if (config.has("sensitivity") && config.optInt("sensitivity", -1) >= 1 && config.optInt("sensitivity", -1) <= 5) {
                int sensitivityLevel = config.optInt("sensitivity", 3);
                
                int requiredBlocks = SurveillanceConfigSliders.requiredBlocks(sensitivityLevel);

                // Convert slider 1-5 to percentage 20-100 for unified sensitivity
                int sensitivityPercent = sensitivityLevel * 20;
                
                // Update config for persistence
                sentryConfig.setRequiredBlocks(requiredBlocks);
                sentryConfig.setUnifiedSensitivity(sensitivityPercent);
                configChanged = true;
                
                // Apply to running engine if available
                if (sentry != null) {
                    sentry.setUnifiedSensitivity(sensitivityPercent);
                    sentry.setRequiredActiveBlocks(requiredBlocks);
                }
                
                logger.info(String.format("Motion sensitivity set to level %d (%d%%, alarm=%d blocks)",
                    sensitivityLevel, sensitivityPercent, requiredBlocks));
            }
            
            // Handle block sensitivity (grid motion detection) - skip if distance was set
            if (config.has("blockSensitivity") && !config.has("distance")) {
                float blockSens = (float) config.optDouble("blockSensitivity", 0.04);
                
                // Apply to running engine if available
                if (sentry != null) {
                    sentry.setBlockSensitivity(blockSens);
                }
                
                sentryConfig.setSensitivity(blockSens);
                configChanged = true;
                logger.info("Block sensitivity set to: " + blockSens);
            }
            
            // Handle required active blocks - skip if distance was set
            if (config.has("requiredActiveBlocks") && !config.has("distance")) {
                int reqBlocks = config.optInt("requiredActiveBlocks", 2);
                
                // Apply to running engine if available
                if (sentry != null) {
                    sentry.setRequiredActiveBlocks(reqBlocks);
                }
                
                sentryConfig.setRequiredBlocks(reqBlocks);
                configChanged = true;
                logger.info("Required active blocks set to: " + reqBlocks);
            }
            
            // Apply updated config to engine (if running) and ALWAYS persist to file
            if (configChanged) {
                // Apply config to running engine (syncs internal state like preRecordMs)
                if (sentry != null) {
                    sentry.setConfig(sentryConfig);
                }
                
                // ALWAYS persist to file - this is critical for config to survive restarts
                try {
                    com.overdrive.app.surveillance.SurveillanceConfigManager configManager =
                        new com.overdrive.app.surveillance.SurveillanceConfigManager();
                    configManager.saveConfig(sentryConfig);
                    logger.info("Surveillance config persisted to file (sentry " + 
                        (sentry != null ? "running" : "not running") + ")");
                } catch (Exception e) {
                    logger.error("Failed to persist surveillance config", e);
                }
            }
            
            // Note: minObjectHeight filter is now applied in C++ (yolo_detector.cpp)
            // Height filter (10% of frame) is applied BEFORE NMS in native code for efficiency
            
            // ========================================================================
            // V2 Pipeline Settings
            // ========================================================================
            
            // Environment preset (outdoor/garage/street) — sets slider defaults
            if (config.has("environmentPreset")) {
                String preset = config.optString("environmentPreset", "outdoor").toLowerCase();
                sentryConfig.setEnvironmentPreset(preset);
                if (sentry != null) {
                    sentry.applyV2EnvironmentPreset(preset);
                }
                logger.info("V2 environment preset: " + preset);
            }
            
            // Sensitivity level (1-5)
            if (config.has("sensitivityLevel")) {
                int level = config.optInt("sensitivityLevel", 3);
                sentryConfig.setSensitivityLevel(level);
                if (sentry != null) {
                    sentry.applyV2Sensitivity(level);
                }
                logger.info("V2 sensitivity level: " + level);
            }
            
            // Detection zone (close/normal/extended)
            if (config.has("detectionZone")) {
                String zone = config.optString("detectionZone", "normal").toLowerCase();
                sentryConfig.setDetectionZone(zone);
                logger.info("V2 detection zone: " + zone);
            }
            
            // Loitering time (seconds)
            if (config.has("loiteringTime")) {
                int seconds = config.optInt("loiteringTime", 3);
                sentryConfig.setLoiteringTimeSeconds(seconds);
                if (sentry != null) {
                    sentry.setV2LoiteringTime(seconds);
                }
                logger.info("V2 loitering time: " + seconds + "s");
            }
            
            // Shadow filter mode (0=OFF, 1=LIGHT, 2=NORMAL, 3=AGGRESSIVE)
            if (config.has("shadowFilter")) {
                int mode = config.optInt("shadowFilter", 2);
                sentryConfig.setShadowFilterMode(mode);
                if (sentry != null) {
                    sentry.setV2ShadowFilterMode(mode);
                }
                String[] modeNames = {"OFF", "LIGHT", "NORMAL", "AGGRESSIVE"};
                logger.info("V2 shadow filter: " + (mode >= 0 && mode <= 3 ? modeNames[mode] : "invalid"));
            }
            
            // Per-camera enable/disable
            // Quadrant mapping: Q0=front, Q1=right, Q2=rear, Q3=left
            if (config.has("cameraFront")) {
                boolean enabled = config.optBoolean("cameraFront", true);
                sentryConfig.setCameraEnabled(0, enabled);
                if (sentry != null) sentry.setV2QuadrantEnabled(0, enabled);
            }
            if (config.has("cameraRight")) {
                boolean enabled = config.optBoolean("cameraRight", true);
                sentryConfig.setCameraEnabled(1, enabled);
                if (sentry != null) sentry.setV2QuadrantEnabled(1, enabled);
            }
            if (config.has("cameraRear")) {
                boolean enabled = config.optBoolean("cameraRear", true);
                sentryConfig.setCameraEnabled(2, enabled);
                if (sentry != null) sentry.setV2QuadrantEnabled(2, enabled);
            }
            if (config.has("cameraLeft")) {
                boolean enabled = config.optBoolean("cameraLeft", true);
                sentryConfig.setCameraEnabled(3, enabled);
                if (sentry != null) sentry.setV2QuadrantEnabled(3, enabled);
            }
            
            // Developer toggles
            if (config.has("motionHeatmap")) {
                sentryConfig.setMotionHeatmapEnabled(config.optBoolean("motionHeatmap", false));
            }
            if (config.has("filterDebugLog")) {
                boolean debugEnabled = config.optBoolean("filterDebugLog", false);
                sentryConfig.setFilterDebugLogEnabled(debugEnabled);
                if (sentry != null) {
                    sentry.setFilterDebugEnabled(debugEnabled);
                }
            }
            if (config.has("telegramSendStartPing")) {
                sentryConfig.setTelegramSendStartPing(
                        config.optBoolean("telegramSendStartPing", false));
            }
            // Per-tier filter is persisted on the telegram section now — see
            // UnifiedTelegramConfig.K_TIER_*. The surveillance config is
            // unaffected, and writing through
            // setBoolean already triggers an updateSection write that the
            // gate's forceReload() will pick up on the next event.
            if (config.has("telegramNotices")) {
                com.overdrive.app.telegram.config.UnifiedTelegramConfig.setBoolean(
                        com.overdrive.app.telegram.config.UnifiedTelegramConfig.K_TIER_NOTICES,
                        config.optBoolean("telegramNotices", false));
            }
            if (config.has("telegramAlerts")) {
                com.overdrive.app.telegram.config.UnifiedTelegramConfig.setBoolean(
                        com.overdrive.app.telegram.config.UnifiedTelegramConfig.K_TIER_ALERTS,
                        config.optBoolean("telegramAlerts", true));
            }
            if (config.has("telegramCritical")) {
                com.overdrive.app.telegram.config.UnifiedTelegramConfig.setBoolean(
                        com.overdrive.app.telegram.config.UnifiedTelegramConfig.K_TIER_CRITICAL,
                        config.optBoolean("telegramCritical", true));
            }

        } catch (Exception e) {
            logger.error("Failed to apply config", e);
        }
        return null;
    }

    private static void applyObjectFilters(JSONObject config,
            com.overdrive.app.surveillance.SurveillanceConfig sentryConfig,
            com.overdrive.app.surveillance.SurveillanceEngineGpu sentry, float minSize) {
        float confidence = (float) config.optDouble("aiConfidence", sentryConfig.getAiConfidence());
        boolean detectPerson = config.optBoolean("detectPerson", sentryConfig.isDetectPerson());
        boolean detectCar = config.optBoolean("detectCar", sentryConfig.isDetectCar());
        boolean detectBike = config.optBoolean("detectBike", sentryConfig.isDetectBike());
        boolean detectAnimal = config.optBoolean("detectAnimal", sentryConfig.isDetectAnimal());

        // Apply to running engine if available
        if (sentry != null) {
            sentry.setObjectFilters(minSize, confidence, detectPerson, detectCar, detectBike, detectAnimal);
        }

        // Update config object for persistence
        sentryConfig.setMinObjectSize(minSize);
        sentryConfig.setAiConfidence(confidence);
        sentryConfig.setDetectPerson(detectPerson);
        sentryConfig.setDetectCar(detectCar);
        sentryConfig.setDetectBike(detectBike);
        sentryConfig.setDetectAnimal(detectAnimal);
    }

    /**
     * Apply ROI configuration to surveillance system.
     */
    private void applyRoi(JSONObject roiData) {
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                CameraDaemon.getGpuPipeline();
            
            if (pipeline == null || pipeline.getSentry() == null) {
                logger.warn("Cannot apply ROI - surveillance not initialized");
                return;
            }
            
            // Parse polygon points
            org.json.JSONArray pointsArray = roiData.optJSONArray("points");
            if (pointsArray == null || pointsArray.length() < 3) {
                // Clear ROI
                pipeline.getSentry().setRoiMask(null);
                logger.info("ROI cleared");
                return;
            }
            
            // Convert to float array
            float[][] points = new float[pointsArray.length()][2];
            for (int i = 0; i < pointsArray.length(); i++) {
                org.json.JSONArray point = pointsArray.getJSONArray(i);
                points[i][0] = (float) point.getDouble(0);
                points[i][1] = (float) point.getDouble(1);
            }
            
            // Apply to surveillance engine
            pipeline.getSentry().setRoiFromPolygon(points);
            logger.info("ROI applied with " + points.length + " vertices");
            
        } catch (Exception e) {
            logger.error("Failed to apply ROI", e);
        }
    }
    
    /**
     * Get current ROI data.
     */
    private JSONObject getRoiData() {
        JSONObject roi = new JSONObject();
        try {
            // For now, return empty - would need to store ROI points
            roi.put("enabled", false);
            roi.put("points", new org.json.JSONArray());
        } catch (Exception e) {
            logger.error("Failed to get ROI data", e);
        }
        return roi;
    }
    
    private JSONObject getDefaultConfig() throws Exception {
        JSONObject config = new JSONObject();
        
        // Read persisted preference (not runtime state) for the UI toggle
        boolean enabled = com.overdrive.app.config.UnifiedConfigManager.isSurveillanceEnabled();
        
        config.put("enabled", enabled);
        config.put("noiseThreshold", 0.0001);
        config.put("lightThreshold", 0.4);
        config.put("aiEnabled", true);
        config.put("scheduleEnabled", false);
        config.put("recordingQuality", CameraDaemon.getRecordingQuality());
        config.put("codec", CameraDaemon.getRecordingCodec());
        
        // Get actual values from sentry config if available
        com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
            CameraDaemon.getGpuPipeline();
        
        com.overdrive.app.surveillance.SurveillanceConfig sentryConfig = null;
        
        if (pipeline != null && pipeline.getSentry() != null) {
            com.overdrive.app.surveillance.SurveillanceEngineGpu sentry = pipeline.getSentry();
            sentryConfig = sentry.getConfig();
        }
        
        // If sentry not running, try to load from file
        if (sentryConfig == null) {
            try {
                com.overdrive.app.surveillance.SurveillanceConfigManager configManager =
                    new com.overdrive.app.surveillance.SurveillanceConfigManager();
                if (configManager.configExists()) {
                    sentryConfig = configManager.loadConfig();
                    logger.info("Loaded config from file for GET_CONFIG (sentry not running)");
                }
            } catch (Exception e) {
                logger.error("Failed to load config from file", e);
            }
        }
        
        if (sentryConfig != null) {
            // Read from config object
            config.put("minObjectSize", sentryConfig.getMinObjectSize());
            config.put("aiConfidence", sentryConfig.getAiConfidence());
            config.put("detectPerson", sentryConfig.isDetectPerson());
            config.put("detectCar", sentryConfig.isDetectCar());
            config.put("detectBike", sentryConfig.isDetectBike());
            config.put("detectAnimal", sentryConfig.isDetectAnimal());
            config.put("flashImmunity", sentryConfig.getFlashImmunity());
            config.put("preEventBufferSeconds", sentryConfig.getPreRecordSeconds());
            config.put("postEventBufferSeconds", sentryConfig.getPostRecordSeconds());
            config.put("blockSensitivity", sentryConfig.getSensitivity());
            config.put("requiredActiveBlocks", sentryConfig.getRequiredBlocks());
            
            config.put("sensitivity", SurveillanceConfigSliders.sensitivityLevel(sentryConfig.getRequiredBlocks()));
            config.put("distance", SurveillanceConfigSliders.distanceLevel(sentryConfig.getMinObjectSize()));
        } else {
            // Defaults when no config available
            config.put("sensitivity", 3);  // Default (slider value 1-5)
            config.put("distance", 3);     // ~8m (slider value 1-5)
            config.put("minObjectSize", 0.08);
            config.put("aiConfidence", 0.6);
            config.put("detectPerson", true);
            config.put("detectCar", true);
            config.put("detectBike", true);
            config.put("detectAnimal", false);
            config.put("flashImmunity", 2);  // Default MEDIUM
            config.put("preEventBufferSeconds", 5);
            config.put("postEventBufferSeconds", 10);
            config.put("blockSensitivity", 0.04);
            config.put("requiredActiveBlocks", 2);
        }
        
        // SOTA: Add lastModified timestamp for web UI sync detection
        config.put("lastModified", com.overdrive.app.config.UnifiedConfigManager.getLastModified());
        
        return config;
    }
    
    /** Device model for the backup-bundle manifest (same-device advisory). */
    private static String deviceModelString() {
        try {
            String m = android.os.Build.MODEL;
            return (m == null || m.isEmpty()) ? "unknown" : m;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private JSONObject getSurveillanceStatus() throws Exception {
        JSONObject status = new JSONObject();
        
        // Read from persisted config (not in-memory flag)
        boolean enabled = com.overdrive.app.config.UnifiedConfigManager.isSurveillanceEnabled();
        boolean active = CameraDaemon.isSurveillanceActive();
        
        status.put("enabled", enabled);
        status.put("active", active);
        status.put("recording", false);
        
        return status;
    }
    
    // ==================== VEHICLE DATA HELPERS ====================
    
    private JSONObject getVehicleData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        return monitor.getAllData();
    }
    
    private JSONObject getBatteryVoltageData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        com.overdrive.app.monitor.BatteryVoltageData data = monitor.getBatteryVoltage();
        
        if (data == null) throw new Exception("Battery voltage data not available");
        
        JSONObject json = new JSONObject();
        json.put("level", data.level);
        json.put("levelName", data.levelName);
        json.put("isWarning", data.isWarning);
        json.put("timestamp", data.timestamp);
        return json;
    }
    
    private JSONObject getBatteryPowerData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        com.overdrive.app.monitor.BatteryPowerData data = monitor.getBatteryPower();
        
        if (data == null) throw new Exception("Battery power data not available");
        
        JSONObject json = new JSONObject();
        json.put("voltageVolts", data.voltageVolts);
        json.put("isWarning", data.isWarning);
        json.put("isCritical", data.isCritical);
        json.put("healthStatus", data.getHealthStatus());
        json.put("timestamp", data.timestamp);
        return json;
    }
    
    private JSONObject getBatterySocData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        com.overdrive.app.monitor.BatterySocData data = monitor.getBatterySoc();
        
        if (data == null) throw new Exception("Battery SOC data not available");
        
        JSONObject json = new JSONObject();
        json.put("socPercent", data.socPercent);
        json.put("isLow", data.isLow);
        json.put("isCritical", data.isCritical);
        json.put("status", data.getStatus());
        json.put("timestamp", data.timestamp);
        return json;
    }
    
    private JSONObject getChargingStateData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        com.overdrive.app.monitor.ChargingStateData data = monitor.getChargingState();
        
        if (data == null) throw new Exception("Charging state data not available");
        
        JSONObject json = new JSONObject();
        json.put("stateCode", data.stateCode);
        json.put("stateName", data.stateName);
        json.put("status", data.status.name());
        json.put("isError", data.isError);
        json.put("errorType", data.errorType);
        json.put("chargingPowerKW", data.chargingPowerKW);
            // isEstimated travels WITH the number. getChargingState() substitutes a nominal
            // 3.3/7.0 kW placeholder (or an inferred engine-power figure) whenever nothing has
            // resolved a real rate, so a consumer receiving the value alone cannot tell a
            // measurement from a guess and will render the guess as measured power.
            json.put("isEstimated", data.isEstimated);
        json.put("isDischarging", data.isDischarging);
        json.put("timestamp", data.timestamp);
        return json;
    }
    
    private JSONObject getChargingPowerData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        com.overdrive.app.monitor.ChargingStateData data = monitor.getChargingState();
        
        if (data == null) throw new Exception("Charging power data not available");
        
        JSONObject json = new JSONObject();
        json.put("chargingPowerKW", data.chargingPowerKW);
            // isEstimated travels WITH the number. getChargingState() substitutes a nominal
            // 3.3/7.0 kW placeholder (or an inferred engine-power figure) whenever nothing has
            // resolved a real rate, so a consumer receiving the value alone cannot tell a
            // measurement from a guess and will render the guess as measured power.
            json.put("isEstimated", data.isEstimated);
        json.put("isDischarging", data.isDischarging);
        json.put("timestamp", data.timestamp);
        return json;
    }
    
    private JSONObject getDrivingRangeData() throws Exception {
        com.overdrive.app.monitor.VehicleDataMonitor monitor =
            com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
        com.overdrive.app.monitor.DrivingRangeData data = monitor.getDrivingRange();
        
        if (data == null) throw new Exception("Driving range data not available");
        
        JSONObject json = new JSONObject();
        json.put("elecRangeKm", data.elecRangeKm);
        json.put("fuelRangeKm", data.fuelRangeKm);
        json.put("totalRangeKm", data.totalRangeKm);
        json.put("isLow", data.isLow);
        json.put("isCritical", data.isCritical);
        json.put("status", data.getStatus());
        json.put("isPureEV", data.isPureEV());
        if (data.hasFuelPercent()) {
            json.put("fuelPercent", data.fuelPercent);
        }
        json.put("timestamp", data.timestamp);
        return json;
    }
    
    // ==================== GPS SIDECAR HANDLER ====================
    
    /**
     * Handle GPS update from LocationSidecarService.
     * Directly updates GpsMonitor's cached values - no file needed.
     */
    private void handleGpsUpdate(JSONObject request) {
        try {
            double lat = request.optDouble("lat", 0.0);
            double lng = request.optDouble("lng", 0.0);
            float speed = (float) request.optDouble("speed", 0.0);
            float heading = (float) request.optDouble("heading", 0.0);
            float accuracy = (float) request.optDouble("accuracy", 0.0);
            double altitude = request.optDouble("altitude", 0.0);
            long time = request.optLong("time", System.currentTimeMillis());
            // Monotonic since-boot fix timestamp for geo-tagging staleness — distinct
            // from "time" (send-time). Older sidecars omit it → sentinel 0, which the
            // daemon-side gate treats as "no monotonic basis" and falls back to the
            // send-time age (prior behavior, no regression).
            long fixElapsedMs = request.optLong("fixElapsedMs", 0L);
            long fixTimeUtc = request.optLong("fixTimeUtc", 0L);
            // Vertical accuracy + altitude source (elevation pipeline). Older
            // sidecars omit them → 0/false, meaning "unreported / ellipsoidal".
            float verticalAccuracy = (float) request.optDouble("vAcc", 0.0);
            boolean altitudeIsMsl = request.optBoolean("altMsl", false);

            // Directly update GpsMonitor
            com.overdrive.app.monitor.GpsMonitor.getInstance()
                .updateFromIpc(lat, lng, speed, heading, accuracy, time, altitude, fixElapsedMs,
                        verticalAccuracy, altitudeIsMsl, fixTimeUtc);
            
        } catch (Exception e) {
            logger.error("Failed to update GPS", e);
        }
    }

    // ==================== ABRP COMMAND HANDLERS ====================

    private void handleSetAbrpConfig(JSONObject request, JSONObject response) throws Exception {
        if (abrpConfig == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.abrp_not_initialized"));
            return;
        }

        String token = request.optString("token", null);
        if (token != null && !token.isEmpty()) {
            abrpConfig.setUserToken(token);
        }

        if (request.has("car_model")) {
            abrpConfig.setCarModel(request.optString("car_model", null));
        }

        boolean wasEnabled = abrpConfig.isEnabled();
        if (request.has("enabled")) {
            abrpConfig.setEnabled(request.optBoolean("enabled", false));
        }

        // Data-saving + app-gate options (applied live; the service reads config each cycle)
        if (request.has("change_only")) abrpConfig.setChangeOnly(request.optBoolean("change_only", true));
        if (request.has("min_interval_seconds")) abrpConfig.setMinIntervalSeconds(request.optInt("min_interval_seconds", 5));
        if (request.has("max_interval_seconds")) abrpConfig.setMaxIntervalSeconds(request.optInt("max_interval_seconds", 120));
        if (request.has("gate_on_app")) abrpConfig.setGateOnApp(request.optBoolean("gate_on_app", false));
        if (request.has("app_package")) abrpConfig.setAppPackage(request.optString("app_package", "com.iternio.abrpapp"));
        if (request.has("app_active_mode")) abrpConfig.setAppActiveMode(request.optString("app_active_mode", "foreground"));
        if (request.has("app_grace_seconds")) abrpConfig.setAppGraceSeconds(request.optInt("app_grace_seconds", 90));

        abrpConfig.save();

        // Start or stop service if enabled state changed
        boolean nowEnabled = abrpConfig.isEnabled();
        if (abrpService != null && wasEnabled != nowEnabled) {
            if (nowEnabled && abrpConfig.isConfigured()) {
                abrpService.start();
                logger.info("ABRP service started via IPC");
            } else {
                abrpService.stop();
                logger.info("ABRP service stopped via IPC");
            }
        }

        response.put("success", true);
        response.put("message", "ABRP config updated");
    }

    private void handleGetAbrpConfig(JSONObject response) throws Exception {
        if (abrpConfig == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.abrp_not_initialized"));
            return;
        }

        response.put("success", true);
        response.put("config", abrpConfig.toJson());
    }

    private void handleGetAbrpStatus(JSONObject response) throws Exception {
        if (abrpService == null) {
            // Return basic status when service is not initialized
            JSONObject status = new JSONObject();
            status.put("running", false);
            status.put("totalUploads", 0);
            status.put("failedUploads", 0);
            status.put("lastUploadTime", 0);
            status.put("consecutiveFailures", 0);
            status.put("currentInterval", 0);
            response.put("success", true);
            response.put("status", status);
            return;
        }

        response.put("success", true);
        response.put("status", abrpService.getStatus());
    }

    private void handleDeleteAbrpToken(JSONObject response) throws Exception {
        if (abrpConfig == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.abrp_not_initialized"));
            return;
        }

        abrpConfig.deleteToken();
        abrpConfig.save();

        if (abrpService != null && abrpService.isRunning()) {
            abrpService.stop();
            logger.info("ABRP service stopped after token deletion");
        }

        response.put("success", true);
        response.put("message", "ABRP token deleted");
    }

    // ==================== MQTT HANDLER METHODS ====================

    private void handleGetMqttConnections(JSONObject response) throws Exception {
        if (mqttManager == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.mqtt_not_initialized"));
            return;
        }
        response.put("success", true);
        response.put("connections", mqttManager.getAllStatus());
        response.put("maxConnections", com.overdrive.app.mqtt.MqttConnectionStore.MAX_CONNECTIONS);
    }

    private void handleAddMqttConnection(JSONObject request, JSONObject response) throws Exception {
        if (mqttManager == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.mqtt_not_initialized"));
            return;
        }

        com.overdrive.app.mqtt.MqttConnectionConfig added = mqttManager.addConnection(request);
        if (added != null) {
            response.put("success", true);
            response.put("connection", added.toSafeJson());
            response.put("message", "MQTT connection added");
        } else {
            response.put("success", false);
            response.put("error", Messages.get("errors.max_connections_reached", com.overdrive.app.mqtt.MqttConnectionStore.MAX_CONNECTIONS));
        }
    }

    private void handleUpdateMqttConnection(JSONObject request, JSONObject response) throws Exception {
        if (mqttManager == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.mqtt_not_initialized"));
            return;
        }

        String id = request.optString("id", null);
        if (id == null || id.isEmpty()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.missing_connection_id"));
            return;
        }

        boolean updated = mqttManager.updateConnection(id, request);
        response.put("success", updated);
        if (updated) {
            response.put("message", "MQTT connection updated");
        } else {
            response.put("error", Messages.get("errors.connection_not_found", id));
        }
    }

    private void handleDeleteMqttConnection(JSONObject request, JSONObject response) throws Exception {
        if (mqttManager == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.mqtt_not_initialized"));
            return;
        }

        String id = request.optString("id", null);
        if (id == null || id.isEmpty()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.missing_connection_id"));
            return;
        }

        boolean deleted = mqttManager.deleteConnection(id);
        response.put("success", deleted);
        if (deleted) {
            response.put("message", "MQTT connection deleted");
        } else {
            response.put("error", Messages.get("errors.connection_not_found", id));
        }
    }

    private void handleGetMqttStatus(JSONObject response) throws Exception {
        if (mqttManager == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.mqtt_not_initialized"));
            return;
        }
        response.put("success", true);
        response.put("connections", mqttManager.getAllStatus());
    }

    private void handleGetMqttTelemetry(JSONObject response) throws Exception {
        if (mqttManager == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.mqtt_not_initialized"));
            return;
        }
        response.put("success", true);
        response.put("telemetry", mqttManager.getLatestTelemetry());
    }

    // ==================== UPDATE HANDLERS ====================
    // Mirror UpdateApiHandler.handleCheck/handleInstall but invoked over IPC
    // (port 19877) so other-process daemons can drive an update without going
    // through the loopback-trusted HTTP path.

    private void handleCheckUpdate(JSONObject response) throws Exception {
        android.content.Context ctx = CameraDaemon.getAppContext();
        if (ctx == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_app_context_not_ready"));
            return;
        }

        // Channel-aware, mirroring UpdateApiHandler.handleCheck. Alpha is a
        // pick-any archive — there's no single "the update", so report
        // not-available + the channel marker; the Telegram handler then lists
        // versions (LIST_VERSIONS) instead of offering a single Install button.
        com.overdrive.app.config.UnifiedConfigManager.forceReload();
        String channel = com.overdrive.app.config.UnifiedConfigManager.getUpdateChannel();
        response.put("channel", channel);
        if (com.overdrive.app.updater.AppUpdater.CHANNEL_ALPHA.equals(channel)) {
            response.put("success", true);
            response.put("available", false);
            response.put("currentVersion",
                    com.overdrive.app.updater.AppUpdater.getDisplayVersionFromFile());
            return;
        }

        JSONObject result = null;
        try {
            result = UpdateQueries.check(ctx);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (result == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_check_timed_out"));
            return;
        }
        copyUpdateResult(result, response);
    }

    /**
     * Enumerate the alpha archive over IPC (mirrors UpdateApiHandler /versions).
     * Returns {success, channel, currentVersion, versions:[{version,tag,
     * relation,publishedAt}]}. Used by the Telegram /update handler on the
     * alpha channel to present a pick-any list.
     */
    private void handleListVersions(JSONObject response) throws Exception {
        android.content.Context ctx = CameraDaemon.getAppContext();
        if (ctx == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_app_context_not_ready"));
            return;
        }
        JSONObject result = null;
        try {
            result = UpdateQueries.listVersions(ctx);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (result == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_check_timed_out"));
            return;
        }
        if (!result.has("error")) result.put("available", true);
        copyUpdateResult(result, response);
    }

    private static void copyUpdateResult(JSONObject result, JSONObject response) throws Exception {
        java.util.Iterator<String> keys = result.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            response.put(key, result.opt(key));
        }
        response.put("success", !result.has("error"));
    }

    /** Return the resolved update channel. */
    private void handleGetChannel(JSONObject response) throws Exception {
        com.overdrive.app.config.UnifiedConfigManager.forceReload();
        response.put("success", true);
        response.put("channel", com.overdrive.app.config.UnifiedConfigManager.getUpdateChannel());
    }

    /**
     * Switch the update channel from Telegram. Validates against the
     * {alpha, braveheart} allowlist (the bot is owner-paired, but keep the
     * policy uniform with the HTTP endpoint).
     */
    private void handleSetChannel(JSONObject request, JSONObject response) throws Exception {
        // Public-mode block mirrors UpdateApiHandler.handleSetChannel and the
        // sibling IPC handleInstallUpdate — keeps the channel-write policy
        // uniform across all three surfaces (defense-in-depth; this IPC server
        // is loopback-only, but a client must not flip the owner's channel in
        // public mode any more than the HTTP twin lets a tunnel visitor do so).
        if (CameraDaemon.isPublicMode()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_disabled_in_public_mode"));
            return;
        }
        String value = request.optString("channel", "");
        if (!com.overdrive.app.updater.AppUpdater.CHANNEL_ALPHA.equals(value)
                && !com.overdrive.app.updater.AppUpdater.CHANNEL_BRAVEHEART.equals(value)) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_invalid_channel"));
            return;
        }
        boolean ok = com.overdrive.app.config.UnifiedConfigManager.setUpdateChannel(value);
        response.put("success", ok);
        if (ok) {
            com.overdrive.app.config.UnifiedConfigManager.forceReload();
            response.put("channel", value);
        } else {
            response.put("error", Messages.get("errors.update_channel_write_failed"));
        }
    }

    /**
     * Two-stage install:
     *   1. Sync check to populate latestDownloadUrl (so /install can't be used
     *      as a blind download trigger, mirroring UpdateApiHandler).
     *   2. Plant the Telegram post-update hint (so the new process's first
     *      tunnel notification frames as "updated to X" instead of generic
     *      "URL changed"), then kick off downloadAndInstall on a background
     *      thread. The IPC reply returns immediately because the daemon dies
     *      mid-install.
     *
     * Progress reporting reuses /data/local/tmp/overdrive_update_progress.json
     * via UpdateApiHandler-style writes so the same polling path serves both
     * the webapp and Telegram.
     */
    private static void handleInstallUpdate(JSONObject request, JSONObject response) throws Exception {
        android.content.Context ctx = CameraDaemon.getAppContext();
        if (ctx == null) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_app_context_not_ready"));
            return;
        }

        // Public-mode block mirrors UpdateApiHandler.handleInstall — the bot
        // is already owner-paired but this keeps the policy uniform.
        if (CameraDaemon.isPublicMode()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_disabled_in_public_mode"));
            return;
        }

        // A hidden Service Mode visit holds every update (Telegram's and the app's alike).
        if (com.overdrive.app.updater.UpdateHold.isHeld()) {
            response.put("success", false);
            response.put("error", Messages.get("service_mode.update_held"));
            return;
        }

        // Shared single-install gate (covers web + app-IPC + Telegram-IPC, all
        // in this daemon JVM). Acquire BEFORE prepareInstall/network so a
        // concurrent trigger is rejected early. endInstall() on every pre-spawn
        // bail below; the success path leaves it held (process dies during
        // install, INSTALL_STALE_MS self-recovers).
        if (!com.overdrive.app.updater.AppUpdater.tryBeginInstall()) {
            response.put("success", false);
            response.put("error", Messages.get("errors.update_already_in_progress"));
            // The app matches this code, not the localized text.
            response.put("code", "update_in_progress");
            return;
        }

        com.overdrive.app.updater.AppUpdater updater =
                new com.overdrive.app.updater.AppUpdater(ctx);

        final String[] versionRef = {null};

        // Targeted (alpha pick): a "version" tag selects a specific archived
        // release. Resolve it SERVER-SIDE (prepareInstall, never a client URL)
        // and SKIP the braveheart available-gate — alpha never returns
        // onUpdateAvailable, so the gate would dead-on-arrival every alpha
        // install. Mirrors UpdateApiHandler.handleInstall.
        String version = request.optString("version", "");
        if (version != null && !version.isEmpty()) {
            // Channel/tag guard (mirrors UpdateApiHandler): an alpha* targeted
            // install is only valid on the alpha channel — reject it on
            // braveheart so the wrong per-channel baseline can't be corrupted.
            com.overdrive.app.config.UnifiedConfigManager.forceReload();
            String activeChannel = com.overdrive.app.config.UnifiedConfigManager.getUpdateChannel();
            // Strict tag validation (not a loose prefix) + channel match.
            if (!com.overdrive.app.updater.AppUpdater.isValidAlphaTag(version)
                    || !com.overdrive.app.updater.AppUpdater.CHANNEL_ALPHA.equals(activeChannel)) {
                com.overdrive.app.updater.AppUpdater.endInstall();
                try { updater.close(); } catch (Exception ignored) {}
                response.put("success", false);
                response.put("error", Messages.get("errors.update_channel_tag_mismatch"));
                return;
            }
            // Bound the alpha resolve so it can't run past the app's IPC read
            // budget. prepareInstall hits the GitHub API via buildClient(15,15)
            // (connect 15s + read 15s, NO callTimeout), and a slow proxy probe
            // can stack on top — a worst case ~30s, well past MainActivity's
            // hard 25s socket read. Past that the app's DaemonIpcClient.send
            // returns null and the app shows a FALSE "head unit unreachable"
            // error, then is surprised by the restart when the install lands
            // anyway. The braveheart path below already caps its pre-install
            // wait at 20s (lock.wait(20_000)); cap the alpha path the same way
            // so BOTH channels reply within ~20s and the app's 25s margin holds.
            // (The web path has no such socket cutoff, so it just waited — this
            // closes the app-vs-web divergence on slow networks.)
            final Object aLock = new Object();
            final boolean[] aDone = {false};
            final String[] aResolved = {null};
            final String[] aErr = {null};
            new Thread(() -> {
                try {
                    String r = updater.prepareInstall(version);
                    synchronized (aLock) { aResolved[0] = r; aDone[0] = true; aLock.notify(); }
                } catch (Exception e) {
                    synchronized (aLock) {
                        aErr[0] = e.getMessage() != null ? e.getMessage() : "resolve failed";
                        aDone[0] = true; aLock.notify();
                    }
                }
            }, "AlphaPrepareInstall").start();
            try {
                synchronized (aLock) {
                    if (!aDone[0]) aLock.wait(20_000);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            boolean resolved;
            synchronized (aLock) { resolved = aDone[0]; }
            if (!resolved) {
                // Cap exceeded — reply an error within budget rather than let the
                // app's socket read time out and mis-report "daemon down". The
                // orphaned resolve thread may finish later, but we never read
                // versionRef[0] / start the install thread on this path, and
                // close() below tears down the updater's resources, so the late
                // return is inert.
                com.overdrive.app.updater.AppUpdater.endInstall();
                try { updater.close(); } catch (Exception ignored) {}
                response.put("success", false);
                response.put("error", Messages.get("errors.update_check_timed_out"));
                return;
            }
            if (aErr[0] != null) {
                com.overdrive.app.updater.AppUpdater.endInstall();
                try { updater.close(); } catch (Exception ignored) {}
                response.put("success", false);
                // pt/he Telegram maps the English line to its own error_details text.
                response.put("error", com.overdrive.app.telegram.TelegramMessages.mapsTechnicalDetails()
                        ? Messages.withLocale("en", () -> Messages.get(
                                "errors.update_pre_install_failed_with_detail", aErr[0]))
                        : Messages.get("errors.update_pre_install_failed_with_detail",
                                com.overdrive.app.updater.AppUpdater.userFacingCheckError(aErr[0])));
                return;
            }
            versionRef[0] = aResolved[0];
        } else {
            final Object lock = new Object();
            final boolean[] done = {false};
            final boolean[] available = {false};
            final String[] err = {null};

            updater.checkForUpdate(new com.overdrive.app.updater.AppUpdater.UpdateCallback() {
                @Override public void onUpdateAvailable(String c, String n, String rn) {
                    available[0] = true;
                    versionRef[0] = n;
                    synchronized (lock) { done[0] = true; lock.notify(); }
                }
                @Override public void onNoUpdate(String c) {
                    synchronized (lock) { done[0] = true; lock.notify(); }
                }
                @Override public void onError(String e) {
                    err[0] = e;
                    synchronized (lock) { done[0] = true; lock.notify(); }
                }
            });
            try {
                synchronized (lock) {
                    if (!done[0]) lock.wait(20_000);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (err[0] != null) {
                com.overdrive.app.updater.AppUpdater.endInstall();
                try { updater.close(); } catch (Exception ignored) {}
                response.put("success", false);
                // pt/he Telegram maps the English line to its own error_details text.
                response.put("error", com.overdrive.app.telegram.TelegramMessages.mapsTechnicalDetails()
                        ? Messages.withLocale("en", () -> Messages.get(
                                "errors.update_pre_install_failed_with_detail", err[0]))
                        : Messages.get("errors.update_pre_install_failed_with_detail",
                                com.overdrive.app.updater.AppUpdater.userFacingCheckError(err[0])));
                return;
            }
            if (!available[0]) {
                com.overdrive.app.updater.AppUpdater.endInstall();
                try { updater.close(); } catch (Exception ignored) {}
                response.put("success", false);
                response.put("error", Messages.get("errors.update_no_update_available"));
                return;
            }
        }

        String storageError = updater.getUpdateStorageError();
        if (storageError != null) {
            com.overdrive.app.updater.AppUpdater.endInstall();
            try { updater.close(); } catch (Exception ignored) {}
            response.put("success", false);
            response.put("error", storageError);
            return;
        }

        // Pre-spawn synchronous region: must release the shared gate on ANY
        // throw before the install thread starts. handleCommand's outer catch
        // only sets response.error — it does NOT call AppUpdater.endInstall().
        // So a JSONException from response.put, or an OOM on Thread spawn, would
        // otherwise wedge the shared gate (web + app + Telegram) for
        // INSTALL_STALE_MS with no install running. Guard it ourselves and
        // rethrow so handleCommand still surfaces the error to the caller. The
        // gate must only be released for throws BEFORE Thread.start() succeeds —
        // once the install thread is running the held gate is correct (its own
        // onError/onSuccess/crash handlers own it).
        try {
            // Plant the Telegram post-update hint so the new process's first
            // notifyTunnel handler frames the message as "Overdrive updated to X".
            // Best-effort: failure here just falls back to the generic "URL
            // changed" copy. We're already in the daemon process (UID 2000), and
            // /data/local/tmp/ is world-writable for shell, so a direct
            // FileWriter is both simpler and avoids the AdbDaemonLauncher path
            // (which would EACCES on the app's adbkey when called from here).
            try {
                // Only write a canonical "<channel>-v<semver>" hint. If the
                // resolved label is non-canonical (e.g. the literal "unknown"
                // sentinel from a version-less APK on a bare tag), fall back to
                // the running build's BuildConfig identity so the Telegram
                // message never reads "Overdrive updated to unknown".
                String hintVersion =
                        com.overdrive.app.updater.AppUpdater.channelOfLabel(versionRef[0]) != null
                                ? versionRef[0]
                                : com.overdrive.app.updater.AppUpdater.getInstalledVersion();
                try (java.io.Writer fw = new java.io.OutputStreamWriter(RemovableStorageFs.openOutput(new java.io.File(com.overdrive.app.updater.UpdateLifecycle.TELEGRAM_POST_UPDATE_HINT_FILE)), java.nio.charset.StandardCharsets.UTF_8)) {
                    fw.write(hintVersion);
                    fw.write('\n');
                }
            } catch (Exception ignored) {}

            // Write the "queued" record SYNCHRONOUSLY, BEFORE replying scheduled —
            // mirrors UpdateApiHandler. If we only wrote it on the bg thread (after
            // the reply), the app's first GET_UPDATE_PROGRESS poll could race in and
            // read a PRIOR install's persisted terminal record (e.g. a stale
            // phase=error or installing@100), then falsely abort/short-circuit a
            // perfectly healthy install. Seeding queued first guarantees the first
            // poll sees THIS install's state.
            writeInstallProgress("queued", 0, Messages.get("messages.update_queued"), null);

            // Start install on a background thread. The IPC reply returns now
            // because the daemon dies mid-install; Telegram polls progress via a
            // separate IPC request (CHECK_UPDATE-style polling isn't needed —
            // /data/local/tmp/overdrive_update_progress.json is already tailed by
            // the webapp; the Telegram bot reads it on demand instead).
            new Thread(() -> {
                try {
                    updater.downloadAndInstall(new com.overdrive.app.updater.AppUpdater.InstallCallback() {
                    @Override public void onProgress(String message) {
                        String m = message == null ? "" : message;
                        String phase = "downloading";
                        if (m.contains("Verifying")) phase = "verifying";
                        else if (m.contains("Stopping daemons")) phase = "stopping_daemons";
                        else if (m.contains("Installing") || m.contains("installed")) phase = "installing";
                        writeInstallProgress(phase, -1, UpdateProgress.stepMessage(phase, m), null);
                    }
                    @Override public void onDownloadProgress(int percent) {
                        // Coalesce: AppUpdater can fire this every percent;
                        // writeInstallProgress is a full-file JSON rewrite.
                        // Throttle to ≥2% steps or 500ms cadence so disk
                        // write latency doesn't cap download throughput.
                        long now = System.currentTimeMillis();
                        boolean atEdge = percent < 0 || percent >= 99
                                || dlLastPct < 0;
                        boolean stepEnough = (percent - dlLastPct) >= 2;
                        boolean timeEnough = (now - dlLastAt) >= 500;
                        if (!(atEdge || stepEnough || timeEnough)) return;
                        dlLastPct = percent;
                        dlLastAt = now;
                        writeInstallProgress("downloading", percent,
                                percent < 0
                                    ? Messages.get("messages.update_downloading_indeterminate")
                                    : Messages.get("messages.update_downloading_with_percent", percent),
                                null);
                    }
                    private int dlLastPct = -1;
                    private long dlLastAt = 0;
                    @Override public void onSuccess() {
                        writeInstallProgress("installing", 100,
                                Messages.get("messages.update_installing_finishing"), null);
                        // Leave the gate held — pm install kills us; INSTALL_STALE_MS
                        // self-recovers. close() is idempotent/defensive.
                        try { updater.close(); } catch (Exception ignored) {}
                    }
                    @Override public void onError(String error) {
                        writeInstallProgress("error", -1, Messages.get("messages.update_install_failed"), error);
                        // Install failed before process death — release the gate so
                        // a retry isn't blocked for INSTALL_STALE_MS.
                        com.overdrive.app.updater.AppUpdater.endInstall();
                        // Pre-kill failure (download/verify): this daemon is still
                        // alive, so the detached install script — the only code
                        // that cleans up the Telegram success hint and surfaces
                        // the failure to the owner — is NEVER reached. Do both
                        // here: drop the stale success hint (so an unrelated tunnel
                        // rotation can't later fire a false "updated to X") and tell
                        // the owner now, symmetric with the app/web pollers that
                        // already read phase=error from this still-alive daemon.
                        surfaceIpcInstallFailure(error);
                        try { updater.close(); } catch (Exception ignored) {}
                    }
                    });
                } catch (Exception e) {
                    writeInstallProgress("error", -1, Messages.get("messages.update_install_crashed"), e.getMessage());
                    com.overdrive.app.updater.AppUpdater.endInstall();
                    // Same pre-kill cleanup + owner notify as the onError branch.
                    surfaceIpcInstallFailure(e.getMessage());
                    try { updater.close(); } catch (Exception ignored) {}
                }
            }, "TelegramUpdate-Install").start();
        } catch (Throwable t) {
            // Threw BEFORE the install thread started (e.g. OOM on spawn) — the
            // thread's own handlers never run, so release the shared gate here.
            com.overdrive.app.updater.AppUpdater.endInstall();
            try { updater.close(); } catch (Exception ignored) {}
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        }

        response.put("success", true);
        response.put("status", "scheduled");
        response.put("remoteVersion", versionRef[0] != null ? versionRef[0] : "");
    }

    /**
     * updnotice: the main app's Update button's install (INSTALL_UPDATE for the Braveheart release core offers), for the
     * launcher's update notice: the same checks (public mode, a hidden Service Mode visit, one install at a time, the
     * release check, storage), the same queued record and install thread. Blocks up to about 20 s (the release check).
     * Its reply as INSTALL_UPDATE's: {@code status} "scheduled", else {@code error} (with {@code code}
     * "update_in_progress" when another install runs).
     */
    public static JSONObject installUpdate() throws Exception {
        JSONObject response = new JSONObject();
        handleInstallUpdate(new JSONObject(), response);
        return response;
    }

    static void writeInstallProgress(String phase, int percent, String message, String error) {
        JSONObject r = new JSONObject();
        try {
            r.put("phase", phase);
            r.put("percent", percent);
            r.put("message", message != null ? message : "");
            if (error != null) r.put("error", error);
            r.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {}
        try (java.io.Writer fw = new java.io.OutputStreamWriter(RemovableStorageFs.openOutput(new java.io.File(com.overdrive.app.util.ScratchRoot.path("overdrive_update_progress.json"))), java.nio.charset.StandardCharsets.UTF_8)) {
            fw.write(r.toString());
        } catch (Exception ignored) {}
        // updnotice: the launcher's update sheet hears it too, pushed over the rails' widgets extension
        com.overdrive.app.updater.UpdateNotice.progress(phase, percent, message, error);
    }

    /**
     * Pre-kill (download/verify) install-failure cleanup for an IPC-triggered
     * install. handleInstallUpdate plants TELEGRAM_POST_UPDATE_HINT_FILE (the
     * "updated to X" success hint) BEFORE the background download starts — the
     * web path does NOT. A failure that bails out before runDetachedInstall
     * leaves this daemon alive, so the detached script (the only code that
     * deletes the success hint and surfaces the failure) never runs. That left
     * two defects on this path: (1) the stale success hint persisted for up to
     * 24h, so the NEXT unrelated tunnel rotation made the reborn bot send a
     * FALSE "Overdrive updated to X"; (2) the Telegram owner was never told the
     * install failed (the app/web pollers see phase=error, but the bot already
     * replied "scheduled" and waits silently for a hint). Fix both here:
     *   1. Delete the success hint so it can't later fire a false success.
     *   2. Notify the owner directly via TelegramNotifier (IPC to the bot
     *      daemon on 19880) — symmetric with the app/web failure surfaces.
     * Gate on the success hint having existed so a web-triggered install (which
     * never plants it) doesn't message the Telegram owner about an install they
     * didn't start from Telegram, matching the detached script's failure gate.
     */
    private static void surfaceIpcInstallFailure(String error) {
        java.io.File hint = new java.io.File(
                com.overdrive.app.updater.UpdateLifecycle.TELEGRAM_POST_UPDATE_HINT_FILE);
        boolean wasIpcTriggered = RemovableStorageFs.exists(hint);
        if (wasIpcTriggered) {
            try { RemovableStorageFs.delete(hint); } catch (Exception ignored) {}
        }
        if (!wasIpcTriggered) return;
        String raw = (error != null && !error.trim().isEmpty())
                ? error.trim() : Messages.get("telegram.update.unknown_reason");
        // Localize known backend failures and Markdown-escape English details
        // before handing the copy to the bot's legacy Markdown send path.
        String reason = com.overdrive.app.telegram.TelegramMessages
                .technicalDetail(raw);
        // TelegramNotifier runs the IPC on its own background executor + gates
        // on the criticalAlerts toggle (matching the bot-side failure message
        // category). Copy follows the app locale through TelegramMessages.
        try {
            com.overdrive.app.telegram.TelegramNotifier.sendMessage(
                    com.overdrive.app.telegram.TelegramMessages.get(
                            "update.install_failed", reason),
                    "CRITICAL");
        } catch (Exception ignored) {}
    }

    /**
     * Read the install-progress file and return it to the app process (UID
     * 10xxx can't read /data/local/tmp/ directly). Mirrors
     * UpdateApiHandler.handleProgress: returns an "idle" sentinel when no
     * install has run, and self-recovers a stale non-terminal state (daemon
     * killed mid-download leaves the JSON frozen) older than 5 min back to
     * "idle" so the app's poll loop doesn't spin forever on a dead transfer.
     * response always carries success=true plus {phase, percent, message[, error]}.
     */
    private void handleGetUpdateProgress(JSONObject response) throws Exception {
        response.put("success", true);
        java.io.File f = new java.io.File(com.overdrive.app.util.ScratchRoot.path("overdrive_update_progress.json"));
        String json = null;
        if (RemovableStorageFs.exists(f)) {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(RemovableStorageFs.openInput(f)))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                json = sb.toString().trim();
            } catch (Exception ignored) {}
        }
        JSONObject parsed = UpdateProgress.parse(json);
        if (parsed != null) {
            try {
                response.put("phase", parsed.optString("phase", ""));
                response.put("percent", parsed.optInt("percent", -1));
                response.put("message", parsed.optString("message", ""));
                if (parsed.has("error")) {
                    String error = parsed.optString("error");
                    response.put("error", com.overdrive.app.updater.AppUpdater.isStorageError(error)
                            ? Messages.get("errors.update_storage_low") : error);
                }
                return;
            } catch (Exception ignored) {}
        }
        JSONObject idle = UpdateProgress.idle();
        response.put("phase", idle.optString("phase"));
        response.put("percent", idle.optInt("percent", -1));
        response.put("message", idle.optString("message"));
    }

    /**
     * Upload a single daemon's log to the Cloudflare Worker and return the
     * short retrieval code. Braveheart-only (LogUploader.isUploadConfigured()
     * is false otherwise). Runs synchronously on the IPC worker thread — the
     * upload itself is network-bound but capped by LogUploader's timeouts.
     * request: { daemon: "<key>" }   response: { success, code } | { error }
     */
    private void handleUploadLog(JSONObject request, JSONObject response) throws Exception {
        if (!com.overdrive.app.logging.LogUploader.isUploadConfigured()) {
            response.put("success", false);
            response.put("error", "Log upload is not available in this build");
            response.put("reason", "unavailable");
            response.put("message", Messages.get("errors.logs_upload_unavailable"));
            return;
        }
        String daemon = request.optString("daemon", "");
        String path = com.overdrive.app.logging.DaemonLogPaths.pathFor(daemon);
        if (path == null) {
            response.put("success", false);
            response.put("error", "Unknown daemon. Try: "
                    + com.overdrive.app.logging.DaemonLogPaths.keyList());
            return;
        }
        String version = com.overdrive.app.updater.AppUpdater.getDisplayVersionFromFile();
        com.overdrive.app.logging.LogUploader.Result res =
                com.overdrive.app.logging.LogUploader.upload(path, daemon, version);
        response.put("success", res.ok);
        if (res.ok) {
            response.put("code", res.code);
            response.put("daemon", daemon);
        } else {
            // "error" stays English for Telegram; the app toast shows "message".
            response.put("error", res.error != null ? res.error : "upload failed");
            if (res.reason != null) {
                response.put("reason", res.reason);
                response.put("message", Messages.get("errors.logs_upload_" + res.reason));
            }
        }
    }

    private static long exactDoorReadValue(Object encoded, long unavailable) {
        if (!(encoded instanceof Number)) return unavailable;
        try {
            return new java.math.BigDecimal(encoded.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException malformed) {
            return unavailable;
        }
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (Exception e) {
            logger.error("Error stopping IPC server", e);
        }
        // SOTA FIX: Kill all active connections immediately on shutdown
        threadPool.shutdownNow();
    }
}
