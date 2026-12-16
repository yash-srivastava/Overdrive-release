package com.overdrive.app.services;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;

import com.overdrive.app.monitor.PhoneLink;
import com.overdrive.app.monitor.PhoneLinkReader;
import com.overdrive.app.util.DaemonHttpClient;
import com.overdrive.app.remoteaccess.BluetoothRadioRecoveryEvents;
import com.overdrive.app.remoteaccess.SharedBluetoothKeepAliveController;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * App-process Bluetooth-connection watcher. The daemon (UID 2000, synthetic Context) can
 * neither bind the profile proxies nor receive broadcasts, so this is the fast path: it runs
 * in the real app process (started from {@code OverdriveApplication} and
 * {@link KeepAliveAccessibilityService}) and RELAYS each connection transition to the daemon
 * via {@link DaemonHttpClient} →
 * {@code POST /api/automations/event}, exactly like {@link CallStateMonitor}. The daemon
 * publishes the whitelisted {@code btState} / {@code btDeviceName} automation events (see
 * {@code Automations.publishExternalEvent}), enabling "when my phone connects" / "only
 * while <name> is connected" rules. While a Bluetooth rule is enabled the daemon also polls the
 * adapter-level profile states, which covers the time this process is not running
 * ({@code automation.condition.BluetoothEvent}).
 *
 * <p><b>Detection.</b> {@link PhoneLink}: the head unit's client profiles (hands-free, audio sink,
 * remote control, phonebook, messages), through their bound proxies and the adapter-level profile
 * states, plus BYD's own {@code getConnectDevices()} list. The phone-side headset/A2DP profiles this
 * used to listen for are never connected on a head unit. The broadcasts (the client profiles'
 * connection changes, ACL, adapter state, name/alias) and the proxies' service callbacks are only
 * wake signals; every one re-reads the whole answer on the {@link #io} thread.
 *
 * <p>Singleton + idempotent {@link #start}: the a11y service can re-bind and call
 * start() repeatedly; a second call is a no-op while already registered. Every read is
 * best-effort and never throws, so a Bluetooth-stack hiccup can't disrupt the process.
 */
public final class BluetoothStateMonitor {

    private static final String TAG = "BluetoothStateMonitor";
    private static final String ALIAS_CHANGED = "android.bluetooth.device.action.ALIAS_CHANGED";
    private static BluetoothStateMonitor instance;

    private final Context appContext;
    private BroadcastReceiver receiver;
    // Last values relayed to the daemon, to dedupe identical consecutive relays (the
    // daemon's Automations.update is edge-gated anyway, but this saves the HTTP round-trip).
    private volatile String lastState;      // "on" / "off"
    private volatile String lastName;       // device name or ""
    // The client profiles' proxies as they bind (main thread); read on the io thread.
    private final Map<Integer, BluetoothProfile> proxies = new ConcurrentHashMap<>();
    // The last answer logged, so the log says each change once.
    private volatile String lastLogged = "";
    private ScheduledFuture<?> settle;
    private long ladderUntilMs;

    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bt-state-relay");
        t.setDaemon(true);
        return t;
    });

    // Low-cadence re-assert: the daemon holds BT state only in an in-memory map that a
    // daemon-only restart wipes; the broadcast receiver won't re-fire without a physical BT
    // edge, and relay() dedups on 2xx — so without this a post-restart daemon could sit with
    // no BT state until the next connect/disconnect. This periodically re-publishes current
    // truth with the dedup BYPASSED. It's cheap and safe: the daemon's update() is edge-gated,
    // so a same-value re-assert fires no trigger — it only reseeds the map.
    private static final long REASSERT_SECONDS = 60;
    // Delays for the post-connect name re-resolves (see scheduleNameRecheck), in ms from the
    // ACL_CONNECTED edge. The first is short enough to feel immediate; the later ones cover head
    // units / phones whose profile+SDP handshake publishes the friendly name seconds after the
    // link comes up, so the name lands well before the 60s re-assert would have caught it.
    // Each attempt self-cancels once the name is known (see scheduleNameRecheck), so on the
    // common path only the 1.2s tick does any work.
    private static final long[] NAME_RECHECK_MS = {1200L, 3000L, 5000L, 10_000L};
    // One more read after the last broadcast of a burst: the adapter-level profile state lags the
    // profile's own broadcast, and without a bound proxy it is all there is.
    private static final long SETTLE_MS = 1500L;
    private final ScheduledThreadPoolExecutor reassert = createReassertExecutor();
    private final BluetoothRadioRecoveryEvents radioRecovery;

    private static ScheduledThreadPoolExecutor createReassertExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "bt-state-reassert");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    // ── BT-automation gate ────────────────────────────────────────────────────
    // Whether any ENABLED automation references a bluetooth trigger. Answered by
    // the daemon over the local HTTP API (GET /api/automations/list) because the
    // automations live in /data/local/tmp/.automations, which is daemon-owned and
    // not reliably readable from the app UID. Cached with a TTL so the gate costs
    // at most one small loopback GET per TTL, not one per tick.
    private static final long REASSERT_GATE_TTL_MS = 5L * 60_000L;
    private volatile long gateCheckedAtMs = 0L;
    // FAIL OPEN: default true so that until we have a definitive answer (or if the
    // daemon is unreachable) the re-assert behaves exactly as it did before this
    // gate existed. Losing the self-heal would be a silent correctness regression;
    // an extra 60s POST is merely wasteful.
    private volatile boolean gateBtInUse = true;

    /**
     * True when the periodic re-assert is worth doing. Re-queries the daemon at
     * most once per {@link #REASSERT_GATE_TTL_MS}; on any error the cached value
     * is kept (and the initial value is {@code true}), so this can only ever
     * reduce work when we are CERTAIN no bluetooth automation is configured.
     */
    private boolean btAutomationInUse() {
        long now = System.currentTimeMillis();
        if (now - gateCheckedAtMs < REASSERT_GATE_TTL_MS) return gateBtInUse;
        gateCheckedAtMs = now;
        HttpURLConnection conn = null;
        try {
            conn = DaemonHttpClient.open("/api/automations/list", "GET", 2000, 3000);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return gateBtInUse;  // keep prior answer
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream(),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            // Substring test rather than a full schema walk: the condition keys are
            // the literal strings "btState" / "btDeviceName" (BydEvent.java:115-116)
            // and they appear in the serialized automation only when a rule actually
            // references them. Erring toward "in use" on any ambiguity is safe.
            String body = sb.toString();
            boolean inUse = body.contains("btState") || body.contains("btDeviceName");
            if (gateBtInUse != inUse) {
                Log.i(TAG, "BT re-assert gate: bluetoothAutomationInUse=" + inUse);
            }
            gateBtInUse = inUse;
            return inUse;
        } catch (Throwable t) {
            // Daemon not up / transport hiccup — keep the previous (fail-open) answer.
            return gateBtInUse;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private BluetoothStateMonitor(Context ctx) {
        this.appContext = ctx.getApplicationContext();
        radioRecovery = new BluetoothRadioRecoveryEvents((task, delayMs) -> {
            java.util.concurrent.ScheduledFuture<?> scheduled =
                    reassert.schedule(task, delayMs, TimeUnit.MILLISECONDS);
            return () -> scheduled.cancel(false);
        }, () -> SharedBluetoothKeepAliveController.resume(appContext));
    }

    /** Start the monitor (idempotent). Safe to call from onServiceConnected each bind. */
    public static synchronized void start(Context ctx) {
        if (instance != null) return;
        if (ctx == null) return;
        BluetoothStateMonitor m = new BluetoothStateMonitor(ctx);
        if (m.begin()) {
            instance = m;
        }
    }

    private boolean begin() {
        try {
            receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (BluetoothDevice.ACTION_NAME_CHANGED.equals(action)
                            || ALIAS_CHANGED.equals(action)) {
                        // Discovery renames every device in range; only a paired one can be the phone.
                        try {
                            BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                            if (d == null || d.getBondState() != BluetoothDevice.BOND_BONDED) return;
                        } catch (Throwable ignored) {
                            // unreadable: read anyway
                        }
                    }
                    if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                        try {
                            // The event is only a wake signal. Each asynchronous
                            // check rereads consent, vehicle power and adapter state.
                            radioRecovery.onAdapterChanged();
                        } catch (RuntimeException unavailable) {
                            Log.w(TAG, "Radio recovery scheduling failed: "
                                    + unavailable.getClass().getSimpleName());
                        }
                    }
                    // Any edge: read the whole answer again and relay it if it changed.
                    publish(false);
                    scheduleSettle();
                    // A connect: the name can arrive seconds after the link (fetched over SDP).
                    if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                            || intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                            == BluetoothProfile.STATE_CONNECTED) {
                        scheduleNameRecheck();
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            // The head unit's client profiles: it is THEIR connection that makes a phone connected.
            for (String action : PhoneLink.CONNECTION_ACTIONS) filter.addAction(action);
            // The name itself can arrive after the connect (fetched over SDP post-bond).
            filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
            filter.addAction(ALIAS_CHANGED);
            appContext.registerReceiver(receiver, filter);
        } catch (Throwable t) {
            Log.w(TAG, "registerReceiver failed: " + t.getMessage());
            return false;
        }
        bindProxies();
        // Seed the daemon with the current state now (the receiver only fires on future
        // edges, so without this a phone already connected at start would never publish).
        // force=true so the initial seed always reaches the daemon even if a prior instance
        // had latched the same values.
        publish(true);
        // Periodic re-assert (force-resend) as the daemon-restart safety net —
        // but ONLY while an enabled automation actually uses a Bluetooth trigger.
        //
        // BT state feeds nothing except automation conditions (see
        // Automations.publishExternalEvent / BydEvent.BT_STATE), so on a head unit
        // with no BT rule this timer was pure waste: reflection into
        // BluetoothAdapter + the hidden getConnectDevices(), then TWO HTTP POSTs
        // with dedup deliberately bypassed, every 60s forever — 1,440 wakeups and
        // 2,880 POSTs a day for a value nothing reads.
        //
        // The gate is re-evaluated on every tick (cheap: a cached answer refreshed
        // at most once per REASSERT_GATE_TTL_MS), so enabling a BT automation later
        // starts the re-assert within one tick — no app restart, no lost self-heal.
        // The BroadcastReceiver above stays registered unconditionally, so a real
        // BT connect/disconnect still relays immediately even while the timer is
        // gated off; the timer only covers the daemon-restart-wiped-its-map case.
        try {
            reassert.scheduleWithFixedDelay(() -> {
                if (btAutomationInUse()) publish(true);
            }, REASSERT_SECONDS, REASSERT_SECONDS, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "reassert schedule failed: " + t.getMessage());
        }
        Log.i(TAG, "bluetooth-state monitor started");
        return true;
    }

    /**
     * The client profiles' proxies, which name the connected device and follow its profile at once.
     * Each binds asynchronously; a profile this head unit lacks never answers, which is fine. The
     * framework rebinds them itself when the radio comes back.
     */
    private void bindProxies() {
        BluetoothAdapter adapter;
        try {
            adapter = BluetoothAdapter.getDefaultAdapter();
        } catch (Throwable t) {
            return;
        }
        if (adapter == null) return;
        BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
            @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (proxy != null) proxies.put(profile, proxy);
                publish(false);
            }

            @Override public void onServiceDisconnected(int profile) {
                proxies.remove(profile);
                publish(false);
            }
        };
        for (int profile : PhoneLink.PROFILES) {
            try {
                adapter.getProfileProxy(appContext, listener, profile);
            } catch (Throwable unsupported) {
                // A profile this firmware lacks: the adapter-level state still covers it.
            }
        }
    }

    /**
     * Read the answer and relay it to the daemon, on the io thread (a read is a dozen Binder calls).
     * @param force when true, bypass the local dedup and re-send even if the values are
     *     unchanged (used by the initial seed + the periodic re-assert so a wiped daemon
     *     state map is re-seeded); a broadcast-driven publish passes false to skip no-ops.
     */
    private void publish(boolean force) {
        try {
            io.execute(() -> {
                PhoneLink.Snapshot link;
                try {
                    link = PhoneLinkReader.read(BluetoothAdapter.getDefaultAdapter(), proxies, false);
                } catch (Throwable t) {
                    link = PhoneLink.unknown(t.getClass().getSimpleName());
                }
                String line = link.describe();
                if (!line.equals(lastLogged)) {
                    lastLogged = line;
                    Log.i(TAG, "Bluetooth: " + line);
                }
                // A read that failed changes nothing; the next edge or re-assert reads again.
                if (!link.known) return;
                // ORDER MATTERS on connect: relay the device NAME before the connection STATE.
                // btState is the edge that triggers rule evaluation on the daemon; if it arrived
                // first, a zero-delay "connects AND name == X" rule could evaluate the name against
                // the stale/empty value in the gap before btDeviceName lands. Both relays queue on
                // this single-threaded executor, so the order holds.
                relay("btDeviceName", link.publishedName(), force);
                relay("btState", link.stateWord(), force);
            });
        } catch (Throwable shuttingDown) {
            // Executor gone: nothing left to relay to.
        }
    }

    /** One read SETTLE_MS after the last broadcast of a burst (a connect sends several). */
    private synchronized void scheduleSettle() {
        try {
            if (settle != null) settle.cancel(false);
            settle = reassert.schedule(() -> publish(false), SETTLE_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            // Executor shutting down — the periodic re-assert still covers it.
        }
    }

    /**
     * A short ladder of re-resolves after a connect edge, for the case where the device was known
     * but its friendly name was not yet readable (name fetched over SDP after the link comes up).
     * Without it, a connect that published an empty/stale name had to wait for the 60s re-assert —
     * the reported device-name lag.
     *
     * <p>Only scheduled on a connect edge (ACL or a client profile connecting; never on disconnect,
     * adapter state or name changes), once per burst, so this is a one-shot ladder per connect, not
     * a background poll. Cheap and idempotent twice over: each tick returns immediately once a real
     * friendly name has been accepted by the daemon, and relay() dedups anyway, so a slow phone
     * costs at most four reads and the common path costs one.
     */
    private synchronized void scheduleNameRecheck() {
        long now = System.nanoTime() / 1_000_000L;
        // A connect sends ACL plus up to five profile broadcasts: one ladder covers them all.
        if (now < ladderUntilMs) return;
        ladderUntilMs = now + NAME_RECHECK_MS[NAME_RECHECK_MS.length - 1];
        for (long delayMs : NAME_RECHECK_MS) {
            try {
                reassert.schedule(() -> {
                    // Already resolved and accepted by the daemon — nothing left to correct.
                    // A disconnect in the meantime is handled by its own broadcast, and a
                    // stale tick that does run only re-reads ground truth, so it can never
                    // republish a device that has since gone away.
                    if (nameResolved()) return;
                    publish(false);
                }, delayMs, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                // Executor shutting down — the periodic re-assert still covers it.
            }
        }
    }

    // A name that is really just the MAC address: PhoneLink's fallback while the name is unknown.
    private static final java.util.regex.Pattern MAC_SHAPED =
            java.util.regex.Pattern.compile("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}");

    /**
     * True once a connected state with a REAL friendly name has been accepted by the daemon.
     *
     * <p>The MAC test is not cosmetic: {@link PhoneLink.Snapshot#publishedName} falls back to the
     * address while the name is still unknown, so an unresolved name reaches the daemon as
     * "AA:BB:CC:DD:EE:FF" — non-empty, and therefore indistinguishable from success by a plain
     * isEmpty() check. Treating that as resolved would cancel the whole ladder in exactly the
     * case it exists for, leaving the friendly name to the 60s re-assert.
     */
    private boolean nameResolved() {
        String n = lastName;
        return "on".equals(lastState)
                && n != null
                && !n.isEmpty()
                && !MAC_SHAPED.matcher(n).matches();
    }

    /**
     * Whether the daemon's JSON reply says it actually published the event. Absent/unparseable
     * body is treated as ACCEPTED: older daemons that answered 2xx with no body were accepting,
     * and failing closed here would re-POST the same value every edge forever.
     */
    private static boolean readSuccess(HttpURLConnection conn) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(conn.getInputStream(),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            String body = sb.toString().trim();
            if (body.isEmpty()) return true;
            return new JSONObject(body).optBoolean("success", true);
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Relay one whitelisted event to the daemon, deduping identical consecutive values.
     * The value is JSON-encoded (a device name may contain quotes / backslashes / unicode),
     * so — unlike {@link CallStateMonitor}'s fixed-enum body — this must not concatenate.
     *
     * <p>The dedup check AND the "last relayed" memory update both run on the single-threaded
     * {@link #io} executor, and the memory is committed ONLY after a confirmed 2xx. This
     * matters at startup: this monitor is started by the same a11y service that also kicks
     * daemon startup, so the first {@code publish()} can race ahead of the daemon listening on
     * the HTTP port. Committing the dedup memory before the POST (as a naive relay would) would
     * suppress every future retry of a seed the daemon never actually received; committing only
     * on success means a failed relay is naturally re-attempted on the next edge until it lands.
     *
     * @param force when true, skip the dedup and re-send even if the value is unchanged (the
     *     initial seed + periodic re-assert, to re-seed a daemon whose in-memory state was
     *     wiped by a restart). The daemon's update() is edge-gated, so a same-value re-assert
     *     reseeds the map without firing any trigger.
     */
    private void relay(String event, String value, boolean force) {
        final String v = (value == null) ? "" : value;
        io.submit(() -> {
            // Dedup on the io thread (single writer → no race with the success-commit below).
            // Skipped when force=true so a re-assert always reaches a possibly-wiped daemon.
            if (!force) {
                if ("btState".equals(event)) { if (v.equals(lastState)) return; }
                else if ("btDeviceName".equals(event)) { if (v.equals(lastName)) return; }
            }

            final String body;
            try {
                body = new JSONObject().put("event", event).put("value", v).toString();
            } catch (Throwable t) {
                Log.w(TAG, "relay body build failed: " + t.getMessage());
                return;
            }
            HttpURLConnection conn = null;
            try {
                conn = DaemonHttpClient.open("/api/automations/event", "POST", 2000, 3000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                // Commit the dedup memory only once the daemon has actually accepted it, so a
                // startup-race failure retries on the next edge instead of being latched.
                //
                // A 2xx is NOT acceptance on its own: /api/automations/event answers
                // 200 {"success":false} when publishExternalEvent rejects the value (unknown
                // event key, or a btState that is not exactly "on"/"off"). Latching the dedup on
                // that reply marked a value as delivered that the daemon never stored, and since
                // the receiver only re-relays on a CHANGE, the correct value could then never be
                // resent — the device name stayed stale until the next 60s force re-assert.
                boolean accepted = false;
                if (code >= 200 && code < 300) {
                    accepted = readSuccess(conn);
                    if (accepted) {
                        if ("btState".equals(event)) lastState = v;
                        else if ("btDeviceName".equals(event)) lastName = v;
                    }
                }
                Log.i(TAG, "relayed " + event + "=" + v + " -> HTTP " + code
                        + (accepted ? "" : " (not accepted)"));
            } catch (Throwable t) {
                Log.w(TAG, "relay failed (" + event + "): " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }
}
