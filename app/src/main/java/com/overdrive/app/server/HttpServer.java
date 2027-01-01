package com.overdrive.app.server;

import com.overdrive.app.diagnostics.WorkTrace;
import android.content.res.AssetManager;
import android.util.Base64;

import com.overdrive.app.auth.AuthManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.diagnostics.DebugTrace;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.genai.GenAiConfig;
import com.overdrive.app.monitor.AccMonitor;
import com.overdrive.app.monitor.BatteryMonitor;
import com.overdrive.app.surveillance.GpuPipelineConfig;
import com.overdrive.app.surveillance.HardwareEventRecorderGpu;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * HTTP Server - serves web UI and WebSocket H.264 streaming.
 * Listens on 0.0.0.0:8080 for tunnel access.
 * 
 * Single-port WebSocket: /ws endpoint upgrades to WebSocket for H.264 streaming
 * This allows Cloudflare tunnel to work (only one port needed).
 * 
 * API handlers are modularized into separate classes:
 * - RecordingsApiHandler: /api/recordings, /video/*
 * - SurveillanceApiHandler: /api/surveillance/*
 * - StreamingApiHandler: /api/stream/*
 * - GpsApiHandler: /api/gps/*
 * - QualitySettingsApiHandler: /api/settings/quality
 */
public class HttpServer {

    private static final String WEB_ROOT = com.overdrive.app.util.ScratchRoot.path("web");
    /**
     * The Widget Builder previews widgets in the faces the car draws them with: glasskit's Barlow, read from
     * the APK's assets rather than a second copy under web/. These three exact request paths are the whole
     * route; the asset name always comes from this table, never from the request.
     */
    private static final java.util.Map<String, String> GLASS_FONTS = glassFonts();
    private final int port;
    private final AssetCatalogCache assetCatalogs = new AssetCatalogCache();
    // stop() runs on a different thread from start()/accept(); volatile is
    // required so it always closes the currently published listener socket.
    private volatile ServerSocket serverSocket;
    private volatile boolean running = true;

    /** Consecutive bind failures, reset on a successful bind. */
    private int bindFailures;

    // Bound both active handlers and accepted-but-not-yet-serviced sockets.
    // Executors.newFixedThreadPool(32) limits workers but uses an unbounded
    // LinkedBlockingQueue, allowing slow clients to accumulate sockets/Fds.
    private static final int HTTP_WORKER_THREADS = 32;
    private static final int HTTP_PENDING_CONNECTIONS = 64;
    // Accept-loop only (single thread): throttle for the capacity warning.
    private long lastCapacityWarnNs = 0L;
    private int suppressedCapacityWarns = 0;
    private long lastRefusedPeerLogNs = 0L;
    private int suppressedRefusedPeers = 0;
    private final ExecutorService threadPool = new ThreadPoolExecutor(
            HTTP_WORKER_THREADS,
            HTTP_WORKER_THREADS,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(HTTP_PENDING_CONNECTIONS),
            Executors.defaultThreadFactory(),
            new ThreadPoolExecutor.AbortPolicy());
    // Track queued as well as running sockets so stop() can close every accepted
    // connection, including tasks removed from the executor queue by shutdownNow.
    private final Object clientLock = new Object();
    private final Set<Socket> clientSockets = new HashSet<>();

    /** Pending-connection backlog for the listening socket (see run loop). */
    static final int LISTEN_BACKLOG = 128;
    /**
     * Read-ahead for a request: a typical head and small body in one fill. Bulk body and
     * WebSocket payload reads of at least this size bypass it, as with the former 8 KB.
     */
    static final int REQUEST_INPUT_BUFFER_BYTES = 2048;

    public HttpServer(int port) {
        this.port = port;
    }

    // Re-extracting the entire bundled web UI (including translations and the 3D
    // model) on every daemon restart causes avoidable flash writes and startup
    // stalls. A completed extraction is reusable until the installed APK changes.
    // The stamp is committed LAST: a failed/aborted extraction cannot mark an
    // incomplete web tree as current. The external overlay icons are checked too.
    private static final String WEB_ASSET_STAMP = ".overdrive-apk-assets-v1";

    /** Compatibility entry point without an APK identity: always refresh. */
    public static void extractWebAssets(AssetManager assetManager) {
        extractWebAssets(assetManager, null);
    }

    /**
     * Extract APK web assets once per APK installation, not once per daemon start.
     * A missing/changed APK identity or incomplete extraction uses the original
     * full-refresh path. The APK path comes from the daemon's own classpath.
     */
    public static synchronized void extractWebAssets(AssetManager assetManager, String apkPath) {
        if (assetManager == null) {
            CameraDaemon.log("AssetManager is null, skipping web asset extraction");
            return;
        }

        String expectedStamp = apkAssetStamp(apkPath);
        try {
            File webRoot = new File(WEB_ROOT);
            boolean cacheHit = expectedStamp != null
                    && webAssetCacheValid(webRoot, expectedStamp);
            StringBuilder manifest = new StringBuilder();
            if (cacheHit) {
                CameraDaemon.log("Reusing existing web assets (APK unchanged)");
            } else {
                // APK changed, the extracted files were removed, or the last
                // extraction did not finish. Keep the existing full-refresh path.
                if (webRoot.exists()) {
                    deleteRecursive(webRoot);
                    CameraDaemon.log("Deleted existing web assets for fresh extraction");
                }
                if (!webRoot.mkdirs() && !webRoot.isDirectory()) {
                    throw new java.io.IOException("Cannot create web assets directory: " + webRoot);
                }
            
                // Extract web/local and web/shared directories
                extractAssetDir(assetManager, "web/local", new File(WEB_ROOT, "local"), manifest);
                extractAssetDir(assetManager, "web/shared", new File(WEB_ROOT, "shared"), manifest);
                // Extract i18n catalogs (one JSON per supported locale).
                // The web/i18n directory is created by the NLLB translation pipeline
                // — at minimum web/i18n/en.json must exist for the runtime to load.
                extractAssetDir(assetManager, "web/i18n", new File(WEB_ROOT, "i18n"), manifest);
                // Extract server-side i18n catalogs (Messages.java lookup source).
                // Kept distinct from web/i18n so the HTTP /i18n/ route doesn't accidentally
                // expose internal error keys, and the two catalogs can diverge if needed.
                extractAssetDir(assetManager, "server-i18n", new File(WEB_ROOT, "server-i18n"), manifest);

                // Extract overlay icons for telemetry overlay
                extractAssetDir(assetManager, "overlay", new File(com.overdrive.app.util.ScratchRoot.path("overlay")), manifest);
            
            }

            // Validate external crypto tables on every boot, even on a web cache hit.
            // Extract BYD cloud crypto tables — re-extract whenever the cache
            // is missing or fails magic/size validation, so a stale or
            // truncated /data/local/tmp file from a prior build can't poison
            // every reader with "Bad magic: expected BGTB".
            try {
                File bydTablesFile = new File(com.overdrive.app.byd.cloud.crypto.BangcleTablesFile.CACHE_PATH);
                if (!com.overdrive.app.byd.cloud.crypto.BangcleTablesFile.isValid(bydTablesFile)) {
                    if (com.overdrive.app.byd.cloud.crypto.BangcleTablesFile.extractFromAssets(assetManager, bydTablesFile)) {
                        CameraDaemon.log("Extracted BYD Bangcle tables to " + bydTablesFile.getAbsolutePath() + " (" + bydTablesFile.length() + " bytes)");
                    } else {
                        CameraDaemon.log("WARN: failed to extract BYD Bangcle tables; cache=" + com.overdrive.app.byd.cloud.crypto.BangcleTablesFile.describeCache());
                    }
                }
            } catch (Exception e) {
                CameraDaemon.log("Could not extract BYD Bangcle tables: " + e.getMessage());
            }

            // Same for the China (CN) WBSK tables — only relevant when a CN
            // account is configured, but pre-extracting is harmless and primes
            // the cache so the first CN login doesn't pay the extract cost.
            try {
                File wbskTablesFile = new File(com.overdrive.app.byd.cloud.crypto.WbskTablesFile.CACHE_PATH);
                if (!com.overdrive.app.byd.cloud.crypto.WbskTablesFile.isValid(wbskTablesFile)) {
                    if (com.overdrive.app.byd.cloud.crypto.WbskTablesFile.extractFromAssets(assetManager, wbskTablesFile)) {
                        CameraDaemon.log("Extracted BYD WBSK tables to " + wbskTablesFile.getAbsolutePath() + " (" + wbskTablesFile.length() + " bytes)");
                    } else {
                        CameraDaemon.log("WARN: failed to extract BYD WBSK tables; cache=" + com.overdrive.app.byd.cloud.crypto.WbskTablesFile.describeCache());
                    }
                }
            } catch (Exception e) {
                CameraDaemon.log("Could not extract BYD WBSK tables: " + e.getMessage());
            }
            
            // Publish the stamp only after all web catalogs and overlay icons
            // were extracted successfully. A crash before rename will cause
            // the next daemon start to retry the full extraction.
            if (!cacheHit && expectedStamp != null) {
                writeWebAssetStamp(webRoot, expectedStamp, manifest);
            }
            if (!cacheHit) {
                // Catalogs looked up before this point (boot recovery) came from the previous
                // build's copy; drop them so this build's server-i18n keys resolve from now on.
                Messages.invalidate();
                CameraDaemon.log("Web assets extracted to " + WEB_ROOT);
            }
        } catch (Exception e) {
            CameraDaemon.log("Failed to extract web assets: " + e.getMessage());
        }
    }

    /** Hash APK metadata, not APK contents (hashing the APK defeats this optimization). */
    private static String apkAssetStamp(String apkPath) {
        if (apkPath == null || apkPath.isEmpty()) return null;
        try {
            File apk = new File(apkPath);
            if (!apk.isFile() || apk.length() <= 0L || apk.lastModified() <= 0L) return null;
            String identity = "v1\n" + apk.getCanonicalPath() + "\n"
                    + apk.length() + "\n" + apk.lastModified();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(b & 0x0f, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            CameraDaemon.log("Could not identify APK assets; extracting normally: " + e.getMessage());
            return null;
        }
    }

    private static boolean webAssetCacheValid(File webRoot, String expectedStamp) {
        // Representative files from every extraction root, including the overlay
        // outside WEB_ROOT, detect missing trees even when a stale stamp remains.
        if (!new File(webRoot, "local/index.html").isFile()
                || !new File(webRoot, "shared/app-shell.js").isFile()
                || !new File(webRoot, "i18n/en.json").isFile()
                || !new File(webRoot, "server-i18n/en.json").isFile()
                || !new File(com.overdrive.app.util.ScratchRoot.path("overlay"),
                        "seat-belt.png").isFile()) {
            return false;
        }
        File marker = new File(webRoot, WEB_ASSET_STAMP);
        if (!marker.isFile()) return false;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(marker), java.nio.charset.StandardCharsets.UTF_8))) {
            if (!expectedStamp.equals(in.readLine())) return false;
            // Every extracted file must still exist at its recorded size.
            int entries = 0;
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isEmpty()) continue;
                int tab = line.indexOf('\t');
                if (tab <= 0) return false;
                File f = new File(line.substring(tab + 1));
                if (!f.isFile() || f.length() != Long.parseLong(line.substring(0, tab))) return false;
                entries++;
            }
            return entries > 0;
        } catch (java.io.IOException | NumberFormatException ignored) {
            return false;
        }
    }

    /** Stamp line, then one "size<TAB>absolute path" line per extracted file. */
    private static void writeWebAssetStamp(File webRoot, String stamp, CharSequence manifest)
            throws java.io.IOException {
        File marker = new File(webRoot, WEB_ASSET_STAMP);
        File pending = new File(webRoot, WEB_ASSET_STAMP + ".tmp");
        try (FileOutputStream out = new FileOutputStream(pending)) {
            out.write((stamp + "\n" + manifest).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!pending.renameTo(marker)) {
            throw new java.io.IOException("Cannot finalize web asset stamp: " + marker);
        }
    }

    private static void deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        file.delete();
    }
    
    private static void extractAssetDir(AssetManager assetManager, String assetPath, File destDir,
                                        StringBuilder manifest) throws Exception {
        if (!destDir.exists()) {
            destDir.mkdirs();
        }
        
        String[] files = assetManager.list(assetPath);
        if (files == null || files.length == 0) {
            CameraDaemon.log("No files found in assets/" + assetPath);
            return;
        }
        
        for (String fileName : files) {
            String assetFilePath = assetPath + "/" + fileName;
            File destFile = new File(destDir, fileName);
            
            String[] subFiles = assetManager.list(assetFilePath);
            if (subFiles != null && subFiles.length > 0) {
                extractAssetDir(assetManager, assetFilePath, destFile, manifest);
            } else {
                try (InputStream in = assetManager.open(assetFilePath);
                     FileOutputStream out = new FileOutputStream(destFile)) {
                    byte[] buffer = new byte[4096];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                    // Durable before the stamp is published: car power can drop at any time.
                    out.getFD().sync();
                }
                manifest.append(destFile.length()).append('\t')
                        .append(destFile.getAbsolutePath()).append('\n');
                CameraDaemon.log("Extracted: " + assetFilePath + " -> " + destFile.getAbsolutePath());
            }
        }
    }

    public void start() {
        CameraDaemon.log("HTTP server starting on port " + port);
        
        // Initialize auth system
        AuthManager.initialize();
        CameraDaemon.log("Auth system initialized");
        // Listening before the persisted gates below are applied, a hidden Service Mode visit also stops a sound an
        // earlier daemon run left playing.
        try {
            com.overdrive.app.byd.AudioPlaybackController.installServiceVisitStop();
        } catch (Throwable error) {
            CameraDaemon.log("Service Mode sound stop not installed: " + error.getMessage());
        }
        // Apply persisted pause gates before the first HTTP request can dispatch actions.
        try {
            ServiceModeManager.start();
        } catch (Throwable error) {
            CameraDaemon.log("Service Mode startup failed: " + error.getMessage());
        }
        // The owner's phone during a visit, once its gates are in: the visit's car alerts and Telegram /service.
        try {
            ServiceVisitAlerts.install();
            ServiceModeTelegram.register();
        } catch (Throwable error) {
            CameraDaemon.log("Service Mode phone controls failed: " + error.getMessage());
        }
        HeadUnitClock.setting(); // start the 12/24-hour read before the first page asks

        while (running && CameraDaemon.isRunning()) {
            try {
                if (serverSocket != null && !serverSocket.isClosed()) {
                    try { serverSocket.close(); } catch (Exception e) {}
                }
                
                // Listen backlog 128 (was 10). Every response is Connection:
                // close, so a recordings page fetching its thumbnails as a
                // parallel burst through a tunnel agent (HTTP/2 from the
                // browser demultiplexed into N loopback connections) easily
                // exceeds 10 pending connects and the kernel drops the SYNs.
                // The kernel caps this at somaxconn.
                ServerSocket boundSocket = new ServerSocket();
                // SO_REUSEADDR must be configured before bind(); setting it on
                // an already-bound ServerSocket does not affect this listener.
                boundSocket.setReuseAddress(true);
                boundSocket.bind(new java.net.InetSocketAddress(
                        InetAddress.getByName("0.0.0.0"), port), LISTEN_BACKLOG);
                // Publish the newly-bound listener under the same lock used by
                // stop(). If shutdown won while bind() was in progress, close
                // this local socket instead of publishing it after stop() has
                // already checked the field.
                synchronized (clientLock) {
                    if (!running) {
                        try { boundSocket.close(); } catch (Exception ignored) {}
                        break;
                    }
                    serverSocket = boundSocket;
                }
                bindFailures = 0;
                CameraDaemon.log("HTTP server listening on 0.0.0.0:" + port);

                while (running && CameraDaemon.isRunning() && !boundSocket.isClosed()) {
                    try {
                        Socket client = boundSocket.accept();
                        if (refusesPeer(client.getInetAddress())) {
                            try { client.close(); } catch (Exception ignored) {}
                            logRefusedPeer(client.getInetAddress());
                            continue;
                        }
                        // (Removed per-accept "HTTP client:" log — it fired for
                        // EVERY request including the blind-spot overlay's 250ms
                        // /api/stream/turn poll, flooding the daemon log. The
                        // per-request line below already records real requests and
                        // now skips the high-frequency polling endpoints.)
                        WorkTrace.Handoff queued = WorkTrace.submit();
                        boolean accepted = false;
                        synchronized (clientLock) {
                            if (running) {
                                clientSockets.add(client);
                                try {
                                    threadPool.execute(() -> {
                                        try {
                                            if (queued != null) WorkTrace.enter(queued);
                                            handleClient(client);
                                        } finally {
                                            if (queued != null) WorkTrace.leave(queued);
                                            synchronized (clientLock) {
                                                clientSockets.remove(client);
                                            }
                                        }
                                    });
                                    accepted = true;
                                } catch (RejectedExecutionException rejected) {
                                    WorkTrace.rejected(queued);
                                    clientSockets.remove(client);
                                }
                            }
                        }
                        if (!accepted) {
                            try { client.close(); } catch (Exception ignored) {}
                            if (running) {
                                // At most one line per 10 s: a wedged pool under 4 Hz polls would flood the log.
                                long nowNs = System.nanoTime();
                                if (lastCapacityWarnNs == 0L || nowNs - lastCapacityWarnNs >= 10_000_000_000L) {
                                    CameraDaemon.log("WARN: HTTP client capacity reached; rejected connection"
                                            + (suppressedCapacityWarns > 0 ? " (+" + suppressedCapacityWarns + " more)" : ""));
                                    lastCapacityWarnNs = nowNs;
                                    suppressedCapacityWarns = 0;
                                } else {
                                    suppressedCapacityWarns++;
                                }
                            }
                        }
                    } catch (java.net.SocketException e) {
                        if (running) {
                            CameraDaemon.log("WARN: HTTP socket error: " + e.getMessage());
                        }
                        break;
                    }
                }
                
                if (running) {
                    CameraDaemon.log("HTTP server restarting...");
                    Thread.sleep(2000);
                }
                
            } catch (java.net.BindException e) {
                CameraDaemon.log("ERROR: HTTP port " + port + " in use, retrying...");
                // A second failure is not TIME_WAIT — name the holder once per episode.
                if (++bindFailures == 2) {
                    CameraDaemon.log("ERROR: HTTP port " + port + " held by "
                            + PortOwner.describe(port));
                }
                try { Thread.sleep(5000); } catch (InterruptedException ie) {}
            } catch (Exception e) {
                CameraDaemon.log("ERROR: HTTP server error: " + e.getMessage());
                if (running) {
                    try { Thread.sleep(3000); } catch (InterruptedException ie) {}
                }
            }
        }
        
        CameraDaemon.log("HTTP server stopped");
    }

    /**
     * Largest body read for a caller before its route's check has admitted it. Login bodies,
     * relays and settings saves are far smaller; uploads (backups, audio, widgets) carry a session.
     */
    static final int PRE_AUTH_BODY_BYTES = 64 * 1024;
    /** Bodies over PRE_AUTH_BODY_BYTES on public routes, where no credential is checked, in flight at once. */
    static final long UNVERIFIED_BODY_BUDGET_BYTES = 8L * 1024 * 1024;
    private static final java.util.concurrent.atomic.AtomicLong unverifiedBodyBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile long lastBusyLogNs = 0L;

    static boolean isWebSocketUpgrade(String wsPathOnly, String websocketKey, String upgradeHeader) {
        return (wsPathOnly.equals("/ws")
                || wsPathOnly.equals("/ws/communicate")
                || wsPathOnly.equals("/ws/cabin-audio")
                || wsPathOnly.equals(GenAiVoiceWebSocket.PATH)
                || wsPathOnly.equals(GenAiChatWebSocket.PATH)
                || wsPathOnly.equals(RemoteDevViewWebSocketStream.PATH))
                && websocketKey != null
                && "websocket".equalsIgnoreCase(upgradeHeader);
    }

    /**
     * Promote a ?token= query param into a synthetic Authorization header so
     * AuthMiddleware's existing Bearer-token path handles it (WebSocket upgrades only).
     */
    static String webSocketAuthHeader(String authHeader, String path) throws Exception {
        String wsAuthHeader = authHeader;
        if (wsAuthHeader == null && path.contains("?")) {
            String query = path.substring(path.indexOf("?") + 1);
            for (String param : query.split("&")) {
                int eq = param.indexOf('=');
                if (eq > 0 && "token".equals(param.substring(0, eq))) {
                    wsAuthHeader = "Bearer " + java.net.URLDecoder.decode(
                        param.substring(eq + 1), "UTF-8");
                    break;
                }
            }
        }
        return wsAuthHeader;
    }

    /**
     * Asked before a body is read past PRE_AUTH_BODY_BYTES. The caller's credential is checked
     * the way its route checks it, and a caller the route would refuse gets the route's own
     * refusal with the rest of the body unread. Where a route checks with checkJwtOnly this
     * asks checkAuth, which admits everyone checkJwtOnly admits (plus the public, signed-token
     * and loopback tiers), so no caller a route admits is refused here; a caller admitted here
     * that its route then refuses is refused after the read, as before. Public routes keep
     * reading, within UNVERIFIED_BODY_BUDGET_BYTES for all of them together.
     */
    static final class LargeBodyAdmission implements HttpRequestHead.LargeBodyGate {
        private final String requestLine;
        private final String cookieHeader;
        private final String authHeader;
        private final String websocketKey;
        private final String upgradeHeader;
        private final Socket client;
        private final boolean hasTunnelHeaders;
        private final String originHeader;
        private final String hostHeader;
        private final OutputStream out;
        private final java.util.function.IntSupplier peerUid;
        private int verdict; // 0 not asked yet, else ADMITTED, PUBLIC or REFUSED
        private long reserved;

        private static final int ADMITTED = 1;
        private static final int PUBLIC = 2;
        private static final int REFUSED = 3;

        LargeBodyAdmission(String requestLine, String cookieHeader, String authHeader,
                           String websocketKey, String upgradeHeader, Socket client,
                           boolean hasTunnelHeaders, String originHeader, String hostHeader,
                           OutputStream out, java.util.function.IntSupplier peerUid) {
            this.requestLine = requestLine;
            this.cookieHeader = cookieHeader;
            this.authHeader = authHeader;
            this.websocketKey = websocketKey;
            this.upgradeHeader = upgradeHeader;
            this.client = client;
            this.hasTunnelHeaders = hasTunnelHeaders;
            this.originHeader = originHeader;
            this.hostHeader = hostHeader;
            this.out = out;
            this.peerUid = peerUid;
        }

        @Override
        public boolean mayRead(long bodyBytes) throws java.io.IOException {
            if (verdict == 0) verdict = decide();
            if (verdict == ADMITTED) return true;
            if (verdict == REFUSED) return false;
            long more = bodyBytes - reserved;
            if (more <= 0) return true;
            if (unverifiedBodyBytes.addAndGet(more) > UNVERIFIED_BODY_BUDGET_BYTES) {
                unverifiedBodyBytes.addAndGet(-more);
                verdict = REFUSED;
                long now = System.nanoTime();
                if (lastBusyLogNs == 0L || now - lastBusyLogNs >= 10_000_000_000L) {
                    lastBusyLogNs = now;
                    CameraDaemon.log("WARN: HTTP refused a large body on a public route: "
                            + "unverified bodies in flight are at their limit");
                }
                try {
                    HttpResponse.sendError(out, 503, "Server busy");
                } catch (Exception e) {
                    throw new java.io.IOException(e);
                }
                return false;
            }
            reserved += more;
            return true;
        }

        void release() {
            if (reserved > 0) unverifiedBodyBytes.addAndGet(-reserved);
            reserved = 0;
        }

        private int decide() {
            String[] parts = requestLine.split(" ");
            try {
                if (parts.length < 2) {
                    HttpResponse.sendError(out, 400, "Bad Request");
                    return REFUSED;
                }
                String method = parts[0];
                String path = parts[1];
                String pathOnly = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;
                // An agent's /mcp is served before any body is admitted (serveMcp): its body is at most 64 KB,
                // and no session tier speaks for an agent.
                if (McpHttpHandler.PATH.equals(pathOnly)) {
                    HttpResponse.sendError(out, 413, "Payload too large");
                    return REFUSED;
                }
                if (isWebSocketUpgrade(pathOnly, websocketKey, upgradeHeader)) {
                    String wsAuthHeader;
                    try {
                        wsAuthHeader = webSocketAuthHeader(authHeader, path);
                    } catch (Exception undecodable) {
                        return ADMITTED; // fails as before, after the read
                    }
                    return checkAuth(pathOnly, wsAuthHeader) ? ADMITTED : REFUSED;
                }
                // Reached with no credential: auth endpoints, the login page, CORS preflight, public assets.
                if (path.startsWith("/auth/") || pathOnly.equals("/login") || pathOnly.equals("/login.html")
                        || method.equals("OPTIONS") || AuthMiddleware.isPublicPath(path)) {
                    return PUBLIC;
                }
                return AuthMiddleware.isShortcutAuthorized(method, pathOnly, authHeader)
                        || checkAuth(path, authHeader) ? ADMITTED : REFUSED;
            } catch (Exception unexpected) {
                return ADMITTED; // the route's own check runs after the read and fails as before
            }
        }

        private boolean checkAuth(String path, String auth) throws Exception {
            return AuthMiddleware.checkAuth(path, cookieHeader, auth, out,
                    client.getRemoteSocketAddress(), hasTunnelHeaders,
                    originHeader, client.getLocalPort(), hostHeader, peerUid);
        }
    }

    /**
     * Android binds 0.0.0.0 as the dual-stack [::], which also accepts IPv6 on every interface,
     * a cellular or Wi-Fi global address included. The callers are IPv4 LAN clients and loopback
     * (the app, the in-car UI and every tunnel connect to 127.0.0.1), so an IPv6 peer other than
     * ::1 is refused before anything is read. IPv4 peers arrive as Inet4Address.
     */
    static boolean refusesPeer(InetAddress peer) {
        return peer instanceof java.net.Inet6Address && !peer.isLoopbackAddress();
    }

    private void logRefusedPeer(InetAddress peer) {
        long nowNs = System.nanoTime();
        if (lastRefusedPeerLogNs == 0L || nowNs - lastRefusedPeerLogNs >= 60_000_000_000L) {
            CameraDaemon.log("WARN: HTTP refused an IPv6 connection from " + peer.getHostAddress()
                    + (suppressedRefusedPeers > 0 ? " (+" + suppressedRefusedPeers + " more)" : ""));
            lastRefusedPeerLogNs = nowNs;
            suppressedRefusedPeers = 0;
        } else {
            suppressedRefusedPeers++;
        }
    }

    public void stop() {
        // Serialize the stop transition with accept-and-submit. Once running is
        // false no newly accepted socket can escape the cleanup snapshot below.
        synchronized (clientLock) {
            running = false;
            // Close the listener as part of the stop transition so accept()
            // wakes immediately. The bind/publish path uses this same lock.
            try {
                ServerSocket listener = serverSocket;
                if (listener != null) listener.close();
            } catch (Exception ignored) {}
        }
        // Give upgraded WebSocket handlers their existing close path before
        // force-closing the remaining HTTP sockets.
        RemoteCommunicationWebSocket.stopActive("Communication server stopped");
        CabinAudioWebSocket.stopActive("Communication server stopped");
        GenAiVoiceWebSocket.stopActive("GenAI server stopped");
        CloudVoiceWebSocket.stopActive("GenAI server stopped");
        synchronized (clientLock) {
            for (Socket client : clientSockets) {
                try { client.close(); } catch (Exception ignored) {}
            }
            clientSockets.clear();
        }
        threadPool.shutdownNow();
    }

    static String redactQueryToken(String requestLine) {
        if (requestLine == null) return null;
        String out = requestLine;
        if (out.indexOf("token=") >= 0) {
            out = out.replaceAll("([?&]token=)[^& ]*", "$1<redacted>");
        }
        // Signed thumb/parking-asset tokens ride as ?t=<jws>. They are HMACs over the
        // device secret, so logging one hands over crackable key material. Length-bounded
        // so an ordinary short `t=` param (a cache-buster, a timestamp) is left readable.
        if (out.indexOf("t=") >= 0) {
            out = out.replaceAll("([?&]t=)[A-Za-z0-9._~-]{20,}", "$1<redacted>");
        }
        // The Trip Briefing context on /ws/genai carries the destination.
        if (out.indexOf("brief=") >= 0) {
            out = out.replaceAll("([?&]brief=)[^& ]*", "$1<redacted>");
        }
        // The one-time listen ticket on /ws/cabin-audio.
        if (out.indexOf("ticket=") >= 0) {
            out = out.replaceAll("([?&]ticket=)[^& ]*", "$1<redacted>");
        }
        // An agent token belongs in the Authorization header only; one put in a URL anyway is not logged.
        if (out.indexOf("odm_") >= 0) {
            out = out.replaceAll("odm_[A-Za-z0-9_-]{16,}", "odm_<redacted>");
        }
        return out;
    }

    static int maxBodyBytesForRequestLine(String requestLine) {
        final int defaultMax = 16 * 1024 * 1024;
        if (requestLine == null) return defaultMax;

        final boolean isAudioUpload = requestLine.startsWith("POST /api/audio/library")
                && !requestLine.startsWith("POST /api/audio/library/");
        if (isAudioUpload) return 72 * 1024 * 1024;

        // A WireGuard config is at most 16 KB; leave room for the JSON wrapper.
        if (requestLine.startsWith("POST /api/wireguard/")) return 64 * 1024;

        // A widget file is at most 16 KB too; matched on the target after the method, any method.
        final int target = requestLine.indexOf(' ') + 1;
        if (target > 0 && (requestLine.startsWith("/api/widgets/custom", target)
                || requestLine.startsWith("/api/community/widgets/", target))) return 64 * 1024;

        final boolean isBackupImport =
                requestLine.startsWith("POST /api/backup/import ")
                || requestLine.startsWith("POST /api/backup/import?")
                || requestLine.startsWith("POST /api/backup/import/preview ");
        return isBackupImport ? (32 * 1024 * 1024) : defaultMax;
    }

    /**
     * Parse the source address from a PROXY protocol v1 line.
     *
     * Tailscale Serve's TCP forwarder prepends this line before the HTTP
     * request. The caller must additionally verify that the socket peer is
     * loopback before trusting it; a LAN client is not allowed to self-assert
     * proxy metadata.
     */
    static String proxyProtocolV1Source(String line) {
        // The v1 wire format is capped at 107 characters, excluding CRLF.
        if (line == null || line.length() > 107 || !line.startsWith("PROXY ")) {
            return null;
        }

        String[] parts = line.split(" ", -1);
        if (parts.length != 6) return null;

        boolean ipv4;
        if ("TCP4".equals(parts[1])) {
            ipv4 = true;
        } else if ("TCP6".equals(parts[1])) {
            ipv4 = false;
        } else {
            // Deliberately reject UNKNOWN: it cannot establish a trustworthy
            // remote identity and must never regain the loopback auth bypass.
            return null;
        }

        if (!isValidProxyAddress(parts[2], ipv4)
                || !isValidProxyAddress(parts[3], ipv4)
                || !isValidProxyPort(parts[4])
                || !isValidProxyPort(parts[5])) {
            return null;
        }
        return parts[2];
    }

    private static boolean isValidProxyAddress(String value, boolean ipv4) {
        if (value == null || value.isEmpty()) return false;
        if (ipv4) {
            if (!value.matches("[0-9.]+")) return false;
        } else if (!value.matches("[0-9A-Fa-f:.]+")) {
            return false;
        }
        try {
            byte[] raw = InetAddress.getByName(value).getAddress();
            return raw.length == (ipv4 ? 4 : 16);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isValidProxyPort(String value) {
        try {
            int port = Integer.parseInt(value);
            return port > 0 && port <= 65535;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Prefer the transport-authenticated PROXY source over an HTTP header that
     * the remote client can supply itself. Non-PROXY reverse proxies retain the
     * existing X-Forwarded-For behavior.
     */
    static String forwardedForValue(boolean hasProxyProtocol,
                                    String proxySourceAddress,
                                    String forwardedHeader) {
        return hasProxyProtocol ? proxySourceAddress : forwardedHeader;
    }

    private void handleClient(Socket client) {
        Object trace = DebugTrace.httpStart();
        Throwable traceError = null;
        OutputStream out = null;
        MarkerHeaderOutputStream marked = null;
        GrowingBufferedOutputStream responseBuffer = null;
        LargeBodyAdmission largeBody = null;
        int routinePoll = RoutinePollLog.NONE;
        String routineLine = null;
        // Only a routed HTTP request gets an error reply; idle or upgraded sockets do not.
        boolean routed = false;
        // Who owns the peer socket, read once, and only when the no-JWT tier or the step-up gate asks.
        PeerUid.Memo peerUid = new PeerUid.Memo(client);
        try {
            client.setSoTimeout(15000);
            try { client.setTcpNoDelay(true); } catch (Exception ignored) {}
            // Read network-controlled request lines/headers as bounded bytes,
            // without letting BufferedReader.readLine() allocate indefinitely.
            // Reuse this same stream for the body: no header-byte read-ahead is lost.
            BufferedInputStream input = new BufferedInputStream(
                    client.getInputStream(), REQUEST_INPUT_BUFFER_BYTES);
            HttpRequestHead head = new HttpRequestHead(input);
            responseBuffer = new GrowingBufferedOutputStream(client.getOutputStream());
            out = marked = new MarkerHeaderOutputStream(responseBuffer);

            String requestLine = head.readRequestLine();
            if (requestLine == null) {
                client.close();
                return;
            }

            // Tailscale runs in userspace-networking mode, so a raw tailnet
            // connection otherwise arrives from 127.0.0.1 and is
            // indistinguishable from an in-device caller. The dashboard is
            // therefore published through `tailscale serve --tcp` with PROXY
            // protocol v1. Consume its trusted preamble before parsing HTTP
            // and mark the request as tunnel-originated so AuthMiddleware
            // disables only the loopback fallback; direct localhost callers
            // continue to work without a JWT.
            boolean hasProxyProtocol = false;
            String proxySourceAddress = null;
            if (requestLine.startsWith("PROXY")) {
                proxySourceAddress = proxyProtocolV1Source(requestLine);
                if (!client.getInetAddress().isLoopbackAddress()
                        || proxySourceAddress == null) {
                    HttpResponse.sendError(out, 400, "Invalid proxy protocol");
                    client.close();
                    return;
                }
                hasProxyProtocol = true;
                requestLine = head.readRequestLine();
                if (requestLine == null) {
                    client.close();
                    return;
                }
            }
            
            // Skip logging high-frequency polling endpoints to keep the daemon log
            // readable: the blind-spot overlay polls /api/stream/turn every 250ms
            // (safety turn-indicator read) and /api/bs/status during warm, the blind-spot
            // preview streams /api/bs/live while a slider is dragged, and the
            // UI polls /status — at ~4-8 req/s these drown out everything else.
            // The glass widgets poll /api/widgets/live (1 Hz while driving),
            // /api/widgets/foreground (home-screen check) and, for MQTT-fed custom widgets,
            // /api/widgets/mqtt (every 5 s). The voice assistant polls its media
            // state as /api/vehicle/media?poll=… (1 Hz while armed); its pause/resume calls use
            // the plain path and still log. The proximity signal relay and the automations list
            // are 0.5-1 Hz background polls; a refused non-local relay call logs below. The Trip Briefing card
            // reads /api/briefing/gear at 4 Hz while it is up, and companion apps poll /api/vehicle/steering
            // for guide lines. The Custom Layouts cluster's heartbeat and
            // config polls log the first of a run, a count a minute and every non-200 (RoutinePollLog).
            // All other requests still log.
            routinePoll = RoutinePollLog.kind(requestLine);
            if (routinePoll != RoutinePollLog.NONE) {
                routineLine = redactQueryToken(requestLine);
                if (RoutinePollLog.onRequest(routinePoll, System.nanoTime() / 1_000_000L)) {
                    CameraDaemon.log("HTTP: " + routineLine);
                }
            } else if (!(requestLine.contains("/api/stream/turn")
                    || requestLine.contains("/api/stream/combined-availability")
                    || requestLine.contains("/api/bs/status")
                    || requestLine.contains("/api/bs/live")
                    || requestLine.startsWith("GET /status")
                    || requestLine.startsWith("GET /api/widgets/live")
                    || requestLine.startsWith("GET /api/widgets/foreground")
                    || requestLine.startsWith("GET /api/widgets/mqtt?")
                    || requestLine.startsWith("POST /api/vehicle/media?poll=")
                    || requestLine.startsWith("GET /api/briefing/gear")
                    || requestLine.startsWith("GET /api/vehicle/steering")
                    || requestLine.contains("/api/remote-access/relay")
                    || requestLine.contains("/api/automations/list"))) {
                CameraDaemon.log("HTTP: " + redactQueryToken(requestLine));
            }

            // Parse headers
            String line;
            HttpRequestHead.Framing framing = new HttpRequestHead.Framing();
            String websocketKey = null;
            String upgradeHeader = null;
            String websocketProtocolHeader = null;
            String rangeHeader = null;
            // Conditional GET — if the client (Chrome WebView's HTTP cache)
            // sends If-None-Match matching our ETag, we return 304 instead of
            // re-streaming the whole file. Used for cached event recordings.
            String ifNoneMatchHeader = null;
            String cookieHeader = null;
            String authHeader = null;
            String userAgentHeader = null;
            // Reverse-proxy fingerprints — used by AuthMiddleware to disable
            // the loopback safety net when a tunnel relayed the request.
            // Tailscale Serve, zrok and ngrok inject X-Forwarded-*;
            // Cloudflared injects Cf-*.
            boolean hasTunnelHeaders = hasProxyProtocol;
            String forwardedFor = proxySourceAddress;
            String hostHeader = null;
            String originHeader = null;
            // Zrok's HTTP backend rewrites Host: to the backend URL (localhost:8080)
            // before forwarding, and stashes the original public hostname in
            // X-Forwarded-Host. Captured here so isPwaOrigin can match it.
            String forwardedHostHeader = null;
            String secFetchSiteHeader = null;
            String stepUpHeader = null;
            String statusViewHeader = null;
            // /mcp only: the agent's negotiated protocol, and whether Cloudflare relayed it (activity log only).
            String mcpProtocolVersion = null;
            boolean cloudflareRelayed = false;

            while (!(line = head.readHeaderLine()).isEmpty()) {
                framing.accept(line);
                if (trace != null && line.regionMatches(true, 0, "X-OD-Trace:", 0, 11)) {
                    DebugTrace.httpLink(trace, line);
                }
                String lower = line.toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("sec-websocket-key:")) {
                    websocketKey = line.substring(18).trim();
                } else if (lower.startsWith("upgrade:")) {
                    upgradeHeader = line.substring(8).trim();
                } else if (lower.startsWith("sec-websocket-protocol:")) {
                    websocketProtocolHeader = line.substring(23).trim();
                } else if (lower.startsWith("range:")) {
                    rangeHeader = line.substring(6).trim();
                } else if (lower.startsWith("if-none-match:")) {
                    ifNoneMatchHeader = line.substring(14).trim();
                } else if (lower.startsWith("cookie:")) {
                    cookieHeader = line.substring(7).trim();
                } else if (lower.startsWith("authorization:")) {
                    authHeader = line.substring(14).trim();
                } else if (lower.startsWith("user-agent:")) {
                    userAgentHeader = line.substring(11).trim();
                } else if (lower.startsWith("accept-language:")) {
                    // First-touch locale hint. Only used if the user has never
                    // explicitly chosen via the picker (LocaleManager file empty).
                    String al = line.substring(16).trim();
                    if (!al.isEmpty()) {
                        try { LocaleManager.fromAcceptLanguage(al); } catch (Exception ignored) {}
                        // Note: we don't auto-persist Accept-Language; the picker
                        // is the only thing that writes the state file. JS-side
                        // navigator.language detection feeds the picker.
                    }
                } else if (lower.startsWith("host:")) {
                    hostHeader = line.substring(5).trim();
                } else if (lower.startsWith("origin:")) {
                    // Multiple Origin fields are not a browser origin. Keep an
                    // opaque value so neither auth fallback nor GenAI accepts it.
                    originHeader = originHeader == null ? line.substring(7).trim() : "null";
                } else if (lower.startsWith("sec-fetch-site:")) {
                    secFetchSiteHeader = line.substring(15).trim();
                } else if (lower.startsWith("x-od-stepup:")) {
                    stepUpHeader = line.substring(12).trim();
                } else if (lower.startsWith("x-od-status-view:")) {
                    statusViewHeader = line.substring("x-od-status-view:".length()).trim();
                } else if (lower.startsWith("mcp-protocol-version:")) {
                    mcpProtocolVersion = line.substring("mcp-protocol-version:".length()).trim();
                } else if (lower.startsWith("x-forwarded-for:")) {
                    hasTunnelHeaders = true;
                    forwardedFor = forwardedForValue(
                            hasProxyProtocol,
                            proxySourceAddress,
                            line.substring(16).trim());
                } else if (lower.startsWith("x-forwarded-host:")) {
                    hasTunnelHeaders = true;
                    // Header value can be a comma list ("a.example, b.example")
                    // when chained through multiple proxies. The leftmost entry
                    // is the original client-facing host.
                    String v = line.substring(17).trim();
                    int comma = v.indexOf(',');
                    forwardedHostHeader = (comma > 0 ? v.substring(0, comma) : v).trim();
                } else if (lower.startsWith("x-forwarded-proto:")
                        || lower.startsWith("x-real-ip:")
                        || lower.startsWith("forwarded:")
                        || lower.startsWith("cf-connecting-ip:")
                        || lower.startsWith("cf-ray:")
                        || lower.startsWith("cf-visitor:")
                        || lower.startsWith("tailscale-user-login:")
                        || lower.startsWith("tailscale-user-name:")
                        || lower.startsWith("tailscale-user-profile-pic:")
                        || lower.startsWith("tailscale-headers-info:")) {
                    hasTunnelHeaders = true;
                    if (lower.startsWith("cf-ray:") || lower.startsWith("cf-connecting-ip:")) {
                        cloudflareRelayed = true;
                    }
                }
            }

            // An agent's MCP endpoint: its own bearer token and checks (McpHttpHandler), never the session tiers below.
            if (McpHttpHandler.isMcpRequestLine(requestLine)) {
                serveMcp(client, input, out, requestLine, framing, authHeader, originHeader, hostHeader,
                        forwardedHostHeader, mcpProtocolVersion, hasProxyProtocol, cloudflareRelayed, peerUid);
                return;
            }

            int contentLength = framing.contentLength();
            // Validate the requested allocation before consuming any body bytes.
            // The decoder reads at most Content-Length raw bytes and handles
            // multi-byte UTF-8 across chunk boundaries without re-encoding each
            // character chunk to guess how many wire bytes were consumed.
            final int maxBodyBytes = maxBodyBytesForRequestLine(requestLine);
            if (contentLength > maxBodyBytes) {
                HttpResponse.sendError(out, 413, "Payload too large");
                return;
            }
            // The body is read before routing; past 64 KB only for a caller its route admits.
            if (contentLength > PRE_AUTH_BODY_BYTES || framing.isChunked()) {
                largeBody = new LargeBodyAdmission(requestLine, cookieHeader, authHeader, websocketKey,
                        upgradeHeader, client, hasTunnelHeaders, originHeader, hostHeader, out, peerUid);
            }
            if (contentLength > PRE_AUTH_BODY_BYTES && !largeBody.mayRead(contentLength)) {
                client.close();
                return;
            }
            String body;
            try {
                body = framing.isChunked()
                        ? HttpRequestHead.readChunkedUtf8Body(
                                input, maxBodyBytes, PRE_AUTH_BODY_BYTES, largeBody)
                        : HttpRequestHead.readUtf8Body(input, contentLength);
            } catch (HttpRequestHead.BodyRefused refused) {
                client.close();
                return;
            }
            routed = true;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                HttpResponse.sendError(out, 400, "Bad Request");
                client.close();
                return;
            }

            String method = parts[0];
            String path = parts[1];
            if (trace != null) DebugTrace.httpRoute(trace, method, path);
            
            // Extend timeout for slow BYD cloud API calls (login + verify can take 10-15s)
            if (path.startsWith("/api/bydcloud") || path.startsWith("/api/vehicle/lock") || 
                path.startsWith("/api/vehicle/unlock") || path.startsWith("/api/vehicle/flash")) {
                client.setSoTimeout(60000);
            }

            boolean socketLoopback = client.getInetAddress() != null
                    && client.getInetAddress().isLoopbackAddress();
            String publicHost = DaemonsApiHandler.bareHost(
                    forwardedHostHeader != null ? forwardedHostHeader : hostHeader);
            String rawQuery = path.indexOf('?') >= 0 ? path.substring(path.indexOf('?') + 1) : null;

            // WebSocket upgrades (check auth first). /ws is the H.264 stream;
            // /ws/communicate is the inbound PCM push-to-talk stream. Query
            // tokens are supported because browser WebSocket clients cannot set
            // arbitrary Authorization headers.
            String wsPathOnly = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;
            if (isWebSocketUpgrade(wsPathOnly, websocketKey, upgradeHeader)) {
                routed = false;
                if (GenAiRequestSecurity.isGenAiPath(wsPathOnly)
                        && !GenAiRequestSecurity.isAllowedOrigin(
                                originHeader, hostHeader, forwardedHostHeader)) {
                    HttpResponse.sendError(out, 403, "Forbidden origin");
                    client.close();
                    return;
                }
                String wsAuthHeader = webSocketAuthHeader(authHeader, path);
                boolean wsAuthenticated = wsPathOnly.equals(RemoteDevViewWebSocketStream.PATH)
                        || GenAiRequestSecurity.isGenAiPath(wsPathOnly)
                    ? AuthMiddleware.checkJwtOnly(
                        wsPathOnly, cookieHeader, wsAuthHeader, out)
                    : AuthMiddleware.checkAuth(wsPathOnly, cookieHeader, wsAuthHeader, out,
                        client.getRemoteSocketAddress(), hasTunnelHeaders,
                        originHeader, client.getLocalPort(), hostHeader, peerUid);
                if (!wsAuthenticated) {
                    client.close();
                    return;
                }
                // The session runs on this thread, so StepUpGate sees the WebSocket's caller.
                CALLER.set(new CallerContext(hasTunnelHeaders, cookieHeader, wsAuthHeader, socketLoopback,
                        publicHost, stepUpHeader, method, wsPathOnly, rawQuery, hasProxyProtocol,
                        client.getInetAddress(), body, peerUid));
                if (wsPathOnly.equals(RemoteDevViewWebSocketStream.PATH)) {
                    String devViewSession = RemoteDevViewWebSocketStream
                        .sessionFromProtocols(websocketProtocolHeader);
                    if (devViewSession == null
                            || !RemoteDevViewApiHandler.validateStreamSession(devViewSession)) {
                        HttpResponse.sendError(out, 403,
                            "Developer-view session is invalid or expired");
                        client.close();
                        return;
                    }
                    RemoteDevViewWebSocketStream.handle(client, websocketKey, devViewSession);
                } else if (wsPathOnly.equals("/ws/communicate")) {
                    // Keep HTTP read-ahead across audio/AI WebSocket upgrades.
                    RemoteCommunicationWebSocket.handle(client, websocketKey, input);
                } else if (wsPathOnly.equals("/ws/cabin-audio")) {
                    if (!CabinAudioWebSocket.admits(GenAiApiHandler.queryParam(path, "ticket"))) {
                        HttpResponse.sendError(out, 403, "Listening needs a new ticket");
                        client.close();
                        return;
                    }
                    CabinAudioWebSocket.handle(client, websocketKey, input);
                } else if (wsPathOnly.equals(GenAiVoiceWebSocket.PATH)) {
                    // Voice commands run on another thread, so the exemption is captured here.
                    boolean voiceExempt;
                    try {
                        voiceExempt = StepUpGate.captureExemption();
                    } catch (Throwable t) {
                        voiceExempt = false;
                    }
                    String voiceMic = GenAiApiHandler.queryParam(path, "mic");
                    String voiceBrief = GenAiApiHandler.queryParam(path, "brief");
                    boolean cloudVoiceReady;
                    try {
                        cloudVoiceReady = com.overdrive.app.genai.GenAiConfig
                                .fromUnifiedConfig().isCloudVoiceConfigured();
                    } catch (Throwable t) {
                        cloudVoiceReady = false;
                    }
                    if (CloudVoiceWebSocket.handles(cloudVoiceReady, voiceMic, voiceBrief)) {
                        CloudVoiceWebSocket.handle(
                                client, websocketKey,
                                GenAiApiHandler.queryParam(path, "lang"),
                                voiceExempt, input);
                    } else {
                        GenAiVoiceWebSocket.handle(
                                client, websocketKey,
                                GenAiApiHandler.queryParam(path, "lang"),
                                voiceMic,
                                voiceBrief,
                                voiceExempt, input);
                    }
                } else if (wsPathOnly.equals(GenAiChatWebSocket.PATH)) {
                    GenAiChatWebSocket.handle(client, websocketKey, input);
                } else {
                    handleWebSocketUpgrade(
                            client,
                            websocketKey,
                            "broadway".equalsIgnoreCase(
                                    GenAiApiHandler.queryParam(path, "decoder")),
                            hasTunnelHeaders);
                }
                return;
            }

            // Route auth endpoints (all public). /auth/token is rate-limited against TWO
            // identities, both of which must pass: the per-client bucket (unchanged from the
            // original) and a coarse shared ceiling on the peer IP (the one addition, which
            // bounds a caller that rotates X-Forwarded-For to mint a fresh client bucket per
            // request). See AuthApiHandler's class doc for the full contract.
            if (path.startsWith("/auth/")) {
                // Per-client identity: UNCHANGED from the original — leftmost X-Forwarded-For
                // when present, else the full socket address (which includes the ephemeral
                // port). Keep the port: every response is Connection: close, so it makes a
                // non-forwarded identity per-connection and such callers stay unthrottled.
                // Using the bare IP turned 127.0.0.1 into one shared budget for the on-screen
                // login, adb, and any remote client behind a header-less forward.
                String clientIdentity;
                if (forwardedFor != null && !forwardedFor.isEmpty()) {
                    int comma = forwardedFor.indexOf(',');
                    clientIdentity =
                            (comma > 0 ? forwardedFor.substring(0, comma) : forwardedFor).trim();
                } else {
                    clientIdentity = String.valueOf(client.getRemoteSocketAddress());
                }
                // Port-less peer IP for the shared ceiling, which is the one new constraint:
                // it bounds a caller that rotates X-Forwarded-For to escape the bucket above.
                String socketIp = client.getInetAddress() == null
                        ? "unknown" : client.getInetAddress().getHostAddress();
                AuthApiHandler.handle(method, path, body, out, clientIdentity, socketIp,
                        AuthMiddleware.sessionToken(cookieHeader, authHeader), userAgentHeader);
                client.close();
                return;
            }
            
            // Serve login page (public) - strip query string for matching
            String pathOnly = path.contains("?") ? path.substring(0, path.indexOf("?")) : path;
            if (pathOnly.equals("/login") || pathOnly.equals("/login.html")) {
                if (!serveStaticFile(out, "local/login.html")) {
                    HttpResponse.sendError(out, 404, "login.html not found");
                }
                client.close();
                return;
            }
            
            boolean destructiveStorageFormatRequest = pathOnly.equals("/api/storage/external/format");
            boolean storageFormatApi = destructiveStorageFormatRequest
                    || pathOnly.equals("/api/storage/external/format/target")
                    || pathOnly.equals("/api/storage/external/format/status");
            // Native bridge POSTs have no Origin. Foreign Origins are refused.
            if (destructiveStorageFormatRequest && !method.equals("OPTIONS")
                    && !GenAiRequestSecurity.isAllowedOrigin(
                            originHeader, hostHeader, forwardedHostHeader)) {
                CameraDaemon.log("SD format: rejected foreign Origin");
                HttpResponse.sendJsonNoCors(out, 403,
                        "{\"success\":false,\"error\":\"Forbidden origin\"}");
                client.close();
                return;
            }
            boolean manualWifiRequest = WifiClientApiHandler.isManualPath(pathOnly);
            if (manualWifiRequest && (method.equals("OPTIONS")
                    || !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader))) {
                HttpResponse.sendJsonNoCors(out, 403,
                        "{\"success\":false,\"error\":\"Forbidden origin\"}");
                client.close();
                return;
            }
            boolean genAiRequest = GenAiRequestSecurity.isGenAiPath(pathOnly);
            if (genAiRequest && !GenAiRequestSecurity.isAllowedOrigin(
                    originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }

            // Handle CORS preflight (OPTIONS) requests for cross-origin webapp access.
            // Browsers send OPTIONS before POST/PUT/DELETE with Content-Type: application/json.
            // The in-app WebView is same-origin so it skips this, but the external webapp needs it.
            // Must be handled BEFORE auth check — preflight requests don't carry cookies/tokens.
            if (method.equals("OPTIONS")) {
                if (storageFormatApi) {
                    HttpResponse.sendJsonNoCors(out, 403,
                            "{\"success\":false,\"error\":\"Cross-origin formatting is not allowed\"}");
                    client.close();
                    return;
                }
                if (genAiRequest) {
                    HttpResponse.sendCorsPreflightResponse(out, originHeader);
                } else {
                    HttpResponse.sendCorsPreflightResponse(out);
                }
                client.close();
                return;
            }
            
            // Check authentication for all other paths
            boolean remoteDevRequest = pathOnly.equals("/remote-dev-view")
                    || pathOnly.equals("/remote-dev-view.html")
                    || pathOnly.startsWith("/api/dev-view/");
            // The config holds a private key, so loopback callers get no free pass here.
            boolean wireGuardRequest = pathOnly.equals("/wireguard")
                    || pathOnly.equals("/wireguard.html")
                    || pathOnly.equals("/api/wireguard")
                    || pathOnly.startsWith("/api/wireguard/");
            // This UI and its mutating API require a JWT even on loopback.
            boolean serviceModeRequest = pathOnly.equals("/service-mode")
                    || pathOnly.equals("/service-mode.html")
                    || pathOnly.startsWith("/api/service-mode/");
            boolean remoteAccessRequest = pathOnly.equals("/remote-access")
                    || pathOnly.equals("/remote-access.html")
                    || pathOnly.startsWith("/api/remote-access/");
            // Home/Work and saved places: a session is required, loopback callers included.
            boolean briefingRequest = pathOnly.equals("/api/briefing") || pathOnly.startsWith("/api/briefing/");
            // The app taking the device secret, or asking for a new one: a session, from this head unit only.
            boolean secretRequest = pathOnly.equals("/api/auth/handoff") || pathOnly.equals("/api/auth/regenerate");
            // Signed-in browsers: a real session, and changes only from this site's own pages.
            boolean sessionsRequest = pathOnly.equals("/api/auth/sessions") || pathOnly.startsWith("/api/auth/sessions/")
                    // #1483: managing Shortcut tokens needs a real browser session too.
                    || pathOnly.equals("/api/auth/shortcut-tokens")
                    || pathOnly.startsWith("/api/auth/shortcut-tokens/")
                    // Agent (Muse) access: switches, tokens and the activity log. /mcp itself never gets here.
                    || pathOnly.equals("/api/mcp") || pathOnly.startsWith("/api/mcp/");
            if (sessionsRequest && !method.equals("GET") && !method.equals("OPTIONS")
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            // Range calibration steers every range figure: a session, and changes only from this site's own pages.
            boolean rangeCalibrationWrite = pathOnly.equals("/api/trips/range/calibration")
                    && !method.equals("GET") && !method.equals("OPTIONS");
            if (rangeCalibrationWrite
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            // The raw ADAS CAN capture writes up to its size cap to the scratch root and, in debug builds, adds
            // receive-table entries: a session, loopback callers included, and changes only from this site's own pages.
            boolean adasCaptureWrite = pathOnly.equals(AdasDebugApiHandler.CAN_CAPTURE_PATH)
                    && !method.equals("GET") && !method.equals("OPTIONS");
            if (adasCaptureWrite
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            // A feature's phone control (FeatureControls): a session, loopback callers included, and changes only
            // from this site's own pages.
            boolean featureRequest = FeatureControls.matches(pathOnly);
            if (featureRequest && !method.equals("GET") && !method.equals("OPTIONS")
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            // Service Mode disables apps: changes only from this site's own pages.
            if (pathOnly.startsWith("/api/service-mode/")
                    && !method.equals("GET") && !method.equals("OPTIONS")
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            if ((pathOnly.equals("/api/remote-access/ble-probe") && method.equals("POST")
                    || pathOnly.equals("/api/remote-access/beacon") && (method.equals("POST") || method.equals("DELETE")))
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            if (pathOnly.equals("/api/remote-access/relay")
                    && (!client.getInetAddress().isLoopbackAddress() || hasTunnelHeaders)) {
                CameraDaemon.log("HTTP: refused non-local " + redactQueryToken(requestLine));
                HttpResponse.sendError(out, 403, "Signal relay is local only");
                client.close();
                return;
            }
            boolean dashboardBuilderRequest = com.overdrive.app.customlayouts.daemon.DashboardApi.matches(pathOnly);
            if (dashboardBuilderRequest && !method.equals("GET") && !method.equals("OPTIONS")
                    && !GenAiRequestSecurity.isAllowedOrigin(originHeader, hostHeader, forwardedHostHeader)) {
                HttpResponse.sendError(out, 403, "Forbidden origin");
                client.close();
                return;
            }
            // The projection stream and controls are private to the head unit.
            if (pathOnly.startsWith("/api/custom-layouts/") && !dashboardBuilderRequest
                    && (!client.getInetAddress().isLoopbackAddress() || hasTunnelHeaders)) {
                CameraDaemon.log("HTTP: refused non-local " + redactQueryToken(requestLine));
                HttpResponse.sendError(out, 403, "Custom Layouts is local only");
                client.close();
                return;
            }
            // Saving, deleting and sharing widget files need a session. Which widgets show also follows
            // the glassWidgets settings, like the built-ins: the car's own arrange mode writes those over loopback.
            boolean widgetWriteRequest = !method.equals("GET")
                    && (isCustomWidgetsPath(pathOnly) || isCommunityWidgetsPath(pathOnly));
            // Factory DVR footage always requires an authenticated web session, even on loopback.
            boolean factoryDvrRequest = pathOnly.equals("/factory-dvr")
                    || pathOnly.equals("/factory-dvr.html")
                    || pathOnly.equals("/api/factory-dvr")
                    || pathOnly.startsWith("/api/factory-dvr/");
            // #1483: an iPhone Shortcut token authorizes only the exact climate routes.
            boolean shortcutAuthorized = AuthMiddleware.isShortcutAuthorized(method, pathOnly, authHeader);
            boolean authenticated = shortcutAuthorized || (remoteDevRequest || genAiRequest || wireGuardRequest
                    || remoteAccessRequest
                    || widgetWriteRequest || dashboardBuilderRequest || briefingRequest || secretRequest || sessionsRequest
                    || factoryDvrRequest || rangeCalibrationWrite || serviceModeRequest || storageFormatApi
                    || adasCaptureWrite || featureRequest
                ? AuthMiddleware.checkJwtOnly(path, cookieHeader, authHeader, out)
                : AuthMiddleware.checkAuth(path, cookieHeader, authHeader, out,
                    client.getRemoteSocketAddress(), hasTunnelHeaders,
                    originHeader, client.getLocalPort(), hostHeader, peerUid));
            if (!authenticated) {
                client.close();
                return;
            }
            if (isNavigableWrite(method, path, authHeader)) {
                HttpResponse.sendJson(out, 405, new JSONObject().put("success", false)
                        .put("error", Messages.get("errors.post_required")).toString());
                client.close();
                return;
            }

            // Record who this is for canGrantShellAccess(). Set for every network
            // request so a socket caller can never inherit the in-process default.
            CALLER.set(new CallerContext(hasTunnelHeaders, cookieHeader, authHeader, socketLoopback,
                    publicHost, stepUpHeader, method, pathOnly, rawQuery, hasProxyProtocol,
                    client.getInetAddress(), body, peerUid));
            TimelineApiHandler.bindRequest(client, secFetchSiteHeader);

            // Negotiate a smaller, uncached response only after normal /status authentication.
            if (isOverlayStatusRequest(method, path, statusViewHeader, socketLoopback, hasTunnelHeaders)) {
                sendOverlayStatus(out);
            } else if (routeToHandlers(method, path, body, rangeHeader, ifNoneMatchHeader, out)) {
                // Handled by a modular handler
            }
            // Static pages
            else if (path.equals("/") || path.equals("/index.html")) {
                if (!serveStaticFile(out, "local/index.html")) {
                    HttpResponse.sendError(out, 404, "index.html not found");
                }
            } else if (path.equals("/assistant.html") || path.equals("/assistant")) {
                if (!serveStaticFile(out, "local/assistant.html")) {
                    HttpResponse.sendError(out, 404, "assistant.html not found");
                }
            } else if (path.equals("/live-view.html") || path.equals("/live-view")) {
                if (!serveStaticFile(out, "local/live-view.html")) {
                    HttpResponse.sendError(out, 404, "live-view.html not found");
                }
            } else if (path.equals("/communicate.html") || path.equals("/communicate")) {
                if (!serveStaticFile(out, "local/communicate.html")) {
                    HttpResponse.sendError(out, 404, "communicate.html not found");
                }
            } else if (path.startsWith("/manifest.json")) {
                if (!serveManifest(out)) {
                    HttpResponse.sendError(out, 404, "manifest.json not found");
                }
            } else if (path.startsWith("/sw.js")) {
                if (!serveStaticFile(out, "local/sw.js")) {
                    HttpResponse.sendError(out, 404, "sw.js not found");
                }
            } else if (path.equals("/recording.html") || path.equals("/recording")) {
                if (!serveStaticFile(out, "local/recording.html")) {
                    HttpResponse.sendError(out, 404, "recording.html not found");
                }
            } else if (path.equals("/factory-dvr.html") || path.equals("/factory-dvr")) {
                if (!serveStaticFile(out, "local/factory-dvr.html")) {
                    HttpResponse.sendError(out, 404, "factory-dvr.html not found");
                }
            } else if (path.equals("/storage.html") || path.equals("/storage")) {
                if (!serveStaticFile(out, "local/storage.html")) {
                    HttpResponse.sendError(out, 404, "storage.html not found");
                }
            } else if (path.equals("/parking.html") || path.equals("/parking")) {
                if (!serveStaticFile(out, "local/parking.html")) {
                    HttpResponse.sendError(out, 404, "parking.html not found");
                }
            } else if (path.equals("/surveillance.html") || path.equals("/surveillance")) {
                if (!serveStaticFile(out, "local/surveillance.html")) {
                    HttpResponse.sendError(out, 404, "surveillance.html not found");
                }
            } else if (path.equals("/events.html") || path.equals("/events") || 
                       path.startsWith("/events.html?") || path.startsWith("/events?")) {
                if (!serveStaticFile(out, "local/events.html")) {
                    HttpResponse.sendError(out, 404, "events.html not found");
                }
            } else if (path.equals("/performance.html") || path.equals("/performance")) {
                if (!serveStaticFile(out, "local/performance.html")) {
                    HttpResponse.sendError(out, 404, "performance.html not found");
                }
            } else if (path.equals("/module-faults.html") || path.equals("/module-faults")) {
                if (!serveStaticFile(out, "local/module-faults.html")) {
                    HttpResponse.sendError(out, 404, "module-faults.html not found");
                }
            } else if (path.equals("/service-mode.html") || path.equals("/service-mode")) {
                if (!serveStaticFile(out, "local/service-mode.html")) {
                    HttpResponse.sendError(out, 404, "service-mode.html not found");
                }
            } else if (path.equals("/remote-dev-view.html") || path.equals("/remote-dev-view")) {
                if (!serveStaticFile(out, "local/remote-dev-view.html")) {
                    HttpResponse.sendError(out, 404, "remote-dev-view.html not found");
                }
            } else if (path.equals("/abrp.html") || path.equals("/abrp")) {
                if (!serveStaticFile(out, "local/abrp.html")) {
                    HttpResponse.sendError(out, 404, "abrp.html not found");
                }
            } else if (path.equals("/mqtt.html") || path.equals("/mqtt")) {
                if (!serveStaticFile(out, "local/mqtt.html")) {
                    HttpResponse.sendError(out, 404, "mqtt.html not found");
                }
            } else if (path.equals("/wireguard.html") || path.equals("/wireguard")) {
                if (!serveStaticFile(out, "local/wireguard.html")) {
                    HttpResponse.sendError(out, 404, "wireguard.html not found");
                }
            } else if (pathOnly.equals("/trips.html") || pathOnly.equals("/trips")) {
                if (!serveStaticFile(out, "local/trips.html")) {
                    HttpResponse.sendError(out, 404, "trips.html not found");
                }
            } else if (pathOnly.equals("/charging.html") || pathOnly.equals("/charging")) {
                if (!serveStaticFile(out, "local/charging.html")) {
                    HttpResponse.sendError(out, 404, "charging.html not found");
                }
            } else if (path.equals("/automations.html") || path.equals("/automations")) {
                if (!serveStaticFile(out, "local/automations.html")) {
                    HttpResponse.sendError(out, 404, "automations.html not found");
                }
            } else if (path.equals("/vehicle-control.html") || path.equals("/vehicle-control")) {
                if (!serveStaticFile(out, "local/vehicle-control.html")) {
                    HttpResponse.sendError(out, 404, "vehicle-control.html not found");
                }
            } else if (path.equals("/remote-access.html") || path.equals("/remote-access")) {
                if (!serveStaticFile(out, "local/remote-access.html")) {
                    HttpResponse.sendError(out, 404, "remote-access.html not found");
                }
            } else if (path.equals("/telegram.html") || path.equals("/telegram")) {
                if (!serveStaticFile(out, "local/telegram.html")) {
                    HttpResponse.sendError(out, 404, "telegram.html not found");
                }
            } else if (path.equals("/safekeep.html") || path.equals("/safekeep")) {
                if (!serveStaticFile(out, "local/safekeep.html")) {
                    HttpResponse.sendError(out, 404, "safekeep.html not found");
                }
            } else if (path.equals("/byd-cloud.html") || path.equals("/byd-cloud")) {
                if (!serveStaticFile(out, "local/byd-cloud.html")) {
                    HttpResponse.sendError(out, 404, "byd-cloud.html not found");
                }
            } else if (path.equals("/road-sense.html") || path.equals("/road-sense")) {
                if (!serveStaticFile(out, "local/road-sense.html")) {
                    HttpResponse.sendError(out, 404, "road-sense.html not found");
                }
            } else if (path.equals("/widgets.html") || path.equals("/widgets")) {
                if (!serveStaticFile(out, "local/widgets.html")) {
                    HttpResponse.sendError(out, 404, "widgets.html not found");
                }
            } else if (pathOnly.equals("/dashboard-builder.html") || pathOnly.equals("/dashboard-builder")) {
                if (!serveStaticFile(out, "local/dashboard-builder.html")) {
                    HttpResponse.sendError(out, 404, "dashboard-builder.html not found");
                }
            } else if (pathOnly.equals("/widget-builder.html") || pathOnly.equals("/widget-builder")) {
                if (!serveStaticFile(out, "local/widget-builder.html")) {
                    HttpResponse.sendError(out, 404, "widget-builder.html not found");
                }
            } else if (path.equals("/network.html") || path.equals("/network")) {
                if (!serveStaticFile(out, "local/network.html")) {
                    HttpResponse.sendError(out, 404, "network.html not found");
                }
            } else if (path.equals("/notifications.html") || path.equals("/notifications")) {
                if (!serveStaticFile(out, "local/notifications.html")) {
                    HttpResponse.sendError(out, 404, "notifications.html not found");
                }
            } else if (path.equals("/seat-positions.html") || path.equals("/seat-positions")) {
                if (!serveStaticFile(out, "local/seat-positions.html")) {
                    HttpResponse.sendError(out, 404, "seat-positions.html not found");
                }
            } else if (pathOnly.equals("/maintenance.html") || pathOnly.equals("/maintenance")) {
                if (!serveStaticFile(out, "local/maintenance.html")) {
                    HttpResponse.sendError(out, 404, "maintenance.html not found");
                }
            } else if (path.equals("/key-mapping.html") || path.equals("/key-mapping")) {
                if (!serveStaticFile(out, "local/key-mapping.html")) {
                    HttpResponse.sendError(out, 404, "key-mapping.html not found");
                }
            } else if (path.equals("/daemons.html") || path.equals("/daemons")) {
                if (!serveStaticFile(out, "local/daemons.html")) {
                    HttpResponse.sendError(out, 404, "daemons.html not found");
                }
            } else if (path.equals("/sessions.html") || path.equals("/sessions")) {
                if (!serveStaticFile(out, "local/sessions.html")) {
                    HttpResponse.sendError(out, 404, "sessions.html not found");
                }
            } else if (path.equals("/muse.html") || path.equals("/muse")) {
                if (!serveStaticFile(out, "local/muse.html")) {
                    HttpResponse.sendError(out, 404, "muse.html not found");
                }
            } else if (path.equals("/about.html") || path.equals("/about")) {
                if (!serveStaticFile(out, "local/about.html")) {
                    HttpResponse.sendError(out, 404, "about.html not found");
                }
            } else if (path.equals("/credits.json")) {
                if (!serveStaticFile(out, "local/credits.json")) {
                    HttpResponse.sendError(out, 404, "credits.json not found");
                }
            } else if (path.equals("/api/i18n/lang")) {
                // GET → current locale; POST {"lang":"zh-CN"} → persist + echo
                if (method.equals("GET")) {
                    JSONObject resp = new JSONObject();
                    resp.put("lang", LocaleManager.get());
                    JSONObject supported = new JSONObject();
                    for (String s : LocaleManager.SUPPORTED) supported.put(s, true);
                    resp.put("supported", supported);
                    HttpResponse.sendJson(out, resp.toString());
                } else if (method.equals("POST")) {
                    String want;
                    try {
                        want = new JSONObject(body).optString("lang", "");
                    } catch (Exception e) { want = ""; }
                    String resolved = LocaleManager.set(want);
                    HttpResponse.sendJson(out, "{\"lang\":\"" + resolved + "\"}");
                } else {
                    HttpResponse.sendError(out, 405, "Method Not Allowed");
                }
            } else if (path.startsWith("/i18n/")) {
                // Catalog JSON: /i18n/en.json, /i18n/zh-CN.json, …
                // 404s on unsupported tags so the runtime falls back to en.
                String tag = path.substring(6);
                int dot = tag.lastIndexOf('.');
                String base = dot > 0 ? tag.substring(0, dot) : tag;
                if (!LocaleManager.isSupported(base)) {
                    HttpResponse.sendError(out, 404, "Unknown locale");
                } else if (!serveStaticFile(out, "i18n/" + tag, ifNoneMatchHeader)) {
                    HttpResponse.sendError(out, 404, "Catalog missing: " + tag);
                }
            } else if (path.startsWith("/shared/") || path.startsWith("/local/")) {
                // Strip ?query and #fragment so cache-busting versions like
                // ?v=12 resolve to the same file on disk.
                String filePath = path.substring(1);
                int q = filePath.indexOf('?');
                if (q >= 0) filePath = filePath.substring(0, q);
                int h = filePath.indexOf('#');
                if (h >= 0) filePath = filePath.substring(0, h);
                // web/local/shared was a second packaged copy of web/shared; old links still resolve.
                if (filePath.startsWith("local/shared/")) filePath = filePath.substring("local/".length());
                String glassFont = GLASS_FONTS.get(filePath);
                if (glassFont != null) {
                    if (!method.equals("GET") && !method.equals("HEAD")) {
                        HttpResponse.sendError(out, 405, "Method Not Allowed");
                    } else if (!serveGlassFont(out, glassFont, method.equals("HEAD"), ifNoneMatchHeader)) {
                        HttpResponse.sendError(out, 404, "Not Found: " + path);
                    }
                } else if (!serveStaticFile(out, filePath, ifNoneMatchHeader)) {
                    HttpResponse.sendError(out, 404, "Not Found: " + path);
                }
            } else if (path.startsWith("/h264/")) {
                // Deprecated HTTP streaming
                JSONObject response = new JSONObject();
                response.put("error", "HTTP streaming deprecated. Use WebSocket on port 8887");
                response.put("wsUrl", "ws://" + client.getLocalAddress().getHostAddress() + ":8887");
                HttpResponse.sendJson(out, response.toString());
            } else if (path.startsWith("/view/")) {
                // Legacy view page - redirect
                HttpResponse.sendHtml(out, "<html><head><meta http-equiv='refresh' content='0;url=/'></head></html>");
            } else {
                HttpResponse.sendError(out, 404, Messages.get("errors.page_not_found"));
            }
        } catch (HttpRequestHead.HeadException e) {
            traceError = e;
            // Fail before authentication/routing: do not echo attacker-supplied
            // header values or request targets in this response.
            CameraDaemon.log("HTTP: rejected request head " + e.status + " " + e.getMessage());
            if (out != null) {
                try { HttpResponse.sendError(out, e.status, e.getMessage()); }
                catch (Exception ignored) { /* peer may have disconnected */ }
            }
        } catch (Exception e) {
            if (responseBuffer != null && responseBuffer.isPeerDisconnect(e)) {
                DebugTrace.httpDisconnected(trace);
                DaemonLogger.log("CameraDaemon", "HTTP: peer disconnected during response: " + e.getMessage(),
                        DaemonLogger.Level.DEBUG);
                return;
            }
            traceError = e;
            CameraDaemon.log("HTTP error: " + e.getMessage());
            if (routed && marked != null && marked.status() < 0) {
                try {
                    HttpResponse.sendJsonError(out, Messages.get("errors.internal_server_error"));
                } catch (Exception ignored) { /* peer may have disconnected */ }
            }
        } finally {
            if (largeBody != null) largeBody.release();
            if (routinePoll != RoutinePollLog.NONE) {
                try { RoutinePollLog.onResponse(routinePoll, routineLine, marked != null ? marked.status() : -1); }
                catch (Throwable ignored) {}
            }
            CALLER.remove();
            // Guarded so a gate failure can never skip the socket close below.
            try { StepUpGate.clearThread(); } catch (Throwable ignored) {}
            TimelineApiHandler.bindRequest(null, null);
            try { client.close(); } catch (Exception e) {}
            if (trace != null) DebugTrace.httpEnd(trace,
                    marked != null ? marked.status() : -1, traceError,
                    ((ThreadPoolExecutor) threadPool).getQueue().size());
        }
    }

    /**
     * Path prefixes an automation {@code ApiAction} is permitted to reach through the auth-free
     * {@link #automationApiRequest} bypass. Exact exceptions are handled in
     * {@link #isAutomationAllowed}. This is a hard security boundary: automationApiRequest skips
     * {@link AuthMiddleware} entirely, so this policy — NOT the curated catalog in Actions.java —
     * keeps an ApiAction away from sensitive surfaces like /api/debug/*, /api/backup/,
     * /api/update/, /api/telegram/, /api/oem-dashcam/, /api/logs and /api/keymap.
     */
    private static final String[] AUTOMATION_ALLOWED_PREFIXES = {
        "/api/vehicle/",       // vehicle controls: setting, window, climate, seat
        "/api/recording/mode", // recording mode
        "/api/apps/launch",    // open-app action: launch a user-selected app (NOT /api/apps/list)
        "/api/camview/",       // camera-view show/hide (native lane, shares blind-spot pipeline)
        // Saved seat/mirror position recall. EXACT path, not the /api/positions/ prefix: the
        // sibling endpoints create, overwrite and delete stored positions, which an ApiAction
        // has no business reaching. startsWith() on the query-stripped path matches
        // /api/positions/apply?id=.. and nothing else under /api/positions/.
        "/api/positions/apply",
        "/api/bs/",            // blind-spot: enable/disable/hide/view/geometry/target/tweak
                               // (same native camera lane as /api/camview/ above — the card's
                               // own on/off + view knobs, no new capability class)
    };
    private static final ThreadLocal<Integer> AUTOMATION_REQUEST_DEPTH =
            ThreadLocal.withInitial(() -> 0);

    static boolean isAutomationRequest() {
        return AUTOMATION_REQUEST_DEPTH.get() > 0;
    }

    /**
     * Per-request caller facts for the endpoints that can ESCALATE a privilege — the two
     * shell gates (keymap {@code allowAdvanced}, automation {@code allowShell}) and the two
     * bulk-write paths that could set them indirectly ({@code /api/settings/unified} and
     * backup import). Holds the raw
     * headers rather than a verdict so the JWT check costs an HMAC only when one of
     * those handlers actually asks — every other request keeps its single auth pass.
     */
    private static final class CallerContext {
        final boolean tunnelRelayed;
        final String cookieHeader;
        final String authHeader;
        final boolean loopback;
        final String publicHost;
        final String stepUpHeader;
        final String method;
        final String path;
        final String query;
        final boolean viaProxyProtocol;
        final InetAddress remoteAddress;
        final String body;
        final java.util.function.IntSupplier peerUid;
        /** An agent's /mcp request (serveMcp): remote whatever the socket, no session, can't answer the lock. */
        boolean agent;
        private CallerFacts facts;

        CallerContext(boolean tunnelRelayed, String cookieHeader, String authHeader, boolean loopback,
                      String publicHost, String stepUpHeader, String method, String path, String query,
                      boolean viaProxyProtocol, InetAddress remoteAddress, String body,
                      java.util.function.IntSupplier peerUid) {
            this.tunnelRelayed = tunnelRelayed;
            this.cookieHeader = cookieHeader;
            this.authHeader = authHeader;
            this.loopback = loopback;
            this.publicHost = publicHost;
            this.stepUpHeader = stepUpHeader;
            this.method = method;
            this.path = path;
            this.query = query;
            this.viaProxyProtocol = viaProxyProtocol;
            this.remoteAddress = remoteAddress;
            this.body = body;
            this.peerUid = peerUid;
        }

        CallerFacts facts() {
            if (facts == null) {
                facts = new CallerFacts(loopback, tunnelRelayed, publicHost,
                        AuthMiddleware.sessionToken(cookieHeader, authHeader), stepUpHeader, method, path,
                        viaProxyProtocol, remoteAddress, query, bodyHash(body), peerUid);
            }
            return facts;
        }
    }

    /** Base64url SHA-256 of the UTF-8 body; "" when there is none. */
    static String bodyHash(String body) {
        if (body == null || body.isEmpty()) return "";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            return "";
        }
    }

    /** The current HTTP request's caller, for the step-up gate. */
    public static final class CallerFacts {
        public final boolean loopback, tunnelRelayed;
        /** X-Forwarded-Host else Host, lower-case, no port; may be null. */
        public final String publicHost;
        /** The session token as sent (not validated); may be null. */
        public final String sessionToken;
        /** Raw X-OD-StepUp value; may be null. */
        public final String stepUpHeader;
        /** Request method and path without query. */
        public final String method, path;
        /** PROXY v1 preamble: Tailscale TCP or wgproxy, a plain-http tunnel. */
        public final boolean viaProxyProtocol;
        /** Socket peer; may be null. */
        public final InetAddress remoteAddress;
        /** Raw query string (may hold ?token=, never log it); null when absent. */
        public final String query;
        /** Base64url SHA-256 of the UTF-8 body; "" when there is none. */
        public final String bodyHash;
        private final java.util.function.IntSupplier peerUid;

        CallerFacts(boolean loopback, boolean tunnelRelayed, String publicHost, String sessionToken,
                    String stepUpHeader, String method, String path, boolean viaProxyProtocol,
                    InetAddress remoteAddress, String query, String bodyHash,
                    java.util.function.IntSupplier peerUid) {
            this.loopback = loopback;
            this.tunnelRelayed = tunnelRelayed;
            this.publicHost = publicHost;
            this.sessionToken = sessionToken;
            this.stepUpHeader = stepUpHeader;
            this.method = method;
            this.path = path;
            this.viaProxyProtocol = viaProxyProtocol;
            this.remoteAddress = remoteAddress;
            this.query = query;
            this.bodyHash = bodyHash;
            this.peerUid = peerUid;
        }

        /** The UID owning the peer socket, looked up on first use; {@link PeerUid#UNKNOWN} when unread. */
        public int peerUid() {
            return peerUid != null ? peerUid.getAsInt() : PeerUid.UNKNOWN;
        }
    }

    /** Null outside an HTTP request thread. */
    public static CallerFacts callerFacts() {
        CallerContext c = CALLER.get();
        return c == null ? null : c.facts();
    }

    /** A caller on this head unit (not relayed through a tunnel) holding a valid session: the app itself. */
    static boolean isLocalSessionCaller() {
        CallerContext c = CALLER.get();
        return c != null && c.loopback && !c.tunnelRelayed && AuthMiddleware.hasValidJwt(c.cookieHeader, c.authHeader);
    }

    /** The caller holds a valid session (any network, tunnels included). */
    public static boolean callerHasSession() {
        CallerContext c = CALLER.get();
        return c != null && AuthMiddleware.hasValidJwt(c.cookieHeader, c.authHeader);
    }

    // Cleared in handleClient's finally so a pooled thread cannot leak one request's
    // caller identity into the next, same reason Messages.withLocale clears its own.
    private static final ThreadLocal<CallerContext> CALLER = new ThreadLocal<>();

    /**
     * Whether this caller may turn a shell-execution gate ON.
     *
     * <p>An HTTP caller must hold a valid JWT AND not
     * be tunnel-relayed: {@link AuthMiddleware}'s loopback safety net is enough to USE the
     * API but deliberately not enough to arm arbitrary shell, since every local app shares
     * that address. Turning a gate off is never routed through here.
     */
    static boolean canGrantShellAccess() {
        CallerContext c = CALLER.get();
        // FAIL CLOSED on an unset context. Nothing in-process consults this today (the
        // gated handlers are reachable only via routeToHandlers, whose callers are
        // handleClient — which always sets the context — and automationApiRequest, which
        // must NOT be able to arm shell). Defaulting to "trusted" would make the control
        // depend on an unenforced invariant: adding /api/backup/ or /api/automations to
        // AUTOMATION_ALLOWED_PREFIXES would then silently grant remote shell with no
        // change visible at the gate itself.
        if (c == null) return false;
        if (c.tunnelRelayed) return false;
        return AuthMiddleware.hasValidJwt(c.cookieHeader, c.authHeader);
    }

    /**
     * A GET or HEAD without a bearer token on a route that changes state whatever the method.
     * Such writes need POST or the token; in-process automations never get here.
     */
    static boolean isNavigableWrite(String method, String path, String authHeader) {
        if (!"GET".equals(method) && !"HEAD".equals(method)) return false;
        if (authHeader != null && authHeader.startsWith("Bearer ")) return false;
        int q = path.indexOf('?');
        String pathOnly = q >= 0 ? path.substring(0, q) : path;
        // Read with the light handler's own parser, so a repeated api= can't pass as the recorder.
        if (LightDebugApiHandler.isRecordOnly(path)) return false;
        return pathOnly.equals("/api/surveillance/enable")
                || pathOnly.equals("/api/surveillance/disable")
                || (pathOnly.startsWith("/api/positions/") && !pathOnly.equals("/api/positions/current"))
                || pathOnly.equals("/api/stopall")
                || pathOnly.startsWith("/api/stop/")
                || pathOnly.startsWith("/api/start/")
                || pathOnly.startsWith("/api/view/")
                || pathOnly.equals("/api/debug/light/fire")
                || pathOnly.equals("/api/debug/light/fire-all")
                || pathOnly.equals("/api/debug/light/cabin")
                || pathOnly.equals("/api/debug/car-property/set")
                || pathOnly.equals("/api/debug/autoservice/remote-control")
                || pathOnly.equals("/api/debug/autoservice/sdk-remote-control")
                || pathOnly.equals("/api/debug/seat/write");
    }

    /** Whether an automation-originated request path is inside the allowlist above. */
    private static boolean isAutomationAllowed(String path) {
        if (path == null) return false;
        int q = path.indexOf('?');
        String clean = q >= 0 ? path.substring(0, q) : path;
        // Destructive system action: exact route only. The handler independently requires
        // Park and a persisted reboot-loop guard before it starts the reboot command.
        if (clean.equals("/api/system/ivi-reboot")) return true;
        // Exact route only: the rest of /api/audio/ (uploads, playback, mic probes) stays off this surface.
        if (clean.equals("/api/audio/engine-sound")) return true;
        // Exact route only: re-presents OverDrive's own active cluster cast (#1687), never starts one.
        if (clean.equals("/api/cluster/reclaim")) return true;
        if (clean.startsWith("/api/surveillance/")) {
            return clean.equals("/api/surveillance/enable")
                    || clean.equals("/api/surveillance/disable")
                    || clean.equals("/api/surveillance/config");
        }
        for (String prefix : AUTOMATION_ALLOWED_PREFIXES) {
            if (clean.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * Used for automations to have an API action without going through authentication.
     * The request is served in-process (no socket, so this is unreachable from the network) and
     * is gated by {@link #isAutomationAllowed} so the auth bypass can only ever hit the
     * curated automation control surface, never the sensitive /api/debug|backup|update|... paths.
     *
     * @return The HTTP response as a String, or null if denied by the allowlist or on error
     */
    public String automationApiRequest(String method, String path, String body) {
        if (!isAutomationAllowed(path)) {
            CameraDaemon.log("AUTH: automation API request denied (not in allowlist): " + method + " " + path);
            return null;
        }
        OutputStream out = new ByteArrayOutputStream();
        int depth = AUTOMATION_REQUEST_DEPTH.get();
        AUTOMATION_REQUEST_DEPTH.set(depth + 1);
        try {
            if (!routeToHandlers(method, path, body, null, null, out)) return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (depth == 0) {
                AUTOMATION_REQUEST_DEPTH.remove();
            } else {
                AUTOMATION_REQUEST_DEPTH.set(depth);
            }
        }
        return out.toString();
    }

    /**
     * {@code /mcp}, ahead of every session tier: the agent's own token (McpHttpHandler), never a JWT, a cookie or
     * the loopback tier. The caller is bound once the token is verified and before any tool runs: always remote,
     * with no session, unable to answer the lock, so each route a tool reaches applies its own StepUpGate checks.
     */
    private void serveMcp(Socket client, InputStream input, OutputStream out, String requestLine,
                          HttpRequestHead.Framing framing, String authHeader, String originHeader,
                          String hostHeader, String forwardedHostHeader, String protocolVersion,
                          boolean viaProxyProtocol, boolean cloudflareRelayed,
                          java.util.function.IntSupplier peerUid) throws Exception {
        String method = requestLine.substring(0, requestLine.indexOf(' '));
        String target = McpHttpHandler.requestTarget(requestLine);
        int q = target.indexOf('?');
        String mcpPath = q >= 0 ? target.substring(0, q) : target;
        String mcpQuery = q >= 0 ? target.substring(q + 1) : null;
        InetAddress peerAddress = client.getInetAddress();
        boolean loopback = peerAddress != null && peerAddress.isLoopbackAddress();
        String agentHost = DaemonsApiHandler.bareHost(forwardedHostHeader != null ? forwardedHostHeader : hostHeader);
        McpHttpHandler.Request request = new McpHttpHandler.Request(method, loopback,
                framing.isChunked() ? -1 : framing.contentLength(), authHeader, originHeader, hostHeader,
                forwardedHostHeader, protocolVersion, viaProxyProtocol, cloudflareRelayed);
        McpHttpHandler.live().handle(request,
                max -> framing.isChunked()
                        ? HttpRequestHead.readChunkedUtf8Body(input, max)
                        : HttpRequestHead.readUtf8Body(input, framing.contentLength()),
                out,
                body -> {
                    // No cookie, bearer or step-up header: an agent's token is not a session.
                    CallerContext agentCaller = new CallerContext(true, null, null, loopback, agentHost, null,
                            method, mcpPath, mcpQuery, viaProxyProtocol, peerAddress, body, peerUid);
                    agentCaller.agent = true;
                    CALLER.set(agentCaller);
                });
    }

    /** This thread serves an agent's /mcp request (bound by serveMcp). */
    static boolean mcpCallerBound() {
        CallerContext c = CALLER.get();
        return c != null && c.agent;
    }

    /** Set while an agent tool's route runs on this thread: a route that calls back in is refused. */
    private static final ThreadLocal<Boolean> MCP_ROUTE_ACTIVE = new ThreadLocal<>();

    /**
     * An agent tool's call to an existing route (McpInternalApi.call has checked the tool's allowlist):
     * routeToHandlers on this thread, so the route sees the agent as its caller and applies its own StepUpGate
     * checks. Only on an agent's /mcp request thread, never nested, never past the hard denylist.
     */
    public McpInternalApi.Response mcpRoute(String method, String path, String body) {
        String route = McpInternalApi.printable(method) + " "
                + McpInternalApi.printable(McpInternalApi.pathOnly(path));
        if (!mcpCallerBound()) {
            CameraDaemon.log("MCP: route refused off an agent's request thread: " + route);
            return McpInternalApi.Response.error(403, "No agent request on this thread");
        }
        String refusal = McpInternalApi.hardRefusal(method, path);
        if (refusal != null) {
            CameraDaemon.log("MCP: route refused (" + refusal + "): " + route);
            return McpInternalApi.Response.error(403, "This route is not open to agents");
        }
        if (Boolean.TRUE.equals(MCP_ROUTE_ACTIVE.get())) {
            CameraDaemon.log("MCP: nested route refused: " + route);
            return McpInternalApi.Response.error(508, "A route can't call back into the agent routes");
        }
        MCP_ROUTE_ACTIVE.set(Boolean.TRUE);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (!routeToHandlers(method, path, body, null, null, out) && out.size() == 0) {
                return McpInternalApi.Response.error(404, "No such route");
            }
        } catch (Exception e) {
            CameraDaemon.log("MCP: route " + route + " failed: " + e.getClass().getName());
            return McpInternalApi.Response.error(500, "The route failed");
        } finally {
            MCP_ROUTE_ACTIVE.remove();
        }
        return McpInternalApi.Response.parse(out.toByteArray());
    }

    /**
     * A route no agent tool reaches (McpInternalApi and mcpRoute refuse it): what handleClient serves only to a real
     * session (its checkJwtOnly list), only to this site's own pages or only on this head unit, and GET or HEAD
     * writes. It repeats handleClient's tests group by group; McpInternalApiTest fails when that list changes, so
     * keep the two in step.
     */
    static boolean agentRouteRefused(String method, String path) {
        String pathOnly = path.indexOf('?') >= 0 ? path.substring(0, path.indexOf('?')) : path;
        boolean write = !method.equals("GET") && !method.equals("OPTIONS");
        boolean remoteDev = pathOnly.equals("/remote-dev-view") || pathOnly.equals("/remote-dev-view.html")
                || pathOnly.startsWith("/api/dev-view/");
        boolean wireGuard = pathOnly.equals("/wireguard") || pathOnly.equals("/wireguard.html")
                || pathOnly.equals("/api/wireguard") || pathOnly.startsWith("/api/wireguard/");
        boolean serviceMode = pathOnly.equals("/service-mode") || pathOnly.equals("/service-mode.html")
                || pathOnly.startsWith("/api/service-mode/");
        // The local-only signal relay and the same-site BLE probe are under it too.
        boolean remoteAccess = pathOnly.equals("/remote-access") || pathOnly.equals("/remote-access.html")
                || pathOnly.startsWith("/api/remote-access/");
        boolean briefing = pathOnly.equals("/api/briefing") || pathOnly.startsWith("/api/briefing/");
        boolean secret = pathOnly.equals("/api/auth/handoff") || pathOnly.equals("/api/auth/regenerate");
        boolean sessions = pathOnly.equals("/api/auth/sessions") || pathOnly.startsWith("/api/auth/sessions/")
                || pathOnly.equals("/api/auth/shortcut-tokens") || pathOnly.startsWith("/api/auth/shortcut-tokens/")
                || pathOnly.equals("/api/mcp") || pathOnly.startsWith("/api/mcp/");
        boolean storageFormat = pathOnly.equals("/api/storage/external/format")
                || pathOnly.equals("/api/storage/external/format/target")
                || pathOnly.equals("/api/storage/external/format/status");
        boolean factoryDvr = pathOnly.equals("/factory-dvr") || pathOnly.equals("/factory-dvr.html")
                || pathOnly.equals("/api/factory-dvr") || pathOnly.startsWith("/api/factory-dvr/");
        boolean widgetWrite = !method.equals("GET")
                && (isCustomWidgetsPath(pathOnly) || isCommunityWidgetsPath(pathOnly));
        // Custom Layouts is local only and its dashboards session only (the stand-in build matches no dashboard).
        boolean customLayouts = pathOnly.startsWith("/api/custom-layouts/")
                || com.overdrive.app.customlayouts.daemon.DashboardApi.matches(pathOnly)
                || pathOnly.startsWith(com.overdrive.app.customlayouts.daemon.DashboardApi.COMMUNITY);
        return remoteDev || GenAiRequestSecurity.isGenAiPath(pathOnly) || wireGuard || remoteAccess || widgetWrite
                || customLayouts || briefing || secret || sessions || factoryDvr
                || (write && pathOnly.equals("/api/trips/range/calibration")) || serviceMode || storageFormat
                || (write && pathOnly.equals(AdasDebugApiHandler.CAN_CAPTURE_PATH))
                || FeatureControls.matches(pathOnly) || WifiClientApiHandler.isManualPath(pathOnly)
                || isNavigableWrite(method, path, null);
    }

    private static void logProximitySaveFailure(String method, String path, int status, Exception failure) {
        if (!"POST".equals(method) || !"/api/remote-access/config".equals(path.split("\\?", 2)[0])) return;
        String reason = status == 403 ? "authorization_refused"
                : status == 400 ? "invalid_settings" : "save_unavailable";
        if ("Every enabled trusted phone must be paired with the car".equals(failure.getMessage()))
            reason = "phone_not_paired";
        else if ("Open the car app before enabling monitoring".equals(failure.getMessage()))
            reason = "phone_inventory_unavailable";
        else if ("Settings could not be saved".equals(failure.getMessage()))
            reason = "storage_unavailable";
        CameraDaemon.log("Proximity: settings result=rejected status=" + status + " reason=" + reason);
    }

    /** CustomWidgetsApiHandler's routes; the JWT-only check and the router must agree, so both use this. */
    private static boolean isCustomWidgetsPath(String path) {
        String p = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        return p.equals("/api/widgets/signals") || p.equals("/api/widgets/values") || p.equals("/api/widgets/mqtt")
                || p.equals("/api/widgets/custom") || p.startsWith("/api/widgets/custom/");
    }

    /** CommunityWidgetsApiHandler's routes; shared by the JWT-only check and the router. */
    private static boolean isCommunityWidgetsPath(String path) {
        String p = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        return p.startsWith("/api/community/widgets/");
    }

    /**
     * Routes requests to modular API handlers.
     * @return true if handled by a handler
     */
    private boolean routeToHandlers(String method, String path, String body, String rangeHeader,
                                     String ifNoneMatchHeader, OutputStream out) throws Exception {
        // A feature's phone control: false (the 404 below) when no feature has that name.
        if (FeatureControls.matches(path)) {
            return FeatureControls.handle(method, path, body, out);
        }
        if (path.startsWith("/api/service-mode/")) {
            return ServiceModeApiHandler.handle(method, path, body, out);
        }
        if (path.equals("/api/auth/handoff") || path.equals("/api/auth/regenerate")) {
            AuthApiHandler.handleSecret(method, path, isLocalSessionCaller(), out);
            return true;
        }
        if (path.equals("/api/auth/shortcut-tokens") || path.startsWith("/api/auth/shortcut-tokens/")) {
            AuthApiHandler.handleShortcutTokens(method, path, body, out);
            return true;
        }
        // Agent (Muse) access settings: a session only, changes from this site's own pages (see the auth check).
        if (path.equals("/api/mcp") || path.startsWith("/api/mcp/") || path.startsWith("/api/mcp?")) {
            return McpSettingsApiHandler.handle(method, path, body, out);
        }
        if (path.equals("/api/auth/sessions") || path.startsWith("/api/auth/sessions/")) {
            CallerContext caller = CALLER.get();
            AuthApiHandler.handleSessions(method, path, body, out, caller == null ? null
                    : AuthMiddleware.sessionToken(caller.cookieHeader, caller.authHeader));
            return true;
        }
        if (path.startsWith("/api/stepup/")) {
            return StepUpApiHandler.handle(method, path, body, out);
        }
        if (path.startsWith("/api/remote-access/")) {
            try {
                if (path.equals("/api/remote-access/relay") && method.equals("POST")) {
                    RemoteAccessApiHandler.relay(body, out);
                    return true;
                }
                if (RemoteAccessApiHandler.handle(method, path, body, out)) return true;
                HttpResponse.sendJson(out, 404, "{\"success\":false,\"error\":\"Unknown remote-access route\"}");
            } catch (SecurityException refused) {
                logProximitySaveFailure(method, path, 403, refused);
                HttpResponse.sendJson(out, 403, "{\"success\":false,\"error\":\"Signal authentication refused\"}");
            } catch (IllegalArgumentException | org.json.JSONException invalid) {
                logProximitySaveFailure(method, path, 400, invalid);
                // The *Key fields only let the page translate the unchanged English error.
                HttpResponse.sendJson(out, 400, com.overdrive.app.remoteaccess.RemoteAccessMessageCodes.annotate(
                        new org.json.JSONObject().put("success", false).put("error", invalid.getMessage()),
                        "error", invalid.getMessage()).toString());
            } catch (Exception unavailable) {
                logProximitySaveFailure(method, path, 503, unavailable);
                HttpResponse.sendJson(out, 503, com.overdrive.app.remoteaccess.RemoteAccessMessageCodes.annotate(
                        new org.json.JSONObject().put("success", false)
                                .put("error", "Remote access is temporarily unavailable"),
                        "error", "Remote access is temporarily unavailable").toString());
            }
            return true;
        }
        // Core camera APIs (kept inline for simplicity)
        if (path.startsWith("/snapshot/")) {
            int camId = Integer.parseInt(path.substring(10));
            sendSnapshot(out, camId);
            return true;
        } else if (path.equals("/status")) {
            sendStatus(out);
            return true;
        } else if (path.startsWith("/api/start/")) {
            int camId = Integer.parseInt(path.substring(11));
            if (!isLegacyCameraView(camId)) {
                sendInvalidCameraView(out, "start", camId);
                return true;
            }
            CameraDaemon.startCamera(camId, true, false);
            HttpResponse.sendJson(out, "{\"status\":\"ok\",\"action\":\"start\",\"camera\":" + camId + "}");
            return true;
        } else if (path.startsWith("/api/view/")) {
            int camId = Integer.parseInt(path.substring(10));
            if (!isLegacyCameraView(camId)) {
                sendInvalidCameraView(out, "view", camId);
                return true;
            }
            CameraDaemon.startCamera(camId, true, true);
            HttpResponse.sendJson(out, "{\"status\":\"ok\",\"action\":\"view\",\"camera\":" + camId + "}");
            return true;
        } else if (path.startsWith("/api/stop/")) {
            // Stops every camera and keeps Sentry from re-arming until a start.
            if (!StepUpGate.requireBundle("config", Messages.get("stepup.turn_off_sentry"), out)) return true;
            int camId = Integer.parseInt(path.substring(10));
            if (CameraDaemon.stopAllCamerasForExplicitUserStop()) {
                HttpResponse.sendJson(out,
                        "{\"status\":\"ok\",\"action\":\"stopall\","
                                + "\"requestedCamera\":" + camId + "}");
            } else {
                HttpResponse.sendJson(out, 503,
                        "{\"status\":\"error\",\"action\":\"stopall\","
                                + "\"requestedCamera\":" + camId + ","
                                + "\"message\":\"camera shutdown was not confirmed\"}");
            }
            return true;
        } else if (path.equals("/api/stopall")) {
            if (!StepUpGate.requireBundle("config", Messages.get("stepup.turn_off_sentry"), out)) return true;
            if (CameraDaemon.stopAllCamerasForExplicitUserStop()) {
                HttpResponse.sendJson(out, "{\"status\":\"ok\",\"action\":\"stopall\"}");
            } else {
                HttpResponse.sendJson(out, 503,
                        "{\"status\":\"error\",\"action\":\"stopall\","
                                + "\"message\":\"camera shutdown was not confirmed\"}");
            }
            return true;
        } else if (path.equals("/api/recording/mode")) {
            // Get/Set recording mode
            if (method.equals("GET")) {
                String currentMode = CameraDaemon.getRecordingMode();
                HttpResponse.sendJson(out, "{\"status\":\"ok\",\"mode\":\"" + currentMode + "\"}");
            } else if (method.equals("POST")) {
                JSONObject json = new JSONObject(body);
                String mode = json.optString("mode", "");
                if (!mode.isEmpty()) {
                    CameraDaemon.setRecordingMode(mode);
                    HttpResponse.sendJson(out, "{\"status\":\"ok\",\"mode\":\"" + mode + "\"}");
                } else {
                    HttpResponse.sendJson(out, "{\"status\":\"error\",\"message\":\"No mode specified\"}");
                }
            } else {
                HttpResponse.sendError(out, 405, "Method Not Allowed");
            }
            return true;
        }

        if (path.startsWith("/api/cluster/layouts")) {
            return ClusterLayoutsApiHandler.handle(method, path, body, out);
        }
        // Custom Layouts (cluster renderer); unrelated to the multi-app Layouts above.
        if ((path.startsWith(com.overdrive.app.customlayouts.daemon.DashboardApi.LOCAL)
                || path.startsWith(com.overdrive.app.customlayouts.daemon.DashboardApi.COMMUNITY))
                && com.overdrive.app.customlayouts.daemon.DashboardApi.handle(method, path, body, out)) {
            return true;
        }
        if (path.startsWith("/api/custom-layouts/")) {
            return com.overdrive.app.customlayouts.daemon.CustomLayoutsApiHandler
                    .handle(method, path, body, out);
        }
        if (path.startsWith("/api/cluster/guidance")) {
            return ClusterGuidanceApiHandler.handle(method, path, body, out);
        }

        // Launcher aggregation API — stable public /api/launcher/v1/* face over
        // existing internal handlers (summary/traffic/apps/vehicle/appearance).
        // Additive, read-mostly; dispatched here like the other modular handlers.
        // See LauncherApiHandler + docs/LAUNCHER_SPEC.md §2.
        if (path.startsWith("/api/launcher/")) {
            return LauncherApiHandler.handle(method, path, body, out);
        }

        // Authenticated, read-only metadata for the web About page. VIN deliberately never enters
        // this HTTP response; the native About screen is the only surface that can request it.
        if (path.equals("/api/about/vehicle-info")) {
            return AboutApiHandler.handle(method, path, body, out);
        }

        // Factory DVR API uses the read-only scanner added in issue #529.
        if (FactoryDvrApiHandler.handle(method, path, rangeHeader, out)) return true;
        // Recordings API (with Range header support for video seeking) + thumbnails + event timelines
        if (path.startsWith("/api/recordings") || path.startsWith("/video/") ||
            path.startsWith("/thumb/") || path.startsWith("/api/events/")) {
            return RecordingsApiHandler.handleWithRange(method, path, body, rangeHeader, ifNoneMatchHeader, out);
        }
        // Recordings timeline: window/day JSON, scrub frames, HLS playlists and segments
        if (path.startsWith("/api/timeline") || path.startsWith("/hls/")) {
            if (TimelineApiHandler.handle(method, path, rangeHeader, ifNoneMatchHeader, out)) return true;
        }
        
        // Surveillance API
        if (path.startsWith("/api/surveillance/safe-locations")) {
            return SafeLocationApiHandler.handle(method, path, body, out);
        }
        if (path.startsWith("/api/surveillance")) {
            return SurveillanceApiHandler.handle(method, path, body, out);
        }

        // Trip Briefing API
        if (path.startsWith("/api/briefing")) {
            return com.overdrive.app.briefing.daemon.TripBriefingApiHandler.handle(method, path, body, out);
        }

        // Parking Intelligence: sessions / neighbours API + session stills
        // (/parking/asset/ is token-authenticated in AuthMiddleware like /thumb/).
        if (path.startsWith("/api/parking") || path.startsWith("/parking/asset/")) {
            return ParkingApiHandler.handle(method, path, body, out);
        }
        
        // BYD Cloud API
        if (path.startsWith("/api/bydcloud")) {
            return BydCloudApiHandler.handle(method, path, body, out);
        }
        
        // Streaming API
        if (path.startsWith("/api/stream")) {
            return StreamingApiHandler.handle(method, path, body, out);
        }

        // Blind-spot dedicated-pipeline API (separate from /api/stream so it
        // never shares the live-view stream's view/quality state).
        if (path.startsWith("/api/bs/") || path.startsWith("/api/camview/")) {
            return StreamingApiHandler.handleBlindSpot(method, path, body, out);
        }

        // GPS API
        if (path.startsWith("/api/gps")) {
            return GpsApiHandler.handle(method, path, body, out);
        }

        // Cloudflared tunnel settings (#1670): token pasted from the web instead of the car keyboard.
        if (path.equals(CloudflaredConfigApiHandler.PATH)
                || path.startsWith(CloudflaredConfigApiHandler.PATH + "?")) {
            return CloudflaredConfigApiHandler.handle(method, path, body, out);
        }

        // Read-only daemon status for the web Daemons page.
        if (path.equals("/api/daemons") || path.startsWith("/api/daemons?")) {
            return DaemonsApiHandler.handle(method, path, body, out);
        }

        // Quality Settings API (includes storage settings)
        if (path.startsWith("/api/settings/")) {
            return QualitySettingsApiHandler.handle(method, path, body, out);
        }
        
        // ABRP API
        if (path.startsWith("/api/abrp/")) {
            return AbrpApiHandler.handle(method, path, body, out);
        }
        
        // MQTT API
        if (path.startsWith("/api/mqtt/")) {
            return MqttApiHandler.handle(method, path, body, out);
        }

        // WireGuard tunnel config (JWT only, see the auth check above)
        if (path.equals("/api/wireguard") || path.startsWith("/api/wireguard/")
                || path.startsWith("/api/wireguard?")) {
            return WireGuardApiHandler.handle(method, path, body, out);
        }

        // Automations API — plus the reusable Action Groups CRUD, which
        // AutomationApiHandler.handle() also implements but lives under the SEPARATE
        // /api/action-groups prefix (hyphen), so it must be routed here explicitly.
        // Without this line those requests fell through to 404 → "failed to save" in the
        // group editor.
        if (path.startsWith("/api/automations") || path.startsWith("/api/action-groups")) {
            return AutomationApiHandler.handle(method, path, body, out);
        }

        // GenAI BYOK API. Authentication is enforced by HttpServer before
        // modular handlers are reached; credentials are never returned.
        if (path.startsWith("/api/genai/")) {
            return GenAiApiHandler.handle(method, path, body, out);
        }

        if (path.startsWith("/api/voice/")) {
            return VoiceAssistantApiHandler.handle(method, path, body, out);
        }

        // Community glass widgets (browse / publish / import); must precede the automations branch
        if (isCommunityWidgetsPath(path)) {
            return com.overdrive.app.community.CommunityWidgetsApiHandler.handle(method, path, body, out);
        }

        // Community Automations API (browse / publish / import shared automations)
        if (path.startsWith("/api/community/")) {
            return com.overdrive.app.community.CommunityApiHandler.handle(method, path, body, out);
        }

        // RoadSense API (delete-local / delete-cloud data actions)
        if (path.startsWith("/api/roadsense/")) {
            return RoadSenseApiHandler.handle(method, path, body, out);
        }

        // Widget builder: signal catalog + custom widget store; must precede the overlay branch
        if (isCustomWidgetsPath(path)) {
            return CustomWidgetsApiHandler.handle(method, path, body, out);
        }

        // Glass widgets overlay: lifecycle sync + foreground probe for home-screen-only mode
        if (path.startsWith("/api/widgets/")) {
            return GlassWidgetsApiHandler.handle(method, path, body, out);
        }

        // RoadSense Map routing (BYOK) config API
        if (path.startsWith("/api/navmap/")) {
            return NavMapApiHandler.handle(method, path, body, out);
        }

        // Telegram bot config API (token / pairing PIN / owner / preferences).
        // Reads + writes /data/local/tmp/telegram_config.properties directly
        // — same file the native TelegramSettingsFragment writes via ADB
        // shell. The HTTP daemon runs as UID shell so direct writes work.
        if (path.startsWith("/api/telegram/")) {
            return TelegramApiHandler.handle(method, path, body, out);
        }

        // SafeKeep (bring-your-own cloud/NAS backup) API.
        if (path.startsWith("/api/safekeep/")) {
            return com.overdrive.app.safekeep.SafeKeepApi.handle(method, path, body, out);
        }
        
        // Trip Analytics API
        if (path.startsWith("/api/trips")) {
            com.overdrive.app.trips.TripAnalyticsManager tam = CameraDaemon.getTripAnalyticsManager();
            if (tam != null) {
                com.overdrive.app.trips.TripApiHandler handler = new com.overdrive.app.trips.TripApiHandler(tam);
                org.json.JSONObject result = handler.handleRequest(path, method, null, body);
                if (result != null) {
                    int status = result.optInt("_status", 200);
                    result.remove("_status");
                    if (status == 200) {
                        HttpResponse.sendJson(out, result.toString());
                    } else {
                        HttpResponse.sendError(out, status, result.toString());
                    }
                    return true;
                } else {
                    HttpResponse.sendJsonError(out, "Request failed or path not recognized");
                    return true;
                }
            } else {
                HttpResponse.sendJsonError(out, Messages.get("errors.trips_analytics_not_initialized"));
                return true;
            }
        }

        // Charging Analytics API
        if (path.startsWith("/api/charging")) {
            com.overdrive.app.charging.ChargingSessionManager csm = CameraDaemon.getChargingSessionManager();
            if (csm != null) {
                com.overdrive.app.charging.ChargingApiHandler handler =
                    new com.overdrive.app.charging.ChargingApiHandler(
                        csm,
                        CameraDaemon::getTripAnalyticsManager);
                // CSV download is a binary response; everything else is JSON.
                if (handler.handleCsvExport(path, method, out)) {
                    return true;
                }
                org.json.JSONObject result = handler.handleRequest(path, method, null, body);
                if (result != null) {
                    int status = result.optInt("_status", 200);
                    result.remove("_status");
                    if (status == 200) {
                        HttpResponse.sendJson(out, result.toString());
                    } else {
                        HttpResponse.sendError(out, status, result.toString());
                    }
                    return true;
                } else {
                    HttpResponse.sendJsonError(out, "Charging handler returned null");
                    return true;
                }
            } else {
                HttpResponse.sendJsonError(out, Messages.get("errors.charging_analytics_not_initialized"));
                return true;
            }
        }

        // Audio/video library raw stream — Range-aware so a streaming MediaPlayer
        // (Play Video's VideoView / the audio service) can seek to an MP4's moov atom.
        // Routed here (ahead of the generic /api/audio/ handler) because that handler's
        // signature has no rangeHeader; without 206 support, non-faststart MP4s never
        // prepare() and "Play Video" did nothing.
        if (path.startsWith("/api/audio/library/raw") && method.equals("GET")) {
            return AudioApiHandler.handleRawRanged(path, rangeHeader, out);
        }

        // Audio API (library playback + AVAS speaker)
        if (path.startsWith("/api/audio/")) {
            return AudioApiHandler.handle(method, path, body, out);
        }

        // Dedicated remote voice/message control surface.
        if (path.startsWith("/api/communicate/")) {
            return RemoteCommunicationApiHandler.handle(method, path, body, out);
        }

        // Read-only module-fault overview. This consumes existing BYD telemetry only;
        // it does not issue ECU diagnostic requests or mutate vehicle state.
        if (path.equals("/api/diagnostics/module-faults")) {
            return ModuleFaultsApiHandler.handle(method, path, out);
        }

        // Vehicle Control API + the parked/cooldown-guarded IVI reboot action.
        if (path.startsWith("/api/vehicle")
                || path.startsWith("/api/system/ivi-reboot")
                || path.startsWith("/api/system/background-access")) {
            return VehicleControlApiHandler.handle(method, path, body, out);
        }

        // Tyre pressure thresholds (user-configurable per-axle warn/critical
        // limits). Its own prefix rather than under /api/vehicle/ because it is
        // pure configuration — no BYD SDK actuation — and is read by the
        // notification path as well as the Vehicle Control UI.
        if (path.startsWith("/api/tyres/")) {
            return TyreLimitsApiHandler.handle(method, path, body, out);
        }

        // Maintenance reminders (km/date) — pure configuration + due state.
        if (path.startsWith("/api/maintenance")) {
            return MaintenanceApiHandler.handle(method, path, body, out);
        }

        // Key-mapping actuation — physical-key bindings fired by the app-process
        // accessibility service POST here so BYD SDK writes run in the daemon UID.
        if (path.startsWith("/api/keymap")) {
            return KeymapApiHandler.handle(method, path, body, out);
        }

        // User-defined quick-control buttons. Stores the same action payload a key binding
        // does and fires it through KeymapApiHandler.runBoundAction, so a button inherits the
        // physical key's exact privileges (curated catalog, API allowlist, shell gate) rather
        // than adding a second actuation path.
        if (path.startsWith("/api/quick-controls")) {
            return QuickControlsApiHandler.handle(method, path, body, out);
        }

        // Installed-app enumeration + launch — shared by the key-mapping app picker
        // and the automation "open app" action (POST /api/apps/launch is allowlisted
        // for automation ApiActions in AUTOMATION_ALLOWED_PREFIXES).
        if (path.startsWith("/api/apps/")) {
            return AppsApiHandler.handle(method, path, body, out);
        }
        if (path.startsWith("/api/cluster/apps/")) {
            return ClusterAppToolsApiHandler.handle(method, path, body, out);
        }
        // #1687: take the Sealion 7 HDMI cluster back from CarPlay's map.
        if (path.equals(ClusterReclaimApiHandler.PATH)
                || path.startsWith(ClusterReclaimApiHandler.PATH + "?")) {
            return ClusterReclaimApiHandler.handle(method, path, out);
        }

        // Autoservice AIDL debug sweep — reach probes for the BYD autoservice
        // surface. Lets the operator hand-pick an `area`/`cmd`
        // pair and observe what the bridge reads, since `service call` from
        // a shell can't write the interface token and always returns INVALID.
        // The remote-control routes write and pass DebugActuationGate.
        if (path.startsWith("/api/debug/autoservice")) {
            return AutoServiceDebugApiHandler.handle(method, path, body, out);
        }

        // Remote-key diagnostics — experimental command-format selector (fixed 26-byte vs the
        // dynamic 73-byte frame) and the MCU readiness-gate toggle, plus a read-only status
        // snapshot. Two vehicle-section settings; no actuation happens here. Inherits this
        // method's AuthMiddleware.checkAuth gate like every other /api/* settings route.
        if (path.startsWith("/api/debug/remote-key")) {
            return RemoteKeyDiagnosticsApiHandler.handle(method, path, body, out);
        }

        // CarPropertyBridge debug — read/write DiCarServer's
        // ICarPropertyService via the local CarServiceProvider, no cloud
        // round-trip. Writes still gate on per-property permissions, so
        // sigperm-protected actuators (BYDAUTO_BODYWORK_SET et al) won't
        // succeed without a platform-signed APK; reads of non-sigperm
        // properties work fine.
        if (path.startsWith("/api/debug/car-property")) {
            return CarPropertyDebugApiHandler.handle(method, path, body, out);
        }

        // Hazard / turn-signal / fog actuation probe — tests whether the BYD
        // light HAL accepts a generic set() from our uid-2000 daemon.
        // Every write needs confirm=YES and DebugActuationGate.
        // See LightDebugApiHandler / HazardLightProbe.
        if (path.startsWith("/api/debug/light/")) {
            return LightDebugApiHandler.handle(method, path, body, out);
        }

        // OverDrive-native seat/mirror POSITIONS store (feature: seat positions).
        // list / capture (fired by the long-press a11y hook) / apply / delete.
        // Runs in the daemon (only uid that can read/write BYD geometry).
        if (path.startsWith("/api/positions")) {
            return PositionsApiHandler.handle(method, path, body, out);
        }

        // Bodywork seat/keyfob feature ids — reads of the absolute seat
        // geometry (System B) and the keyfob-identity ids via
        // BYDAutoBodyworkDevice.get(int[], Class) through a PermissiveContext,
        // the reach the CarProperty bridge lacks. seat/write moves the seat and
        // needs confirm=YES and DebugActuationGate. See SeatDebugApiHandler / BodyworkSeatProbe.
        if (path.startsWith("/api/debug/seat/")) {
            return SeatDebugApiHandler.handle(method, path, body, out);
        }

        // Telenav OEM user-data AIDL — READ-ONLY spike: bind TnNaviService and read
        // the favourite buckets + recents to confirm the bind and learn the heart's
        // FavoriteType. No writes. See TelenavDebugApiHandler / TelenavClient.
        if (path.startsWith("/api/debug/telenav/") || path.startsWith("/api/telenav/")) {
            return TelenavDebugApiHandler.handle(method, path, body, out);
        }
        // Radar blind-spot ALERT register probe — read-only. The `blindSpot` automation
        // signal has never been confirmed on a car, and its whole read path logs at DEBUG
        // (stripped by R8 in release), so the values have to come back as JSON.
        // See AdasDebugApiHandler / AdasBlindSpotProbe.
        if (path.startsWith("/api/debug/adas/")) {
            return AdasDebugApiHandler.handle(method, path, body, out);
        }

        // The radar's objects around the car, live. Read-only.
        if (AdasObjectsApiHandler.handle(method, path, out)) return true;

        // Performance API
        if (path.startsWith("/api/performance")) {
            return PerformanceApiHandler.handle(method, path, body, out);
        }

        // Explicitly confirmed app-window capture/control. Its HTTP and
        // WebSocket entry points require a real JWT (no loopback fallback).
        if (path.startsWith("/api/dev-view/")) {
            return RemoteDevViewApiHandler.handle(method, path, body, out);
        }

        // The car's Wi-Fi client radio for the web dashboard (separate from the hotspot).
        if (path.equals("/api/network/wifi") || path.equals("/api/network/wifi/auto-enable")
                || path.equals("/api/network/wifi/diagnostics")
                || WifiClientApiHandler.isManualPath(path)) {
            return WifiClientApiHandler.handle(method, path, body, out);
        }

        // Network & Hotspot API (AP on/off, clients, session stats, data limit, proxy)
        if (path.startsWith("/api/hotspot")) {
            return HotspotApiHandler.handle(method, path, body, out);
        }
        
        // External Storage API (SD card and CDR cleanup)
        if (path.startsWith("/api/storage/external")) {
            return ExternalStorageApiHandler.handle(path, method, body, out);
        }

        // 3D Vehicle Models API (download/persist user-selectable GLB models)
        if (path.startsWith("/api/models/")) {
            return ModelsApiHandler.handle(method, path, body, out);
        }

        // App Update API (check, preview, install, progress)
        if (path.startsWith("/api/update/")) {
            return UpdateApiHandler.handle(method, path, body, out);
        }

        // Settings backup / restore (export + import). Auth-gated by
        // AuthMiddleware (non-public path); the handler additionally rejects
        // PUBLIC/tunnel mode because the bundle carries device key material.
        if (path.startsWith("/api/backup/")) {
            return ConfigBackupApiHandler.handle(method, path, body, out);
        }

        // Diagnostics log API (list daemons + upload a daemon log) — braveheart only
        if (path.startsWith("/api/logs")) {
            return LogsApiHandler.handle(method, path, body, out);
        }

        // Notification API — web push notifications
        if (path.startsWith("/api/notifications") || path.startsWith("/api/push")) {
            return NotificationApiHandler.handle(method, path, body, out);
        }

        // OEM Dashcam settings — currently the "Disable Native DVR" toggle
        // for com.byd.cdr (factory dashcam). Lives on its own prefix instead
        // of /api/settings/ because the handler shells out to `pm` rather
        // than only mutating UCM. See OemDashcamApiHandler.
        if (path.startsWith("/api/oem-dashcam/")) {
            return OemDashcamApiHandler.handle(method, path, body, out);
        }

        // Read-only 360 camera calibration from the car's own 360 app.
        if (CameraCalibrationApiHandler.handle(method, path, out)) return true;

        return false;
    }

    /** Same range CameraDaemon.startCamera accepts; anything else is ignored there. */
    private static boolean isLegacyCameraView(int camId) {
        return camId >= 1 && camId <= 4;
    }

    private static void sendInvalidCameraView(OutputStream out, String action, int camId)
            throws Exception {
        CameraDaemon.log("ERROR: Invalid view ID: " + camId + " (/api/" + action + "/)");
        HttpResponse.sendJson(out, 400,
                "{\"status\":\"error\",\"action\":\"" + action + "\",\"camera\":" + camId
                        + ",\"message\":\"camera view must be 1-4\"}");
    }

    private void sendSnapshot(OutputStream out, int viewId) throws Exception {
        com.overdrive.app.surveillance.GpuSurveillancePipeline gpuPipeline = CameraDaemon.getGpuPipeline();
        if (gpuPipeline == null || gpuPipeline.getCamera() == null) {
            HttpResponse.sendError(out, 404, "GPU pipeline not available for view " + viewId);
            return;
        }

        byte[] frame = gpuPipeline.getCamera().getLatestJpegFrame(viewId);
        if (frame == null) {
            HttpResponse.sendError(out, 404, "No frame available for view " + viewId);
            return;
        }

        String headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: " + frame.length + "\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n\r\n";
        out.write(headers.getBytes());
        out.write(frame);
        out.flush();
    }

    static boolean isOverlayStatusRequest(String method, String path, String view,
                                          boolean loopback, boolean tunnelRelayed) {
        return loopback && !tunnelRelayed && "GET".equals(method)
                && "/status".equals(path) && "overlay".equals(view);
    }

    private void sendOverlayStatus(OutputStream out) throws Exception {
        JSONObject status = new JSONObject();
        status.put("status", "ok");
        // Preserve the client's legacy fallback if recordingStatus cannot be assembled.
        status.put("recording", TcpCommandServer.getRecordingCameras());
        status.put("acc", AccMonitor.isAccOn());
        appendOverlayStatus(status);
        HttpResponse.sendJsonNoCors(out, status.toString());
    }

    private void sendStatus(OutputStream out) throws Exception {
        JSONObject status = new JSONObject();
        status.put("status", "ok");
        status.put("deviceId", CameraDaemon.getDeviceId());
        try {
            status.put(
                "screenshotPrivacyMode",
                com.overdrive.app.config.UnifiedConfigManager.isScreenshotPrivacyModeEnabled()
            );
        } catch (Exception ignored) {
            // A status response must remain available even if unified config
            // is temporarily unreadable during a cross-process replacement.
            status.put("screenshotPrivacyMode", false);
        }
        try {
            status.put("personalizedRangeFirst",
                    com.overdrive.app.config.UnifiedConfigManager.isPersonalizedRangeFirst());
        } catch (Exception ignored) {
            status.put("personalizedRangeFirst", true);
        }
        status.put("genAiDashboardEnabled",
                GenAiConfig.isDashboardPresentationEnabled());
        // Only expose observations where the BYD auto-start dialog applies,
        // and never in public mode.
        if (!CameraDaemon.isPublicMode()) {
            JSONObject autoStart = com.overdrive.app.services.AutoStartObservation.read(
                    CameraDaemon.getAppContext());
            if (autoStart != null) status.put("autoStartObservation", autoStart);
        }

        // Vehicle-data readiness, surfaced explicitly so the web UI can render
        // a "waiting for vehicle…" state instead of silently leaving every
        // field blank when the BYD binders haven't bound yet (cold-boot race
        // — HTTP comes up well before BydDataCollector finishes ~15 binder
        // lookups). On first hit, give the collector a short window to come
        // online; this resolves the most common "tunnel loads, no data"
        // report without forcing the client to retry.
        boolean vehicleReady = waitForVehicleDataReady(1500);
        status.put("vehicleDataReady", vehicleReady);

        // App version — the installed GitHub release label, read from the
        // world-readable version file written by every install (shared across
        // app + daemon UIDs), falling back to the BuildConfig identity
        // (channel + versionName) when nothing's been installed via the updater
        // or the persisted label is stale/malformed. getDisplayVersionFromFile()
        // → getDisplayVersion(null) → persistedGithubVersion (file-first).
        status.put("appVersion", com.overdrive.app.updater.AppUpdater.getDisplayVersionFromFile());
        // BYD vehicle state (raw) and whether it means a remote start (== 1, as the car's own media
        // autoplay reads it). A media app can skip auto-play on a remote start. null = unreadable.
        try {
            Integer vehicleState = com.overdrive.app.power.AccOffReaders.getVehicleState(CameraDaemon.getAppContext());
            status.put("vehicleState", vehicleState != null ? vehicleState : JSONObject.NULL);
            status.put("remoteStart", vehicleState != null ? (Object) (vehicleState == 1) : JSONObject.NULL);
        } catch (Throwable ignore) { }
        status.put("recording", TcpCommandServer.getRecordingCameras());
        status.put("viewing", TcpCommandServer.getViewOnlyCameras());
        status.put("active", TcpCommandServer.getActiveCameras());
        status.put("streaming", TcpCommandServer.getStreamingCameras());
        status.put("available", TcpCommandServer.getAvailableCameras());
        status.put("battery", BatteryMonitor.getBatteryInfo());
        status.put("acc", AccMonitor.isAccOn());
        
        // Safe zone status (so UI can show suppressed state)
        com.overdrive.app.surveillance.SafeLocationManager safeMgr =
            com.overdrive.app.surveillance.SafeLocationManager.getInstance();
        status.put("safeZoneSuppressed", CameraDaemon.isSafeZoneSuppressed());
        status.put("inSafeZone", safeMgr.isInSafeZone());
        // BYD100F (#1911): parked Surveillance held off (no opt-in) — shown as unavailable.
        status.put("byd100fParkedSentryBlocked", CameraDaemon.isByd100fParkedSentryBlocked());
        if (safeMgr.getCurrentZoneName() != null) {
            status.put("safeZoneName", safeMgr.getCurrentZoneName());
        }
        
        // Vehicle data (charging state and power).
        // Each subsection is wrapped individually — one BYD HAL throwing
        // RemoteException must not zero out unrelated fields. Any failure
        // here is logged so customers reporting "blank data" produce evidence
        // we can act on, instead of silent emptiness.
        com.overdrive.app.charging.ChargingApiHandler.LivePublication
            chargingPublication = null;
        status.put("charging", buildIdleChargingStatus());
        try {
            com.overdrive.app.monitor.VehicleDataMonitor vehicleMonitor =
                com.overdrive.app.monitor.VehicleDataMonitor.getInstance();
            chargingPublication =
                com.overdrive.app.charging.ChargingApiHandler
                    .readLivePublication(
                        com.overdrive.app.monitor.SocHistoryDatabase.getInstance());
            status.put("charging", chargingPublication.toStatusJson());
            
            com.overdrive.app.monitor.BatterySocData socData = vehicleMonitor.getBatterySoc();
            if (socData != null) {
                JSONObject soc = new JSONObject();
                soc.put("percent", socData.socPercent);
                soc.put("isLow", socData.isLow);
                soc.put("isCritical", socData.isCritical);
                soc.put("status", socData.getStatus());
                status.put("soc", soc);
            }
            
            com.overdrive.app.monitor.DrivingRangeData rangeData = vehicleMonitor.getDrivingRange();
            if (rangeData != null) {
                JSONObject range = new JSONObject();
                range.put("elecRangeKm", rangeData.elecRangeKm);
                range.put("fuelRangeKm", rangeData.fuelRangeKm);
                range.put("totalRangeKm", rangeData.totalRangeKm);
                range.put("isLow", rangeData.isLow);
                range.put("isCritical", rangeData.isCritical);
                range.put("status", rangeData.getStatus());
                // Only emit fuelPercent for PHEVs — BEVs leave fuelPercent NaN
                // upstream (BydDataCollector gates on nominal capacity < 30 kWh),
                // so the web UI's `if (fuelPct > 0)` guard hides the fuel card.
                if (rangeData.hasFuelPercent()) {
                    range.put("fuelPercent", rangeData.fuelPercent);
                }
                // Drivetrain flag — lets clients render the PHEV EV/fuel
                // breakdown even when the petrol leg currently reads 0 km
                // (empty tank ≠ BEV, fuelRangeKm alone can't distinguish).
                range.put("isPhev", vehicleMonitor.isPhev());
                // No "personalized" block: clients fall back to the HAL range
                // fields above. GET /api/trips/range still serves the learned
                // per-leg estimates directly.
                status.put("range", range);
            }

            // Distance unit preference — "km" or "mi". Derived from user setting
            // (TripConfig.distanceUnit) which overrides auto-detection. The web UI
            // uses this to convert km values for display and pick the right label.
            try {
                com.overdrive.app.byd.BydDataCollector collector =
                        com.overdrive.app.byd.BydDataCollector.getInstance();
                status.put("distanceUnit", (collector != null && collector.isMilesMode()) ? "mi" : "km");
            } catch (Exception ignored) {
                status.put("distanceUnit", "km");
            }

            // Tyre pressure display unit — "kpa" | "psi" | "bar". Same delivery
            // pattern as distanceUnit above: BYD.units.pressureMode in core.js
            // picks it up on every poll so all pages render pressure alike.
            try {
                status.put("pressureUnit",
                        com.overdrive.app.config.UnifiedConfigManager.getTyrePressureUnit());
            } catch (Exception ignored) {
                status.put("pressureUnit", "psi");
            }

            // Active UI locale — exposed so the WebView can sync its i18n
            // state with changes made elsewhere (Android settings drawer,
            // another logged-in client). Always one of LocaleManager.SUPPORTED.
            try {
                status.put("locale", LocaleManager.get());
            } catch (Exception ignored) {
                status.put("locale", "en");
            }
        } catch (Exception e) {
            // Vehicle data not available — surface the cause so a customer
            // report includes the proximate failure (binder gone, SDK class
            // missing, etc.) rather than just "page is blank".
            CameraDaemon.log("status: vehicle data block failed: " + e);
            status.put("vehicleDataError", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        // Head unit's 12/24-hour switch: true/false, null when never set there, absent until read.
        try {
            String clock = HeadUnitClock.setting();
            if (clock != null) {
                status.put("clock24h", clock.isEmpty() ? JSONObject.NULL : (Object) "24".equals(clock));
            }
        } catch (Exception ignored) {
        }
        try {
            JSONObject soh = new JSONObject();
            boolean hasSoh = false;
            
            com.overdrive.app.monitor.SocHistoryDatabase socDb = com.overdrive.app.monitor.SocHistoryDatabase.getInstance();
            com.overdrive.app.abrp.SohEstimator sohEst = socDb != null ? socDb.getSohEstimator() : null;
            double canonicalSoh = com.overdrive.app.abrp.SohEstimator.getDisplaySohOrOem(sohEst);
            if (canonicalSoh > 0) {
                soh.put("percent", Math.round(canonicalSoh * 10) / 10.0);
                if (sohEst != null) {
                    soh.put("estimatedCapacityKwh", Math.round(sohEst.getEstimatedCapacityKwh() * 10) / 10.0);
                    soh.put("nominalCapacityKwh", sohEst.getNominalCapacityKwh());
                }
                hasSoh = true;
            }
            
            if (hasSoh) status.put("soh", soh);
        } catch (Exception e) {
            // SOH not available
        }
        
        appendOverlayStatus(status);

        // GPS location
        com.overdrive.app.monitor.GpsMonitor gps = com.overdrive.app.monitor.GpsMonitor.getInstance();
        status.put("gps", gps.getLocationJson());

        // Network info (WiFi SSID + IP or Mobile Data)
        status.put("network", com.overdrive.app.monitor.NetworkMonitor.getNetworkInfo());
        status.put("bluetooth", BluetoothRadioStatusReader.current());

        // Pre-record buffer health — exposes byte-ring stats so the UI can
        // detect a degraded session (post-OOM "no pre-record" mode, key
        // drops under sustained pin-stall, etc.) and warn the user. Without
        // this, all those degraded states are silent.
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline preRecPipeline = CameraDaemon.getGpuPipeline();
            if (preRecPipeline != null) {
                com.overdrive.app.surveillance.HardwareEventRecorderGpu enc = preRecPipeline.getEncoder();
                if (enc != null) {
                    JSONObject preRec = new JSONObject();
                    boolean preRecOn = enc.isPreRecordEnabled();
                    preRec.put("preRecordEnabled", preRecOn);
                    com.overdrive.app.surveillance.H264ByteRingBuffer ring = enc.getPreRecordBuffer();
                    if (ring != null) {
                        preRec.put("currentSeconds", Math.round(ring.getDurationSeconds() * 10) / 10.0);
                        preRec.put("currentMB", Math.round(ring.storedBytes() / (1024.0 * 1024.0) * 10) / 10.0);
                        preRec.put("maxSeconds", ring.getMaxDurationUs() / 1_000_000L);
                        preRec.put("packetCount", ring.size());
                        // Structured drop counters so the UI can warn on
                        // sustained key drops without parsing the free-form
                        // stats string. Negative-pressure indicators only —
                        // healthy steady-state has all three at zero.
                        preRec.put("totalAdds", ring.getTotalAdds());
                        preRec.put("totalEvictions", ring.getTotalEvictions());
                        preRec.put("totalKeyDrops", ring.getTotalKeyDrops());
                        preRec.put("totalPDrops", ring.getTotalPDrops());
                        preRec.put("stats", ring.getStats());
                    } else {
                        // Distinguish stream-only encoders (deliberately no
                        // pre-record) from byte-ring allocation failures.
                        boolean ooMd = enc.isPreRecordAllocFailed();
                        preRec.put("degraded", ooMd);
                        preRec.put("reason", ooMd
                            ? "byte-ring allocation failed at boot — pre-record disabled this session"
                            : "stream-only encoder (no pre-record by design)");
                    }
                    status.put("preRecord", preRec);
                }
            }
        } catch (Exception e) {
            // Pre-record stats are diagnostic; failure here mustn't block /status.
        }

        // The phone keeps an offline copy only for a tunnel host that survives restarts.
        // Unknown leaves offlineCopy out: the service worker purges only on an explicit false.
        CallerContext linkCaller = CALLER.get();
        JSONObject link = new JSONObject();
        Boolean offlineCopy = linkCaller == null || !linkCaller.tunnelRelayed
                ? Boolean.FALSE : DaemonsApiHandler.stablePublicHostState(linkCaller.publicHost);
        if (offlineCopy != null) link.put("offlineCopy", offlineCopy.booleanValue());
        status.put("link", link);

        // Status assembly below the charging block can be substantial. Revalidate immediately before
        // serialization so a stop or taper-close during that work cannot leak the earlier positive.
        if (chargingPublication != null
                && chargingPublication.hasPositivePresentation()
                && !chargingPublication.isStillCurrent()) {
            chargingPublication =
                com.overdrive.app.charging.ChargingApiHandler
                    .readLivePublication(
                        com.overdrive.app.monitor.SocHistoryDatabase.getInstance());
            status.put("charging", chargingPublication.toStatusJson());
        }
        // No CORS: loopback callers need no session, so a page in the head unit's browser could read live GPS.
        HttpResponse.sendJsonNoCors(out, status.toString());
    }

    /** Shared live recording, replay, trip and briefing state for both status views. */
    private void appendOverlayStatus(JSONObject status) throws Exception {
        // GPU surveillance status — only true when actually in sentry/surveillance mode,
        // not when pipeline is running for normal recording (CONTINUOUS, PROXIMITY_GUARD)
        com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
        status.put("gpuSurveillance", pipeline != null && pipeline.isSurveillanceMode());
        
        // Recording mode details (for status overlay)
        try {
            JSONObject recordingStatus = new JSONObject();
            com.overdrive.app.recording.RecordingModeManager rmm = CameraDaemon.getRecordingModeManager();
            if (rmm != null) {
                recordingStatus.put("configuredMode", rmm.getCurrentMode().name());
                recordingStatus.put("isRecording", pipeline != null && pipeline.isRecording());
                recordingStatus.put("pipelineRunning", pipeline != null && pipeline.isRunning());
                recordingStatus.put("gear", com.overdrive.app.recording.RecordingModeManager.gearToString(rmm.getCurrentGear()));
                recordingStatus.put("accOn", rmm.isAccOn());
                // modeActive distinguishes "user picked CONTINUOUS, recording
                // IS happening" from "user picked CONTINUOUS but activation
                // failed silently and is waiting on the 30s resync retry."
                // Without this, the UI can't tell a stuck activation from a
                // normal cold-start delay.
                recordingStatus.put("modeActive", rmm.isModeActive());
                // wedged: modeActive is true (we think we're recording) but the
                // encoder is structurally stuck — nothing is being written. Lets
                // the status overlay / web card paint the RED fault state instead
                // of a false GREEN "recording" during a stuck activation. Always
                // false for PROXIMITY_GUARD and for a healthy/deferred recorder.
                recordingStatus.put("wedged", rmm.isRecordingWedged());
                // Diagnostic: number of consecutive GearMonitor.start() failures
                // from the resync ticker. 0 = healthy; positive = HAL flaky.
                int gmRetries = rmm.getGearMonitorRetryFailures();
                if (gmRetries > 0) {
                    recordingStatus.put("gearMonitorRetryFailures", gmRetries);
                }
            } else {
                recordingStatus.put("configuredMode", "UNKNOWN");
                recordingStatus.put("isRecording", false);
                recordingStatus.put("pipelineRunning", false);
                recordingStatus.put("modeActive", false);
            }
            // Camera-view state, so the status overlay can RECONCILE its floating ✕ rather
            // than relying solely on the daemon's edge broadcast — an `am broadcast` is
            // dropped if the overlay service isn't up (or lacked overlay permission) at
            // that instant, and nothing re-sends it, leaving a rendering view with no
            // on-screen way to close it. Emitted OUTSIDE the rmm branch: the camview lane
            // is owned by the pipeline, not by RecordingModeManager, so gating on rmm
            // would silently disable the self-heal whenever rmm is unavailable — exactly
            // the degraded case where it matters most. Two volatile field reads, no lock.
            if (pipeline != null) {
                // The clip being written, for the dashboard's clip timer. Elapsed is computed here
                // so the browser never compares its clock with the head unit's.
                com.overdrive.app.surveillance.HardwareEventRecorderGpu clipEncoder = pipeline.getEncoder();
                long clipStartWallMs = clipEncoder != null ? clipEncoder.getSegmentStartWallMs() : 0;
                if (clipStartWallMs > 0 && pipeline.isRecording()) {
                    JSONObject clip = new JSONObject();
                    clip.put("elapsedMs", Math.max(0, System.currentTimeMillis() - clipStartWallMs));
                    clip.put("durationMs", clipEncoder.getSegmentDurationMs());
                    clip.put("rotationPending", clipEncoder.isSegmentRotationPending());
                    clip.put("audio", clipEncoder.isAudioMuxingActive());
                    clip.put("layout", pipeline.getActiveRecordingLayout() == 1 ? "dashcam" : "standard");
                    clip.put("kind", pipeline.isSurveillanceMode() ? "SURVEILLANCE"
                            : rmm != null ? rmm.getCurrentMode().name() : "UNKNOWN");
                    recordingStatus.put("clip", clip);
                }
                recordingStatus.put("camViewActive", pipeline.isCamViewActive());
                recordingStatus.put("camViewTarget", pipeline.getCamViewTargetString());
                // Blind-spot card state, so the overlay can RECONCILE its floating ✕ from
                // the poll when a daemon edge broadcast is dropped — same self-heal the
                // camView fields above provide. "bsCardShowing" is the composite predicate
                // (BS program owns the lane AND the layer is shown), NOT bare visibility:
                // the layer is shared with camview, so gating on visibility alone would
                // reconcile the BS ✕ over a camera view. Target pairs with it so the
                // overlay can suppress the ✕ on the cluster (a display it can't overlay).
                // ✕-selection labels as ONE consistent snapshot (single laneProgram
                // read inside getCloseLabels). Two separate getter calls could
                // straddle an arbiter program change and emit false/false with the
                // blind-spot card still visible — labels that CLAIM coherence while
                // lying, which the overlay would then act on (wrong camera ✕).
                // laneTransitioning is the daemon's honest incoherence signal for the
                // ≤250ms transition window; the overlay skips adopting the ✕ flags
                // from a response carrying it, instead of trusting edge-broadcast
                // timing to win.
                com.overdrive.app.surveillance.GpuSurveillancePipeline.CloseLabels closeLabels =
                        pipeline.getCloseLabels();
                recordingStatus.put("bsCardShowing", closeLabels.bsCardShowing);
                recordingStatus.put("bsCardTarget", pipeline.getBsTargetString());
                recordingStatus.put("laneTransitioning", closeLabels.laneTransitioning);
                // On-screen rect of whichever program owns the lane, so the overlay can
                // place its floating ✕ CLEAR of the card. The card's SurfaceControl layer
                // sits above every app window, so a ✕ that overlaps it is composited
                // underneath and invisible. Absent when no geometry is resolved yet — the
                // overlay then falls back to its fixed corner.
                //
                // HEAD-UNIT ONLY. A cluster rect is in the 1920×720 cluster panel's space,
                // and the overlay can't draw on that display (it suppresses the ✕ there), so
                // publishing one would only leave wrong-space coordinates cached for a later
                // head-unit show to position against. The cluster gate lives INSIDE
                // getLaneGeomRect, keyed to the rect's true owner: a pre-gate on
                // bsTarget here suppressed the rect during a cluster→head-unit camview
                // transition (bsTarget lags camViewTarget until the arbiter tick),
                // feeding the overlay a null that cleared the fresh show-edge rect.
                int[] laneRect = pipeline.getLaneGeomRect();
                if (laneRect != null) {
                    org.json.JSONObject lr = new org.json.JSONObject();
                    lr.put("x", laneRect[0]); lr.put("y", laneRect[1]);
                    lr.put("w", laneRect[2]); lr.put("h", laneRect[3]);
                    recordingStatus.put("laneRect", lr);
                }
            }
            status.put("recordingStatus", recordingStatus);
        } catch (Exception e) {
            // Recording status not available
        }
        // Whether OverDrive steps back now (BYD's camera view, the ACC-on start-up), for an app process that missed
        // the daemon's broadcast (PriorityClient).
        JSONObject priority = com.overdrive.app.priority.ReversePriority.status();
        if (priority != null) status.put(com.overdrive.app.priority.PriorityWord.STATUS_KEY, priority);

        // Instant-replay lifecycle (for the status overlay's clip segment).
        // Poll catch-up channel for the daemon's REPLAY_STATE broadcast:
        // {configured, state: idle|recording|saved|failed, stateAgeMs}.
        // Cheap by contract (see ManualClipService.statusJson) and absent on
        // failure so older clients see no shape change.
        try {
            status.put("replay",
                    com.overdrive.app.recording.ManualClipService.getInstance().statusJson());
        } catch (Exception e) {
            // Replay status not available
        }

        // Trip analytics status (for status overlay)
        try {
            JSONObject tripStatus = new JSONObject();
            com.overdrive.app.trips.TripAnalyticsManager tam = CameraDaemon.getTripAnalyticsManager();
            if (tam != null) {
                tripStatus.put("enabled", tam.isEnabled());
                tripStatus.put("tripActive", tam.isTripActive());
                com.overdrive.app.trips.TripRecord activeTrip = tam.getActiveTrip();
                if (activeTrip != null) {
                    tripStatus.put("tripStartTime", activeTrip.startTime);
                    tripStatus.put("tripDurationSec", (System.currentTimeMillis() - activeTrip.startTime) / 1000);
                }
            } else {
                tripStatus.put("enabled", false);
                tripStatus.put("tripActive", false);
            }
            status.put("tripStatus", tripStatus);
        } catch (Exception e) {
            // Trip status not available
        }
        
        // Wireless charging pads (for the home's pad chip): raw per-pad states, absent when unavailable.
        try {
            com.overdrive.app.byd.BydVehicleData data =
                    com.overdrive.app.byd.BydDataCollector.getInstance().getData();
            if (data != null) {
                JSONObject wireless = new JSONObject();
                if (data.wirelessChargingLeftState != com.overdrive.app.byd.BydVehicleData.UNAVAILABLE)
                    wireless.put("left", data.wirelessChargingLeftState);
                if (data.wirelessChargingRightState != com.overdrive.app.byd.BydVehicleData.UNAVAILABLE)
                    wireless.put("right", data.wirelessChargingRightState);
                if (wireless.length() > 0) status.put("wirelessPads", wireless);
            }
        } catch (Exception e) {
            // Wireless pad state not available
        }

        // Trip Briefing offer, only while one is pending; "soon" while one is being prepared (in-memory reads)
        try {
            com.overdrive.app.briefing.daemon.TripBriefingService briefing =
                    com.overdrive.app.briefing.daemon.TripBriefingService.get();
            // Only {id, expiresAt}: /status needs no session, the offer itself is read from /api/briefing/offer.
            JSONObject tripBriefing = briefing.pendingOfferMarker();
            if (tripBriefing != null) status.put("tripBriefing", tripBriefing);
            if (tripBriefing != null && briefing.movingNow()) status.put("tripBriefingMoving", true);
            if (tripBriefing != null) {
                String gear = briefing.gearNow();
                if (gear != null) status.put("tripBriefingGear", gear);
                double kmh = briefing.speedKmhNow();
                if (!Double.isNaN(kmh) && !Double.isInfinite(kmh)) status.put("tripBriefingKmh", Math.round(kmh));
            }
            if (briefing.preparingOffer()) status.put("tripBriefingSoon", true);
            if (briefing.syncWanted()) status.put("tripBriefingSync", true);
        } catch (Throwable t) {
            // Trip briefing not available
        }
    }

    static boolean resolveChargingPlugged(
            boolean charging,
            com.overdrive.app.monitor.ChargingStateData.ChargingStatus status,
            int gunState,
            boolean vtolCharging) {
        return com.overdrive.app.charging.ChargingApiHandler.resolvePlugged(
                charging, status, gunState, vtolCharging);
    }

    static boolean resolveChargingActive(
            boolean fusedCharging, boolean taperCharging,
            com.overdrive.app.monitor.ChargingStateData.ChargingStatus status,
            int gunState, boolean vtolCharging) {
        if (gunState == 1 || gunState == 5 || vtolCharging
                || status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.DISCHARGING) {
            return false;
        }
        if (status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.READY
                || status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.FINISHED
                || status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.TERMINATED
                || status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.TIMEOUT
                || status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.ERROR) {
            return status
                    == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.FINISHED
                    && taperCharging;
        }
        return fusedCharging;
    }

    static boolean resolveChargingFull(
            com.overdrive.app.monitor.ChargingStateData.ChargingStatus status,
            boolean taperCharging, int gunState, boolean vtolCharging) {
        if (gunState == 1 || gunState == 5
                || vtolCharging || taperCharging
                || status == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.DISCHARGING) {
            return false;
        }
        return status
                == com.overdrive.app.monitor.ChargingStateData.ChargingStatus.FINISHED;
    }

    static JSONObject buildIdleChargingStatus() {
        JSONObject charging = new JSONObject();
        try {
            charging.put("stateName", "Unavailable");
            charging.put("status", "UNKNOWN");
            charging.put("chargingPowerKW", 0);
            charging.put("isDischarging", false);
            charging.put("isError", false);
            charging.put("isEstimated", false);
            charging.put("powerSource", "none");
            charging.put("powerObservedAtMs", 0);
            charging.put("powerQuality",
                    com.overdrive.app.monitor.ChargingStateData
                            .PowerQuality.UNKNOWN.name());
            charging.put("powerConfidence", 0);
            charging.put("charging", false);
            charging.put("plugged", false);
            charging.put("full", false);
            charging.put("fault", false);
            charging.put("powerKw", 0);
        } catch (Exception ignored) {}
        return charging;
    }

    /**
     * Block briefly until BydDataCollector reports initialized, so the very
     * first /status request after boot doesn't return a shell with every
     * vehicle field omitted. The collector typically finishes inside ~600 ms
     * but cold-boot binders can stretch beyond a second; we cap the wait so
     * a permanently-broken collector still returns a response.
     *
     * @return true if the collector is initialized when this returns,
     *         false if the wait timed out (caller still emits status, just
     *         with vehicle fields absent and vehicleDataReady=false).
     */
    private boolean waitForVehicleDataReady(long maxWaitMs) {
        try {
            com.overdrive.app.byd.BydDataCollector collector =
                com.overdrive.app.byd.BydDataCollector.getInstance();
            if (collector.isInitialized()) {
                return true;
            }
            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
                if (collector.isInitialized()) {
                    return true;
                }
            }
            return false;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Serves static files from WEB_ROOT with streaming for large files.
     */
    private boolean serveStaticFile(OutputStream out, String relativePath) {
        return serveStaticFile(out, relativePath, null);
    }

    /** The PWA manifest with the install dialog's name and description in the app language. */
    private boolean serveManifest(OutputStream out) throws Exception {
        if ("en".equals(LocaleManager.get()) || !Messages.hasOwnTranslation("pwa.name")) {
            return serveStaticFile(out, "local/manifest.json");
        }
        byte[] body;
        try {
            File file = new File(WEB_ROOT, "local/manifest.json");
            JSONObject manifest = new JSONObject(new String(
                    java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8));
            manifest.put("name", Messages.get("pwa.name"));
            manifest.put("description", Messages.get("pwa.description"));
            body = manifest.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            CameraDaemon.log("Localized manifest failed: " + e.getMessage());
            return serveStaticFile(out, "local/manifest.json");
        }
        HttpResponse.sendBinaryNoStore(out, getContentType("manifest.json"), body, null);
        return true;
    }

    private boolean serveStaticFile(OutputStream out, String relativePath, String ifNoneMatch) {
        if (relativePath.contains("..")) {
            return false;
        }

        // Catalogs are versioned with the APK. Prefer the bundled bytes over
        // /data/local/tmp so a stale extraction from the previous app version
        // can never hide a new or corrected translation.
        if (relativePath.startsWith("i18n/")
                && relativePath.endsWith(".json")
                && serveAssetFallback(out, relativePath, ifNoneMatch)) {
            return true;
        }

        File file = new File(WEB_ROOT, relativePath);
        if (!file.exists() || !file.isFile()) {
            // Fall back to the persistent models cache for GLBs that were downloaded
            // at runtime. The bundled default (seal.glb) lives in WEB_ROOT; everything
            // else is fetched on demand into ModelsApiHandler.MODELS_DIR.
            if (relativePath.startsWith("shared/models/") && relativePath.endsWith(".glb")) {
                String fileName = relativePath.substring("shared/models/".length());
                File cached = ModelsApiHandler.cachedModelFile(fileName);
                if (cached != null) {
                    file = cached;
                } else {
                    return serveAssetFallback(out, relativePath, ifNoneMatch);
                }
            } else {
                return serveAssetFallback(out, relativePath, ifNoneMatch);
            }
        }
        
        try (FileInputStream fis = new FileInputStream(file)) {
            String contentType = getContentType(relativePath);
            
            // HTML pages must always revalidate so the user gets the latest UI logic.
            // The service worker and PWA manifest also need to bypass cache —
            // a stuck-cached SW means the user can't pick up notification fixes
            // without a manual unregister.
            //
            // Other static assets (JS/CSS/fonts/images) ship inside the APK, so they only
            // change on an app update — but they DO change then, and the old policy
            // ("public, max-age=86400", no validator) meant the browser could not find that
            // out for a day, which is what made a freshly-deployed /shared/app-shell.js
            // appear only intermittently.
            //
            // The ETag below only helps EXTERNAL clients. The in-app WebView proxies every
            // 127.0.0.1:8080 request through WebViewFragment.shouldInterceptRequest, which
            // strips If-None-Match (a 304 there returns to WebView as an empty 200 and breaks
            // <video>) — so in-app there is no 304 to soften a short max-age, and every expiry
            // re-downloads the full body. 1h is the compromise: it bounds that re-download to
            // hourly instead of the 5 minutes an aggressive revalidation window cost, while
            // cutting the stale-after-update window from a day to an hour. Use a ?v= bump when
            // an asset change has to land immediately in-app.
            String cacheControl;
            String fileName = new File(relativePath).getName();
            if (relativePath.endsWith(".html")
                    || fileName.equals("sw.js")
                    || fileName.equals("manifest.json")) {
                cacheControl = "no-store, no-cache, must-revalidate, max-age=0";
            } else {
                cacheControl = "public, max-age=3600, must-revalidate";
            }

            // Validator over (mtime, size). Both change when the APK reinstalls an asset,
            // and neither requires reading the file to compute.
            String etag = "\"" + Long.toHexString(file.lastModified())
                    + "-" + Long.toHexString(file.length()) + "\"";
            if (ifNoneMatch != null && etag.equals(ifNoneMatch.trim())) {
                out.write(("HTTP/1.1 304 Not Modified\r\n"
                        + "ETag: " + etag + "\r\n"
                        + "Cache-Control: " + cacheControl + "\r\n"
                        + "Connection: close\r\n\r\n").getBytes());
                out.flush();
                return true;
            }

            StringBuilder headers = new StringBuilder();
            headers.append("HTTP/1.1 200 OK\r\n")
                   .append("Content-Type: ").append(contentType).append("\r\n")
                   .append("Content-Length: ").append(file.length()).append("\r\n")
                   .append("ETag: ").append(etag).append("\r\n")
                   .append("Cache-Control: ").append(cacheControl).append("\r\n")
                   // SECURITY (run-2 fix): CSP + XFO on every static response;
                   // HTML pages get the full policy, other assets get nosniff/XFO.
                   .append(relativePath.endsWith(".html")
                           ? HttpResponse.SECURITY_HEADERS
                           : "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n");
            if (relativePath.endsWith(".html")) {
                headers.append("Pragma: no-cache\r\n")
                       .append("Expires: 0\r\n");
            }
            headers.append("Connection: close\r\n\r\n");
            out.write(headers.toString().getBytes());
            
            // Stream in 16KB chunks
            byte[] buffer = new byte[16384];
            int count;
            while ((count = fis.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
            out.flush();
            
            CameraDaemon.log("Served static: " + relativePath + " (" + file.length() + " bytes)");
            return true;
            
        } catch (Exception e) {
            CameraDaemon.log("Static file error: " + relativePath + " - " + e.getMessage());
            return false;
        }
    }

    /**
     * Stable validator for APK assets. Hashing the contents avoids treating a
     * same-length translation edit as unchanged across app versions.
     */
    static String assetContentEtag(byte[] data) {
        return AssetCatalogCache.contentEtag(data);
    }

    /**
     * APK asset fallback for web catalogs. Phone installs may not be able to
     * create /data/local/tmp/web, and a running daemon may still have files
     * extracted by an older app version.
     */
    private boolean serveAssetFallback(OutputStream out, String relativePath, String ifNoneMatch) {
        if (relativePath == null
                || !relativePath.startsWith("i18n/")
                || !relativePath.endsWith(".json")) {
            return false;
        }
        String file = relativePath.substring("i18n/".length());
        String requested = file.substring(0, file.length() - ".json".length());
        if (!LocaleManager.isSupported(requested)) return false;

        android.content.Context context =
                com.overdrive.app.daemon.DaemonBootstrap.getContext();
        AssetManager assets = context == null ? null : context.getAssets();
        if (assets == null) return false;
        try {
            AssetCatalogCache.Entry catalog = assetCatalogs.get(assets, requested,
                    () -> assets.open("web/i18n/" + requested + ".json"));
            String cacheControl = "public, max-age=3600, must-revalidate";
            String etag = catalog.etag;
            if (ifNoneMatch != null && etag.equals(ifNoneMatch.trim())) {
                out.write(("HTTP/1.1 304 Not Modified\r\n"
                        + "ETag: " + etag + "\r\n"
                        + "Cache-Control: " + cacheControl + "\r\n"
                        + "Connection: close\r\n\r\n").getBytes("UTF-8"));
                out.flush();
                return true;
            }
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + catalog.length() + "\r\n"
                    + "ETag: " + etag + "\r\n"
                    + "Cache-Control: " + cacheControl + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes("UTF-8"));
            catalog.writeTo(out);
            out.flush();
            return true;
        } catch (Exception e) {
            CameraDaemon.log("Asset catalog error: " + relativePath
                    + " - " + e.getMessage());
            return false;
        }
    }
    
    private static java.util.Map<String, String> glassFonts() {
        java.util.Map<String, String> fonts = new java.util.HashMap<>();
        fonts.put("shared/fonts/barlow-500.ttf", "glass/barlow-500.ttf");
        fonts.put("shared/fonts/barlow-600.ttf", "glass/barlow-600.ttf");
        fonts.put("shared/fonts/barlow-700.ttf", "glass/barlow-700.ttf");
        return java.util.Collections.unmodifiableMap(fonts);
    }

    /**
     * One {@link #GLASS_FONTS} asset, read only: font/ttf, cached for a year (the page's ?v= moves with
     * the files), with a content validator and the other static assets' security headers. Not retained:
     * a browser fetches each face once.
     */
    private boolean serveGlassFont(OutputStream out, String asset, boolean headOnly, String ifNoneMatch) {
        android.content.Context context =
                com.overdrive.app.daemon.DaemonBootstrap.getContext();
        AssetManager assets = context == null ? null : context.getAssets();
        if (assets == null) return false;
        try {
            byte[] data;
            try (InputStream in = assets.open(asset)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream(128 * 1024);
                byte[] buffer = new byte[16384];
                int count;
                while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
                data = bytes.toByteArray();
            }
            String etag = assetContentEtag(data);
            String cacheControl = "public, max-age=31536000, immutable";
            if (ifNoneMatch != null && etag.equals(ifNoneMatch.trim())) {
                out.write(("HTTP/1.1 304 Not Modified\r\n"
                        + "ETag: " + etag + "\r\n"
                        + "Cache-Control: " + cacheControl + "\r\n"
                        + "Connection: close\r\n\r\n").getBytes("UTF-8"));
                out.flush();
                return true;
            }
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: font/ttf\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "ETag: " + etag + "\r\n"
                    + "Cache-Control: " + cacheControl + "\r\n"
                    + "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n"
                    + "Connection: close\r\n\r\n").getBytes("UTF-8"));
            if (!headOnly) out.write(data);
            out.flush();
            CameraDaemon.log("Served glass font: " + asset + " (" + data.length + " bytes)");
            return true;
        } catch (Exception e) {
            CameraDaemon.log("Glass font error: " + asset + " - " + e.getMessage());
            return false;
        }
    }

    private String getContentType(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".wasm")) return "application/wasm";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".webp")) return "image/webp";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".ico")) return "image/x-icon";
        if (path.endsWith(".glb")) return "model/gltf-binary";
        if (path.endsWith(".gltf")) return "model/gltf+json";
        return "application/octet-stream";
    }

    // ==================== WEBSOCKET STREAMING ====================
    
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    
    /**
     * Handles WebSocket upgrade on /ws path for single-port streaming.
     *
     * @param tunnelRelayed the request carried reverse-proxy fingerprints
     *        (X-Forwarded-*, Cf-*, Tailscale-*, PROXY protocol): the viewer is
     *        behind a tunnel agent, so the sender uses smaller socket buffers
     */
    private void handleWebSocketUpgrade(
            Socket client, String websocketKey, boolean broadwayDecoder,
            boolean tunnelRelayed) {
        try {
            CameraDaemon.log("WebSocket upgrade requested");
            
            String acceptKey = computeWebSocketAccept(websocketKey);
            
            OutputStream out = client.getOutputStream();
            String response = "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: " + acceptKey + "\r\n\r\n";
            out.write(response.getBytes());
            out.flush();
            
            DebugTrace.httpStream(true);
            CameraDaemon.log("WebSocket handshake complete"
                    + (tunnelRelayed ? " (tunnel-relayed viewer)" : ""));
            streamH264ToWebSocket(client, broadwayDecoder, tunnelRelayed);
            
        } catch (Exception e) {
            CameraDaemon.log("WebSocket upgrade error: " + e.getMessage());
        }
    }
    
    private String computeWebSocketAccept(String key) throws Exception {
        String concat = key + WS_MAGIC;
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] hash = sha1.digest(concat.getBytes("UTF-8"));
        return Base64.encodeToString(hash, Base64.NO_WRAP);
    }

    /**
     * SOTA: Streams H.264 frames over WebSocket with zero-restart attach.
     *
     * Instead of force-restarting the encoder on every client connect (which causes
     * a 700ms gap and corrupt first frames), we:
     * 1. Reuse the existing encoder if streaming is already enabled
     * 2. Request an IDR keyframe via MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME
     * 3. Send cached SPS/PPS immediately so the decoder can initialize
     * 4. Wait for the IDR to arrive before sending P-frames
     *
     * This gives instant stream start with no encoder restart, no frame corruption,
     * and no broken pipe from the client timing out during restart.
     *
     * Congestion: frames go through {@link StreamFrameDropPolicy}, which never
     * drops an IDR on its own and, once the viewer falls behind, discards
     * whole GOPs until the next keyframe instead of leaving reference-broken
     * P-frames in the stream. Encoder restarts (quality change from another
     * viewer) are survived on the same socket: the retiring encoder posts a
     * sentinel through {@code StreamCallback.onStreamRetired()} and the loop
     * re-attaches to the replacement encoder (see {@link #reattachAfterRetire}).
     */
    private void streamH264ToWebSocket(Socket client, boolean broadwayDecoder,
                                       boolean tunnelRelayed) {
        CameraDaemon.log("Starting H.264 WebSocket stream");
        final long cameraStartEpoch = CameraDaemon.captureCameraStartEpoch();
        
        final StreamFrameDropPolicy frameQueue = new StreamFrameDropPolicy();
        final boolean[] running = {true};
        
        try {
            client.setSoTimeout(0);
            client.setTcpNoDelay(true);
            // Tunnel-relayed viewers get smaller buffers: bytes parked in the
            // kernel send buffer and the BufferedOutputStream are invisible to
            // the drop policy (it only sees the queue), so a large local
            // backlog turns into extra end-to-end latency the policy cannot
            // trim. The loopback agent (cloudflared/zrok/tailscaled) buffers
            // beyond this anyway. LAN/in-car sockets keep the original sizes.
            client.setSendBufferSize(tunnelRelayed ? 64 * 1024 : 256 * 1024);
            final OutputStream out = new java.io.BufferedOutputStream(
                client.getOutputStream(), tunnelRelayed ? 32 * 1024 : 128 * 1024);
            
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline = CameraDaemon.getGpuPipeline();
            if (pipeline == null) {
                CameraDaemon.log("WS: Pipeline not available");
                sendWebSocketClose(out, 1011, "Pipeline not available");
                return;
            }
            
            // Auto-start pipeline if needed
            if (!pipeline.isRunning()) {
                CameraDaemon.log("WS: Auto-starting pipeline");
                // The socket can disappear, or stream initialization can fail,
                // after the camera has started but before WebSocketStreamServer
                // owns the lifecycle. Arm the same generation-pinned,
                // exhaustive owner audit used by the HTTP Live View paths so
                // that partial startup cannot strand a legacy camera/GPU lane.
                StreamingApiHandler.armLiveViewOrphanWatchdog(pipeline);
                pipeline.start(false, cameraStartEpoch);
                Thread.sleep(500);
            }
            
            final boolean diLink5 =
                    com.overdrive.app.camera.dilink5.DiLink5Platform.isEnabled();
            final boolean diLink5Broadway = diLink5 && broadwayDecoder;
            GpuPipelineConfig.StreamingQuality q =
                    StreamingApiHandler.effectiveStreamingQuality(broadwayDecoder);
            
            // SOTA: Reuse existing encoder if streaming is already enabled at same quality.
            // Only restart if not enabled or quality changed.
            boolean needsRestart = !pipeline.isStreamingEnabled();
            
            // Check if quality changed — need restart for new resolution
            if (!needsRestart && pipeline.isStreamingEnabled()) {
                HardwareEventRecorderGpu existingEncoder = pipeline.getStreamEncoder();
                if (existingEncoder != null) {
                    // Compare current encoder resolution with requested quality
                    com.overdrive.app.streaming.GpuStreamScaler scaler = pipeline.getStreamScaler();
                    if (scaler != null) {
                        int currentWidth = scaler.getWidth();
                        int currentHeight = scaler.getHeight();
                        int expectedHeight = q.height;
                        if (diLink5) {
                            expectedHeight = com.overdrive.app.camera.PassiveApaGeometry
                                    .heightForWidth(q.width);
                        }
                        boolean profileChanged =
                                currentWidth != q.width || currentHeight != expectedHeight;
                        if (diLink5Broadway) {
                            profileChanged = profileChanged
                                    || existingEncoder.getFps() != q.fps
                                    || existingEncoder.getBitrate() != q.bitrate;
                        } else if (!diLink5) {
                            // Smooth/Max/Ultra share 1280x960: compare the requested fps and bitrate too.
                            int requestedFps = pipeline.getRequestedStreamFps();
                            int requestedBitrate = pipeline.getRequestedStreamBitrate();
                            if (requestedFps > 0 && requestedBitrate > 0) {
                                profileChanged = profileChanged
                                        || requestedFps != q.fps
                                        || requestedBitrate != q.bitrate;
                            }
                        }
                        if (profileChanged) {
                            CameraDaemon.log("WS: Quality changed ("
                                + currentWidth + "x" + currentHeight
                                + "@" + existingEncoder.getFps()
                                + " → " + q.width + "x" + expectedHeight
                                + "@" + q.fps + ") — restarting encoder");
                            needsRestart = true;
                            pipeline.disableStreaming();
                            Thread.sleep(200);
                        }
                    }
                }
            }
            
            if (needsRestart) {
                CameraDaemon.log("WS: Enabling streaming - " + q.displayName);
                pipeline.enableStreaming(q.width, q.height, q.fps, q.bitrate);
                Thread.sleep(500);
            } else {
                CameraDaemon.log("WS: Reusing existing stream encoder (no restart)");
            }

            // Read intent only after a fresh scaler is ready. A user can
            // select Front/All while this reconnect waits for initialization;
            // a pre-restart DVR snapshot must not override that newer choice.
            int savedViewMode = StreamingApiHandler.getLastDesiredViewMode();
            if (savedViewMode < 0) {
                int scalerView = pipeline.getStreamViewMode();
                savedViewMode = scalerView >= 0 ? scalerView : 0;
            }
            
            // Apply the saved view mode — EXCEPT view 6 (OEM Dashcam), which must wait
            // until the OEM re-route below actually succeeds. Setting uViewMode=6 while
            // uOemActive is still 0 makes the shader fall through its OEM early-return
            // into the AVM mosaic branch — the "DVR view shows the 4-pano mosaic" bug
            // described in the block below. For view 6 we leave the scaler on its
            // previous view until the bind lands, then set it in the routed branch.
            if (savedViewMode > 0 && savedViewMode != 6 && savedViewMode != 9) {
                pipeline.setStreamViewMode(savedViewMode);
                CameraDaemon.log("WS: View mode " + savedViewMode);
            }

            // View 6 = OEM Dashcam. The HTTP /api/stream/view/6 path attaches
            // the OEM encoder as the WS stream source via
            // attachExternalStreamCallback. But after an idle-shutdown +
            // reconnect (mobile browser is most common: backgrounding the
            // tab kills the WS, idle timer disables streaming, scaler is
            // freshly built on this WS open), the new scaler has NO OEM binding.
            // HISTORICALLY the block above set uViewMode=6 unconditionally, so with
            // uOemActive==0 the shader fell through its OEM early-return into the
            // legacy 4-pano mosaic branch (uApaMode>1.5 catches it via the else-if
            // chain) — symptom: DVR view showed the 4-pano mosaic instead of the OEM
            // dashcam. The view-6 set is deferred until the OEM producer has
            // published its first transform, so the scaler only enters the OEM
            // branch with a valid frame; until then it keeps the prior view.
            // Re-route here so the WS source switches back to the OEM
            // encoder if the user's saved view is 6.
            if (savedViewMode == 6) {
                boolean rerouted = false;
                boolean viewActivated = false;
                if (StreamingApiHandler.getLastDesiredViewMode() == 6) {
                    rerouted = CameraDaemon.routeStreamToOemDashcam();
                    if (StreamingApiHandler.getLastDesiredViewMode() == 6) {
                        viewActivated = rerouted && pipeline.activateOemStreamViewWhenReady();
                    }
                }
                // A newer HTTP selection may have arrived while OEM was
                // binding. Undo the source bind before the first OEM frame
                // can promote this stale reconnect back to view 6.
                if (StreamingApiHandler.getLastDesiredViewMode() != 6) {
                    int latestViewMode = StreamingApiHandler.getLastDesiredViewMode();
                    pipeline.reattachOwnStreamCallback();
                    if (latestViewMode >= 0) {
                        pipeline.setStreamViewMode(latestViewMode);
                    }
                    rerouted = false;
                    viewActivated = false;
                }
                CameraDaemon.log("WS: View 6 OEM re-route "
                    + (rerouted ? (viewActivated ? "ok" : "waiting for first OEM frame")
                        : "skipped (OEM not ready)"));
                if (viewActivated) {
                    CameraDaemon.log("WS: View mode 6 (OEM Dashcam)");
                }
                // OEM not ready (cold-boot first-WS-open race) — kick the
                // lifecycle so it warms up; the next WS reconnect /
                // /api/stream/view/6 poll will catch the route.
                if (!rerouted) {
                    try {
                        com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
                    } catch (Throwable ignored) {}
                }
            }
            
            // Combined view 9 keeps the pano encoder as the WebSocket source,
            // but must rebind the OEM camera as the scaler's secondary texture
            // after a fresh stream scaler is created on reconnect.
            if (savedViewMode == 9
                    && StreamingApiHandler.getLastDesiredViewMode() == 9) {
                try {
                    org.json.JSONObject cameraCfg =
                        com.overdrive.app.config.UnifiedConfigManager.loadConfig()
                            .optJSONObject("camera");
                    com.overdrive.app.camera.OemDashcamPipeline oem =
                        CameraDaemon.getOemDashcamPipeline();
                    boolean supported = cameraCfg != null
                        && cameraCfg.optInt("concurrentAvmSupported", -1) == 1;
                    boolean rebound = supported && oem != null
                        && oem.isRouteReady()
                        && pipeline.activateCombinedViewIfDesired(oem);
                    if (rebound) {
                        CameraDaemon.log("WS: Restored combined AVM + DVR view");
                    } else {
                        // Preserve the latest selection. In particular, never
                        // replace a concurrent 9 -> 6 request with view 0.
                        // As view 6: let the lifecycle worker start and rebind the DVR.
                        CameraDaemon.log("WS: Combined view not yet available; preserving view intent");
                        if (supported) {
                            com.overdrive.app.server.OemDashcamApiHandler.scheduleLifecycleRecalc();
                        }
                    }
                } catch (Throwable t) {
                    CameraDaemon.log("WS: Combined view restore failed (intent preserved): " + t.getMessage());
                }
            }

            // Stream callback with congestion control
            final java.util.concurrent.atomic.AtomicBoolean headersReceived =
                new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicBoolean gotKeyframe =
                new java.util.concurrent.atomic.AtomicBoolean(false);
            // The encoder this viewer is attached to; replaced on re-attach.
            // Read from the drain thread when a skip wants a sync frame.
            final java.util.concurrent.atomic.AtomicReference<HardwareEventRecorderGpu>
                attachedEncoder = new java.util.concurrent.atomic.AtomicReference<>();
            HardwareEventRecorderGpu.StreamCallback callback = new HardwareEventRecorderGpu.StreamCallback() {
                @Override
                public void onSpsPps(ByteBuffer sps, ByteBuffer pps) {
                    int spsSize = sps.remaining();
                    int ppsSize = pps.remaining();
                    byte[] combined = new byte[spsSize + ppsSize];
                    sps.get(combined, 0, spsSize);
                    pps.get(combined, spsSize, ppsSize);
                    // Never lost: if the queue is full right now the policy
                    // re-sends it before the IDR that resumes delivery.
                    frameQueue.offerConfig(combined);
                    gotKeyframe.set(false);
                    headersReceived.set(true);
                    CameraDaemon.log("WS: Queued SPS/PPS (" + combined.length + " bytes)");
                }
                
                @Override
                public void onH264Packet(ByteBuffer data, android.media.MediaCodec.BufferInfo info) {
                    boolean isKeyframe = (info.flags & android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    // Do not open the packet gate on SPS/PPS alone. A
                    // late-joining client must receive headers followed by a
                    // real IDR; otherwise the first P-frame references a
                    // picture it never decoded.
                    if (!headersReceived.get() || !gotKeyframe.get()) {
                        if (!headersReceived.get() || !isKeyframe) return;
                        gotKeyframe.set(true);
                    }
                    
                    // Runs on the encoder drain thread: everything here is
                    // non-blocking. Admission precedes the copy, and the queue
                    // owns the pooled payload until the sender finishes.
                    if (!frameQueue.offerVideo(data, info.offset, info.size, isKeyframe, info.presentationTimeUs)
                            && frameQueue.consumeSyncFrameRequest()) {
                        // Entered skip: ask for an IDR so the gap ends at the
                        // next possible frame rather than the next natural GOP.
                        // Rate-limited per encoder — other congested viewers
                        // asking at the same time share one keyframe.
                        HardwareEventRecorderGpu enc = attachedEncoder.get();
                        if (enc != null) enc.requestSyncFrameRateLimited();
                    }
                }

                @Override
                public void onStreamRetired() {
                    // Called under the encoder's callback lock by the thread
                    // disabling streaming: only hand the notice to our own
                    // send loop, which does the (slow) re-attach.
                    frameQueue.offerRetired();
                }
            };

            com.overdrive.app.surveillance.GpuSurveillancePipeline
                    .ExternalStreamClientSubscription subscription =
                pipeline.registerExternalStreamClient(callback);
            if (subscription == null) {
                CameraDaemon.log("WS: Stream encoder was retired during subscription");
                sendWebSocketClose(out, 1013, "Stream restarting");
                return;
            }
            HardwareEventRecorderGpu encoder = subscription.getEncoder();
            attachedEncoder.set(encoder);
            boolean idrRequested = encoder.requestSyncFrameRateLimited();
            CameraDaemon.log("WS: Stream callback registered; IDR keyframe "
                    + (idrRequested ? "requested" : "coalesced with one already forced"));
            
            long lastFrameTime = System.currentTimeMillis();
            int frameCount = 0;
            
            try {
                while (running[0] && !client.isClosed()) {
                    StreamFrameDropPolicy.Frame queued = frameQueue.poll(5, TimeUnit.SECONDS);
                    
                    if (queued != null && queued.isRetired()) {
                        // The encoder we were attached to is gone (quality
                        // change from another viewer, idle shutdown, stop).
                        // Previously this loop sat on an empty queue until the
                        // 60 s idle exit while the viewer showed a frozen
                        // "Live" picture. Re-attach to the replacement encoder
                        // on the same socket; its SPS/PPS arrive on attach and
                        // the client's SPS-change path reconfigures.
                        CameraDaemon.log("WS: Stream encoder retired — re-attaching on the same socket");
                        com.overdrive.app.surveillance.GpuSurveillancePipeline
                                .ExternalStreamClientSubscription next =
                            reattachAfterRetire(pipeline, callback, headersReceived, gotKeyframe,
                                    frameQueue, attachedEncoder);
                        if (next == null) {
                            CameraDaemon.log("WS: No stream encoder came back within "
                                    + REATTACH_TIMEOUT_MS + "ms — closing (1012) so the client reconnects");
                            sendWebSocketClose(out, 1012, "Stream restarting");
                            break;
                        }
                        subscription = next;
                        lastFrameTime = System.currentTimeMillis();
                        CameraDaemon.log("WS: Re-attached to the new stream encoder");
                        continue;
                    }
                    
                    if (queued != null) {
                        byte[] frame = queued.bytes;
                        try {
                            // Log first few frames for debugging
                            if (frameCount < 5) {
                                CameraDaemon.log("WS: Frame " + frameCount + " size=" + queued.length + " bytes");
                            }
                            sendWebSocketBinaryFrame(out, frame, queued.length);
                            lastFrameTime = System.currentTimeMillis();
                            frameCount++;
                            
                            if (frameCount % 300 == 0) {
                                CameraDaemon.log("WS: Sent " + frameCount + " frames");
                            }
                            // Congestion counters, rate-limited (first skip
                            // immediately, then at most every 10 s).
                            String dropSummary = frameQueue.drainSummary();
                            if (dropSummary != null) CameraDaemon.log(dropSummary);
                        } catch (java.net.SocketException e) {
                            CameraDaemon.log("WS: Client disconnected (" + e.getMessage() + ")");
                            break;
                        } catch (java.io.IOException e) {
                            CameraDaemon.log("WS: Write error (" + e.getMessage() + ")");
                            break;
                        } finally {
                            frameQueue.release(queued);
                        }
                    } else {
                        // No frame for 5 seconds — send ping to keep alive
                        try {
                            out.write(new byte[]{(byte)0x89, 0x00});
                            out.flush();
                        } catch (Exception e) {
                            CameraDaemon.log("WS: Ping failed, client gone");
                            break;
                        }
                        
                        if (System.currentTimeMillis() - lastFrameTime > 60000) {
                            CameraDaemon.log("WS: Idle timeout (60s) - closing");
                            break;
                        }
                    }
                }
            } finally {
                pipeline.unregisterExternalStreamClient(subscription);
            }
            CameraDaemon.log("WS: Stream ended (" + frameCount + " frames sent)");
            
        } catch (Exception e) {
            CameraDaemon.log("WS stream error: " + e.getMessage());
        } finally {
            try { client.close(); } catch (Exception e) {}
        }
    }

    /** Poll interval while waiting for the replacement stream encoder. */
    static final long REATTACH_RETRY_MS = 250L;
    /**
     * Give-up horizon for re-attach. A quality-change restart brings the new
     * encoder up ~700 ms after the old one is retired (200 ms settle + 500 ms
     * enable wait in this file); 3 s covers a slow restart while still turning
     * a pipeline stop into a prompt 1012 close instead of a 60 s freeze.
     */
    static final long REATTACH_TIMEOUT_MS = 3_000L;

    /**
     * After the attached encoder was retired, bind the same callback to its
     * replacement. Retries every {@link #REATTACH_RETRY_MS} for up to
     * {@link #REATTACH_TIMEOUT_MS}.
     *
     * <p>Gates are reset BEFORE registering: {@code registerExternalStreamClient}
     * synchronously delivers the new encoder's SPS/PPS through
     * {@code onSpsPps} if its format is already known, which must land on a
     * closed gate so the following IDR (requested here, rate-limited) is the
     * first picture the client sees from the new encoder.
     *
     * @return the new subscription, or {@code null} if no encoder came back
     */
    private static com.overdrive.app.surveillance.GpuSurveillancePipeline.ExternalStreamClientSubscription
            reattachAfterRetire(
                    com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline,
                    HardwareEventRecorderGpu.StreamCallback callback,
                    java.util.concurrent.atomic.AtomicBoolean headersReceived,
                    java.util.concurrent.atomic.AtomicBoolean gotKeyframe,
                    StreamFrameDropPolicy frameQueue,
                    java.util.concurrent.atomic.AtomicReference<HardwareEventRecorderGpu> attachedEncoder)
            throws InterruptedException {
        attachedEncoder.set(null);   // the retired encoder must not get IDR requests
        headersReceived.set(false);
        gotKeyframe.set(false);
        frameQueue.resetForReattach();
        final long deadlineNs = System.nanoTime() + REATTACH_TIMEOUT_MS * 1_000_000L;
        while (true) {
            com.overdrive.app.surveillance.GpuSurveillancePipeline.ExternalStreamClientSubscription next =
                pipeline.registerExternalStreamClient(callback);
            if (next != null) {
                attachedEncoder.set(next.getEncoder());
                next.getEncoder().requestSyncFrameRateLimited();
                return next;
            }
            if (System.nanoTime() - deadlineNs >= 0) return null;
            Thread.sleep(REATTACH_RETRY_MS);
        }
    }

    /**
     * SOTA: Send binary data as WebSocket frame(s) with fragmentation for large frames.
     * Frames larger than MAX_WS_FRAME_SIZE are split into continuation frames
     * to prevent TCP buffer overflow on constrained networks (BYD WiFi AP).
     */
    private static final int MAX_WS_FRAME_SIZE = 32768;  // 32KB per WebSocket frame
    
    private void sendWebSocketBinaryFrame(OutputStream out, byte[] data, int length) throws Exception {
        if (length <= MAX_WS_FRAME_SIZE) {
            // Small frame — send as single message
            sendWebSocketRawFrame(out, data, 0, length, 0x82, true);
        } else {
            // Large frame — fragment into continuation frames
            int offset = 0;
            boolean first = true;
            while (offset < length) {
                int chunkSize = Math.min(MAX_WS_FRAME_SIZE, length - offset);
                boolean last = (offset + chunkSize >= length);
                int opcode = first ? 0x02 : 0x00;  // binary for first, continuation for rest
                sendWebSocketRawFrame(out, data, offset, chunkSize, opcode, last);
                offset += chunkSize;
                first = false;
            }
        }
        out.flush();
    }
    
    private void sendWebSocketRawFrame(OutputStream out, byte[] data, int offset, int len, 
                                        int opcode, boolean fin) throws Exception {
        int firstByte = (fin ? 0x80 : 0x00) | opcode;
        out.write(firstByte);
        
        if (len <= 125) {
            out.write(len);
        } else if (len <= 65535) {
            out.write(126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; i--) {
                out.write((int) ((len >> (8 * i)) & 0xFF));
            }
        }
        
        out.write(data, offset, len);
    }
    
    private void sendWebSocketClose(OutputStream out, int code, String reason) {
        try {
            byte[] reasonBytes = reason.getBytes("UTF-8");
            int len = 2 + reasonBytes.length;
            
            out.write(0x88);  // FIN + close opcode
            out.write(len);
            out.write((code >> 8) & 0xFF);
            out.write(code & 0xFF);
            out.write(reasonBytes);
            out.flush();
        } catch (Exception e) {
            // Ignore
        }
    }
    
    // ==================== STATIC ACCESSORS (for backward compatibility) ====================
    
    /**
     * Loads persisted settings. Delegates to QualitySettingsApiHandler.
     */
    public static void loadPersistedSettings() {
        QualitySettingsApiHandler.loadPersistedSettings();
    }
    
    // Getters delegate to handlers
    public static String getRecordingQuality() { return QualitySettingsApiHandler.getRecordingQuality(); }
    public static String getStreamingQuality() { return StreamingApiHandler.getStreamingQuality(); }
    public static String getRecordingBitrate() { return QualitySettingsApiHandler.getRecordingBitrate(); }
    public static String getRecordingCodec() { return QualitySettingsApiHandler.getRecordingCodec(); }
    
    // Setters delegate to handlers
    public static void setRecordingQuality(String quality) { QualitySettingsApiHandler.setRecordingQuality(quality); }
    public static void setStreamingQuality(String quality) { StreamingApiHandler.setStreamingQuality(quality); }
    public static void setRecordingBitrate(String bitrate) { QualitySettingsApiHandler.setRecordingBitrate(bitrate); }
    public static void setRecordingCodec(String codec) { QualitySettingsApiHandler.setRecordingCodec(codec); }
    
    // Static setters for IPC server
    public static void setRecordingBitrateStatic(String bitrate) { QualitySettingsApiHandler.setRecordingBitrateStatic(bitrate); }
    public static void setRecordingCodecStatic(String codec) { QualitySettingsApiHandler.setRecordingCodecStatic(codec); }
    public static void persistSettingsStatic() { QualitySettingsApiHandler.persistSettings(); }
}
