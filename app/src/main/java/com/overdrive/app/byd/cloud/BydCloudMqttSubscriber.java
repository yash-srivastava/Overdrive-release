package com.overdrive.app.byd.cloud;

import com.overdrive.app.byd.cloud.crypto.BydCryptoUtils;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.mqtt.ProxyHelper;

import org.eclipse.paho.mqttv5.client.IMqttMessageListener;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttClient;
import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.MqttSubscription;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Subscribes to BYD's EMQ MQTT broker for real-time vehicle state push.
 * Decrypts incoming messages and feeds them to BydCloudDataProvider.
 *
 * Uses MQTT v5 (paho.mqttv5) — BYD's EMQ broker accepts v3.1.1 connections
 * but only routes vehicleInfo push events to v5 subscribers. The reference
 * implementations (Niek/BYD-re, jkaberg/pyBYD) both use v5 explicitly.
 */
public final class BydCloudMqttSubscriber implements MqttCallback {

    private static final String TAG = "CloudMqttSub";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static final int BACKOFF_BASE_SECONDS = 5;
    private static final int BACKOFF_CAP_SECONDS = 300;
    // Base for the "broker resolved but connect failed" (downstream/transient)
    // ramp. Starts at the original fast 15s retry for a transient blip, then
    // doubles toward BACKOFF_CAP_SECONDS so a persistently unreachable :8883
    // backs off instead of spinning a broker-lookup + fresh TLS handshake every
    // 15s forever (the parked-night data leak).
    private static final int PROGRESS_BACKOFF_BASE_SECONDS = 15;
    private static final long SESSION_REFRESH_MS = 25 * 60 * 1000; // 25 min (before 30 min expiry)
    private static final long REAUTH_COOLDOWN_MS = 60 * 1000; // matches pyBYD _MQTT_REAUTH_COOLDOWN_S

    private final BydCloudClient client;
    private final BydCloudDataProvider dataProvider;

    private volatile MqttClient mqttClient;
    private volatile String decryptKey;
    private volatile String topic;
    private volatile boolean running = false;
    private volatile int consecutiveFailures = 0;
    // A session dropped within this window (e.g. a same-clientId takeover) keeps the
    // backoff ramp instead of restarting at 5 s.
    private static final long STABLE_SESSION_MS = 60_000L;
    private volatile int failuresAtConnect = 0;
    private volatile long connectedAtMs = 0;
    private volatile long lastConnectAttemptMs = 0;
    private volatile long lastReauthAtMs = 0;
    // Decrypt failures since last successful decrypt.  We allow a few before
    // assuming the key is actually stale, since BYD's broker often delivers
    // a retained message at subscribe time that was encrypted with a prior
    // session's key — re-authing on every isolated failure is too aggressive.
    private volatile int consecutiveDecryptFailures = 0;
    private static final int DECRYPT_FAILURE_THRESHOLD = 3;
    private static final long DECRYPT_FAILURE_WINDOW_MS = 60 * 1000;
    private volatile long firstDecryptFailureAtMs = 0;
    // Route preference learned from the last EMQ connect in this process: after a
    // direct fallback wins, try direct first; flips back once direct-first has to
    // fall back to the sing-box egress proxy.
    private volatile boolean preferDirectEmqRoute = false;

    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final Object messageDispatchLock = new Object();
    /** Guarded by {@link #messageDispatchLock}; prevents Paho callback fan-out from double ingesting. */
    private MqttMessage lastDispatchedMessage;
    private ScheduledExecutorService scheduler;

    public BydCloudMqttSubscriber(BydCloudClient client) {
        this.client = client;
        this.dataProvider = BydCloudDataProvider.getInstance();
    }

    public void start() {
        if (running) return;
        running = true;
        consecutiveFailures = 0;

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "CloudMqttSub");
            t.setDaemon(true);
            return t;
        });

        scheduler.execute(this::connectAndSubscribe);

        // Session refresh timer
        // A throw out of a fixed-rate task cancels every later run.
        scheduler.scheduleAtFixedRate(() -> {
            try {
                if (running) refreshSession();
            } catch (Throwable t) {
                logger.warn("Session refresh task error: " + t);
            }
        }, SESSION_REFRESH_MS, SESSION_REFRESH_MS, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        // Idempotency guard (mirrors start()'s `if (running) return`). Without
        // this, a double-stop — e.g. two teardown paths racing — would run the
        // shutdown sequence twice. It also makes the teardown safe to call from
        // anywhere without re-entrancy bookkeeping.
        if (!running) return;
        running = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        disconnectQuietly();
        // NOTE: do NOT call dataProvider.reset() here. The subscriber is owned
        // by BydCloudDataProvider; reset() -> stopSubscriber() is what calls
        // THIS method. Calling reset() back from here created reentrant
        // recursion (reset -> stopSubscriber -> stop -> reset -> ...) with no
        // base case — stopSubscriber() only nulls its `subscriber` field AFTER
        // stop() returns, so the nested stopSubscriber() saw the same non-null
        // field and recursed until StackOverflowError, aborting the whole
        // teardown (poller left running, singleton wedged, no HTTP response).
        // The subscriber only tears down its OWN resources; the provider clears
        // its snapshot/flags after stopSubscriber() returns.
    }

    public boolean isConnected() {
        // Single read of the volatile field — disconnectQuietly() nulls it on
        // every reconnect attempt, so two reads could NPE between them.
        MqttClient mc = mqttClient;
        return mc != null && mc.isConnected();
    }

    // ── Connection ──────────────────────────────────────────────────────

    /**
     * Guard: the captured {@link BydCloudClient} holds an IMMUTABLE config
     * snapshot taken at construction and never re-reads config — so once the
     * user clears credentials, this subscriber's client would keep logging in
     * with the STALE snapshot. {@code stop()}/{@code shutdownNow()} cannot
     * cancel a task already blocked inside OkHttp/Paho socket I/O (blocking
     * sockets ignore Thread.interrupt), so a login/connect can still land after
     * clear. This re-reads the live config (forceReload to defeat the ext4
     * same-second mtime staleness — mirrors ScreenDeterrent.shouldStop()) and
     * returns false the instant the account is cleared/unverified, which is the
     * decisive stop for the stale-credential retry regardless of the race.
     */
    private boolean credentialsStillValid() {
        try {
            com.overdrive.app.config.UnifiedConfigManager.forceReload();
            return BydCloudConfig.fromUnifiedConfig().isVerified();
        } catch (Throwable t) {
            // On any read failure, fail SAFE: assume still valid so a transient
            // config-read hiccup doesn't tear down a healthy live connection.
            // The `running` flag remains the primary teardown signal.
            return true;
        }
    }

    private void connectAndSubscribe() {
        if (!running || !connecting.compareAndSet(false, true)) return;
        // Belt-and-suspenders: never (re)connect with a cleared/unverified
        // account, even if this task was already queued/in-flight when the user
        // cleared credentials. `running` covers the normal stop; this covers the
        // stale-snapshot-in-flight race the interrupt can't win.
        if (!credentialsStillValid()) {
            logger.info("Cloud credentials cleared — aborting connect (no stale-cred login)");
            connecting.set(false);
            return;
        }

        // Close any client left over from a previous attempt BEFORE building a
        // new one. The disconnected() callback deliberately does NOT close the
        // client (Paho forbids disconnect()/close() from its own callback
        // thread), so after a "Connection lost" the old MqttClient is still in
        // the field when the reconnect fires. Without this, assigning the new
        // client below orphaned the old one — its sockets were reclaimed only
        // by GC, producing the CloseGuard "close not called" warnings. No-op
        // when the field is already null (first connect, refreshSession path).
        disconnectQuietly();

        // Tracks how far we got so we can reset the backoff counter on
        // partial progress (e.g. broker resolved but TLS handshake failed —
        // those are transient and shouldn't escalate to 300s reconnect).
        boolean brokerResolved = false;
        // Declared outside the try so the catch can close a client whose
        // connect()/subscribe() failed — it is only assigned to the mqttClient
        // field on full success, so disconnectQuietly() can't reach it.
        MqttClient mc = null;

        try {
            lastConnectAttemptMs = System.currentTimeMillis();

            // Ensure we have a valid session
            client.ensureSession();

            // Discover broker
            String brokerHost = client.fetchEmqBrokerHost();
            brokerResolved = true;
            // Broker may already include port (e.g., "host:8883") — don't double-append
            String brokerUri;
            if (brokerHost.contains(":")) {
                brokerUri = "ssl://" + brokerHost;
            } else {
                brokerUri = "ssl://" + brokerHost + ":8883";
            }

            // Build credentials
            String[] creds = client.buildMqttCredentials();
            String clientId = creds[0];
            String username = creds[1];
            String password = creds[2];

            topic = client.getMqttTopic();
            decryptKey = client.getMqttDecryptKey();

            MqttConnectionOptions opts = new MqttConnectionOptions();
            opts.setCleanStart(true);
            opts.setConnectionTimeout(15);
            opts.setKeepAliveInterval(60);
            opts.setAutomaticReconnect(false);
            opts.setUserName(username);
            opts.setPassword(password.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            // Be explicit on session expiry so the broker doesn't drop our
            // queued messages between reconnects.
            opts.setSessionExpiryInterval(0L);

            // Route-aware connect with one fallback leg. BYD's EMQ broker is
            // public internet, so the only proxy leg is the sing-box egress
            // (never the Tailscale listener). Try the preferred route, and on a
            // TRANSPORT-level failure (never an auth/CONNACK rejection) retry
            // once via the other route in the same attempt. Whichever leg wins
            // sets the preference for the next attempt.
            boolean proxyActive = ProxyHelper.isEgressProxyAvailable();
            boolean firstViaProxy = proxyActive && !preferDirectEmqRoute;
            logger.info("Connecting to BYD EMQ: " + brokerUri + " topic=" + topic
                    + " proxy=" + proxyActive
                    + " route=" + (!proxyActive
                            ? "direct"
                            : (firstViaProxy ? "proxy-first" : "direct-first")));

            try {
                mc = connectClientViaRoute(brokerUri, clientId, opts, firstViaProxy);
            } catch (Exception first) {
                if (!proxyActive || !isTransportLevelConnectFailure(first)) {
                    throw first;
                }
                String firstMsg = first.getMessage() != null ? first.getMessage() : first.toString();
                logger.warn("EMQ connect via " + (firstViaProxy ? "proxy" : "direct")
                        + " failed at transport level (" + firstMsg + ") — retrying via "
                        + (firstViaProxy ? "direct" : "proxy"));
                mc = connectClientViaRoute(brokerUri, clientId, opts, !firstViaProxy);
                // The fallback leg won: prefer it while this subscriber lives.
                preferDirectEmqRoute = firstViaProxy;
                logger.info("EMQ fallback route succeeded — preferring "
                        + (firstViaProxy ? "direct" : "proxy") + " from now on");
            }
            // A topic listener supersedes the global callback for matching messages in Paho v5.
            // Route both callback surfaces through one ingestion function; its identity guard also
            // protects against versions that fan the same MqttMessage out to both callbacks.
            // Array overload only: Paho 1.2.5's (String, int, listener) path recurses into
            // StackOverflowError before any SUBSCRIBE is sent.
            mc.subscribe(
                    new MqttSubscription[]{new MqttSubscription(topic, 1)},
                    new IMqttMessageListener[]{this::dispatchIncomingMessage});

            mqttClient = mc;
            mc = null; // ownership transferred to the field — don't close in a later failure path
            failuresAtConnect = consecutiveFailures;
            connectedAtMs = System.currentTimeMillis();
            consecutiveFailures = 0;
            dataProvider.setMqttConnected(true);
            logger.info("Connected and subscribed to BYD EMQ topic=" + topic);

        } catch (Throwable e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            logger.warn("EMQ connect failed: " + (msg.isEmpty() ? e.getClass().getSimpleName() : msg));
            ProxyHelper.invalidateCache();

            // Classify the failure:
            //   - true auth failure: HTTP 401/403, "token expired", "Login failed"
            //   - transient broker/service error: 1005, 1008, 1009, "Unspecified error"
            //   - other (network, TLS) — also transient
            // Only true auth requires a forced re-login; transient errors should
            // back off, not churn login() calls (which invalidate any healthy
            // session held by other paths and creates a 1005 retry loop).
            boolean isAuthFailure =
                    msg.contains("token expired")
                    || msg.contains("Login failed")
                    || msg.contains(" 401 ") || msg.contains(" 403 ");
            boolean isTransientService = msg.contains("1005")
                    || msg.contains("1008")
                    || msg.contains("1009")
                    || msg.contains("Unspecified")
                    || msg.contains("Service error");

            if (isAuthFailure) {
                try {
                    logger.info("Forcing re-login due to genuine auth error...");
                    client.login();
                } catch (Exception loginErr) {
                    logger.warn("Re-login failed: " + loginErr.getMessage());
                }
            }

            // Close the client from THIS failed attempt. It was never assigned
            // to the mqttClient field (that only happens on full success), so
            // the old disconnectQuietly() call here closed nothing — the failed
            // client's sockets leaked to GC (CloseGuard "close not called").
            // The field itself was already cleaned at the top of this method.
            closeClientQuietly(mc);
            mc = null;

            // Backoff strategy: if we made any forward progress (broker
            // resolved) the failure is downstream — TLS race, broker hiccup —
            // and we should retry quickly at first instead of ramping straight
            // into a 5-minute window. But it must NOT retry at a fixed 15s
            // FOREVER: a persistently unreachable :8883 (metered/restrictive
            // network, or BYD broker trouble) then re-does a broker-lookup HTTPS
            // POST + a fresh TLS handshake every 15s, 24/7 while parked —
            // ~40-70 MB/day of pure reconnect churn (each attempt builds a new
            // MqttClient, so no TLS session reuse). Instead: count the failures
            // and grow the delay from ~15s toward the cap so a transient blip
            // still clears fast (first retries ≈15s) while a stuck :8883 decays
            // to the 5-minute ceiling. Transient service errors (1005/1008/1009)
            // share this gentle ramp for the same reason.
            if (brokerResolved || isTransientService) {
                consecutiveFailures++;
                // 15s, 30s, 60s, 120s, 240s, capped at BACKOFF_CAP_SECONDS.
                long delay = Math.min(
                        PROGRESS_BACKOFF_BASE_SECONDS * (1L << Math.min(consecutiveFailures - 1, 10)),
                        BACKOFF_CAP_SECONDS);
                scheduleReconnect(delay);
            } else {
                consecutiveFailures++;
                scheduleReconnect(0); // 0 = compute from consecutiveFailures
            }
        } finally {
            connecting.set(false);
        }
    }

    /**
     * Create a fresh Paho v5 client and connect it via ONE route. On failure
     * the candidate client is closed here (its sockets must not leak to GC —
     * see the CloseGuard note in {@link #connectAndSubscribe()}) and the
     * failure propagates so the caller can decide whether the other route is
     * worth one retry. A fresh client per leg keeps Paho state clean; clients
     * whose connect() failed are not reused.
     */
    private MqttClient connectClientViaRoute(
            String brokerUri,
            String clientId,
            MqttConnectionOptions opts,
            boolean viaProxy) throws MqttException {
        MqttClient candidate = new MqttClient(brokerUri, clientId, new MemoryPersistence());
        candidate.setCallback(this);
        try {
            if (viaProxy) {
                // Explicitly factory-proxied — immune to the global SOCKS props, so no
                // props lock needed; connect concurrently with anything.
                opts.setSocketFactory(ProxyHelper.getEgressSslSocketFactory());
                candidate.connect(opts);
            } else {
                // DIRECT connect on the default SSL factory, which DOES honor the
                // process-global socksProxy* properties: leftover props from a sibling
                // WS+proxy publisher would misroute this socket through the proxy.
                // Clear + connect under the shared props lock so (a) our clear can't
                // strip the props out from under a publisher's mid-flight WS connect,
                // and (b) a publisher can't re-assert them mid-flight into ours.
                // See ProxyHelper.SOCKS_PROPS_LOCK.
                opts.setSocketFactory(javax.net.ssl.SSLSocketFactory.getDefault());
                synchronized (ProxyHelper.SOCKS_PROPS_LOCK) {
                    System.clearProperty("socksProxyHost");
                    System.clearProperty("socksProxyPort");
                    candidate.connect(opts);
                }
            }
            return candidate;
        } catch (MqttException | RuntimeException e) {
            closeClientQuietly(candidate);
            throw e;
        }
    }

    /**
     * True only for failures where trying the OTHER local route could help:
     * socket/TLS-level errors (IOException anywhere in the cause chain) and
     * Paho's client-side connect codes — client timeout (32000), server
     * connect error (32103), connection lost mid-handshake (32109). CONNACK
     * rejections (bad credentials, not-authorized) and other protocol errors
     * fail the same on every route, so they must NOT burn a second connect.
     */
    static boolean isTransportLevelConnectFailure(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof java.io.IOException) return true;
            if (current instanceof MqttException) {
                int reason = ((MqttException) current).getReasonCode();
                if (reason == MqttClientException.REASON_CODE_CLIENT_TIMEOUT
                        || reason == MqttClientException.REASON_CODE_SERVER_CONNECT_ERROR
                        || reason == MqttClientException.REASON_CODE_CONNECTION_LOST) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private void scheduleReconnect() {
        scheduleReconnect(0);
    }

    /**
     * @param fixedDelaySeconds if > 0, use this delay; if 0, compute from
     *                          consecutiveFailures with exponential backoff.
     */
    private void scheduleReconnect(long fixedDelaySeconds) {
        if (!running || scheduler == null || scheduler.isShutdown()) return;
        long delay = fixedDelaySeconds > 0
                ? fixedDelaySeconds
                : Math.min(
                        BACKOFF_BASE_SECONDS * (1L << Math.min(consecutiveFailures - 1, 10)),
                        BACKOFF_CAP_SECONDS);
        logger.info("Reconnecting in " + delay + "s (attempt " + consecutiveFailures + ")");
        try {
            scheduler.schedule(this::connectAndSubscribe, delay, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    private void refreshSession() {
        if (!running) return;
        if (!credentialsStillValid()) {
            logger.info("Cloud credentials cleared — skipping session refresh");
            return;
        }
        try {
            logger.info("Refreshing BYD cloud session...");
            disconnectQuietly();
            // #1600: if the BYD app took the session meanwhile, find out before logging in
            // again, or the refresh would silently sign the phone app out every 25 min.
            if (sessionTakenElsewhere()) {
                logger.warn("Session refresh skipped: signed out because another device signed in");
                return;
            }
            // Force a fresh login — ensureSession() is a no-op while the
            // current 30-min session hasn't expired, so the encryToken
            // (and therefore decryptKey) would never rotate.
            client.login();
            connectAndSubscribe();
        } catch (Exception e) {
            logger.warn("Session refresh failed: " + e.getMessage());
            scheduleReconnect();
        }
    }

    /**
     * Increment the decrypt-failure counter and only trigger a re-auth
     * once we've seen the threshold crossed within the failure window.
     * BYD's broker often delivers a retained message at subscribe time
     * encrypted with a prior session's key — re-authing on the first
     * isolated failure causes the connect-then-immediately-reconnect
     * loop visible in the logs. The threshold lets us absorb that.
     */
    private void recordDecryptFailure(String kind) {
        long now = System.currentTimeMillis();
        if (consecutiveDecryptFailures == 0) {
            firstDecryptFailureAtMs = now;
        } else if (now - firstDecryptFailureAtMs > DECRYPT_FAILURE_WINDOW_MS) {
            // Window expired — restart the count.
            consecutiveDecryptFailures = 0;
            firstDecryptFailureAtMs = now;
        }
        consecutiveDecryptFailures++;
        logger.debug("MQTT decrypt failed (" + kind + ") — count="
                + consecutiveDecryptFailures + "/" + DECRYPT_FAILURE_THRESHOLD);
        if (consecutiveDecryptFailures >= DECRYPT_FAILURE_THRESHOLD) {
            logger.warn("MQTT decrypt failed " + consecutiveDecryptFailures
                    + " times in window — assuming stale key, re-authing");
            consecutiveDecryptFailures = 0;
            firstDecryptFailureAtMs = 0;
            scheduleReauth();
        }
    }

    /**
     * Triggered when message decryption fails repeatedly — assume the
     * server-side key rotated and force a full re-login + reconnect.
     * Rate-limited to avoid login storms on truly malformed traffic.
     */
    private void scheduleReauth() {
        if (!running) return;
        long now = System.currentTimeMillis();
        if (now - lastReauthAtMs < REAUTH_COOLDOWN_MS) return;
        lastReauthAtMs = now;

        ScheduledExecutorService s = scheduler;
        if (s == null || s.isShutdown()) return;

        logger.info("MQTT decrypt failed — scheduling re-authentication");
        try {
            s.execute(() -> {
                if (!running) return;
                if (!credentialsStillValid()) {
                    logger.info("Cloud credentials cleared — skipping re-auth");
                    return;
                }
                try {
                    disconnectQuietly();
                    if (sessionTakenElsewhere()) {
                        logger.warn("MQTT re-auth skipped: signed out because another device signed in");
                        return;
                    }
                    client.login();
                    connectAndSubscribe();
                } catch (Exception e) {
                    logger.warn("MQTT re-auth failed: " + e.getMessage());
                    scheduleReconnect();
                }
            });
        } catch (Exception ignored) {}
    }

    /**
     * One authenticated call on the current session (the broker lookup): BYD answers 1002 when
     * another device has signed in, which {@link CloudSignOutState} records (#1600). Any other
     * failure is not proof of that, so the caller's normal login goes ahead.
     */
    private boolean sessionTakenElsewhere() {
        if (CloudSignOutState.isSignedOutElsewhere()) return true;
        try {
            client.fetchEmqBrokerHost();
        } catch (Exception ignored) {
            // expired/transient: decided below
        }
        return CloudSignOutState.isSignedOutElsewhere();
    }

    private void disconnectQuietly() {
        MqttClient mc = mqttClient;
        mqttClient = null;
        dataProvider.setMqttConnected(false);
        closeClientQuietly(mc);
        // Do NOT clear the JVM-level socksProxyHost/Port properties here. This
        // subscriber never SETS them (it routes via explicit socket factories);
        // they are process-global and owned by the v3 publisher path, which
        // documents that a sibling WS+proxy connection may still rely on them
        // (see MqttPublisherService.disconnect() / MqttConnectionManager.stopAll()).
        // Clearing them on every subscriber disconnect — which now also runs at
        // the top of every (re)connect attempt — would silently strip the proxy
        // from a healthy publisher connection's sockets.
    }

    /**
     * Best-effort disconnect + close of a Paho client. Safe on null, on a
     * client whose connect() failed, and on a connected client (disconnect
     * first — Paho's close() throws if still connected). Must NOT be called
     * from a Paho callback thread (32107 deadlock guard); all call sites run
     * on the subscriber's scheduler thread.
     */
    private static void closeClientQuietly(MqttClient mc) {
        if (mc == null) return;
        try {
            if (mc.isConnected()) mc.disconnect(2000);
        } catch (Exception ignored) {}
        try { mc.close(); } catch (Exception ignored) {}
    }

    // ── MqttCallback (v5) ───────────────────────────────────────────────

    @Override
    public void disconnected(MqttDisconnectResponse response) {
        dataProvider.setMqttConnected(false);
        String msg = response != null && response.getException() != null
                ? response.getException().getMessage()
                : (response != null ? response.getReasonString() : "unknown");
        logger.warn("EMQ disconnected: " + msg);
        long sessionMs = System.currentTimeMillis() - connectedAtMs;
        if (connectedAtMs > 0 && sessionMs < STABLE_SESSION_MS) {
            consecutiveFailures = Math.max(consecutiveFailures, failuresAtConnect);
        }
        consecutiveFailures++;
        ProxyHelper.invalidateCache();
        if (running) scheduleReconnect();
    }

    @Override
    public void mqttErrorOccurred(MqttException exception) {
        logger.warn("EMQ error: " + (exception != null ? exception.getMessage() : "unknown"));
    }

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        logger.info("EMQ connectComplete: reconnect=" + reconnect + " uri=" + serverURI);
    }

    @Override
    public void authPacketArrived(int reasonCode, MqttProperties properties) {
        // Auth-packet flow not used by BYD — log for diagnostics only.
        logger.debug("EMQ authPacketArrived: reason=" + reasonCode);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        dispatchIncomingMessage(topic, message);
    }

    private void dispatchIncomingMessage(String topic, MqttMessage message) {
        if (message == null) return;
        synchronized (messageDispatchLock) {
            if (message == lastDispatchedMessage) return;
            lastDispatchedMessage = message;
        }
        if (!running) return;

        // Allocate before decrypt/parse so reset() can fence a callback that was already in flight.
        long updateSequence = dataProvider.beginVehicleInfoUpdate();
        byte[] payload = message.getPayload();
        // Always log arrival — this is the smoking gun for "are we even
        // getting messages from the broker?" investigations.
        logger.info("EMQ messageArrived: topic=" + topic
                + " bytes=" + (payload != null ? payload.length : 0)
                + " qos=" + message.getQos() + " retained=" + message.isRetained());
        if (payload == null || payload.length == 0) return;

        String encrypted = new String(payload, java.nio.charset.StandardCharsets.UTF_8).trim();
        if (encrypted.isEmpty()) return;

        // ── Decrypt ─────────────────────────────────────────────────────
        String decrypted;
        try {
            decrypted = BydCryptoUtils.aesDecryptUtf8(encrypted, decryptKey);
        } catch (Exception e) {
            // AES failure (BadPadding) or wrong key producing garbage UTF-8.
            // Treat as a *single* failure — only re-auth once we see the
            // failure threshold crossed in the failure window.  Isolated
            // failures (e.g. retained-message replay encrypted with the
            // prior session's key) shouldn't trigger a full re-login.
            recordDecryptFailure("AES");
            return;
        }

        JSONObject envelope;
        try {
            envelope = new JSONObject(decrypted);
        } catch (Exception e) {
            // Decrypted but not valid JSON — wrong-key symptom (random
            // bytes happened to satisfy PKCS#7 padding).  Counted into
            // the same failure threshold.
            recordDecryptFailure("JSON");
            return;
        }

        // Successful decrypt — reset the failure counter.
        consecutiveDecryptFailures = 0;
        firstDecryptFailureAtMs = 0;

        // ── Unwrap envelope ─────────────────────────────────────────────
        // BYD MQTT push shape: { event, vin, data: { uuid, respondData: {...} } }
        // (matches pyBYD _on_mqtt_event)
        String event = envelope.optString("event", "");
        JSONObject data = envelope.optJSONObject("data");
        JSONObject respondData = data != null ? data.optJSONObject("respondData") : null;
        if (respondData == null) respondData = envelope; // legacy / unwrapped fallback

        try {
            switch (event) {
                case "vehicleInfo":
                    dataProvider.updateFromVehicleInfo(respondData, null, updateSequence);
                    break;
                // Other event types (smartCharge, energyConsumption,
                // remoteControl) currently have no consumer — ignore quietly.
                default:
                    logger.debug("MQTT event ignored: event=" + event);
                    break;
            }
        } catch (Exception e) {
            logger.warn("MQTT dispatch failed: " + e.getMessage());
        }
    }

    @Override
    public void deliveryComplete(IMqttToken token) {
        // Subscriber only — no publishes
    }
}
