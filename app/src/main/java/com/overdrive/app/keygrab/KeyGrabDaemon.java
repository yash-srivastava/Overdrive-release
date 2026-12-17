package com.overdrive.app.keygrab;

import android.os.SystemClock;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.OverDriveApps;
import com.overdrive.app.server.PeerUid;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Exclusive steering-wheel key capture, daemon side (UID 2000, the only process allowed
 * to open the input device).
 *
 * <p>When {@code keymap.enabled} and {@code keymap.exclusiveCapture} are both on, this grabs
 * the BYD "simulate-keys" evdev device and clones it through uinput. A key with a binding goes
 * to the app's {@link KeyGrabBridge}, which runs it through {@code KeyMapDispatcher.onKey}
 * exactly as the accessibility filter would and answers consume or pass; any other key is
 * passed here without asking. Passed keys are written to the clone, so the car's own handling
 * sees them unchanged; consumed keys never reach Android, including the actions BYD runs before
 * the accessibility filter (Phone, Mode, Mute, Voice long). {@link KeyFlow} keeps every
 * forwarded DOWN paired with its UP.
 *
 * <p>With the setting off nothing runs: no threads, no device opened. {@link #refresh} is called
 * at daemon start and after every key mapping save. With it on, the grab follows the car (on
 * while ACC is on) and does not depend on the app: if the bridge drops, every key is forwarded
 * unchanged until the app connects again. A stalled loop (watchdog) or a read error releases
 * the grab, and after a watchdog release the next grab waits (30 s, doubling to 10 min); the
 * kernel releases the grab and removes the clone if this process dies.
 */
public final class KeyGrabDaemon {

    private static final DaemonLogger log = DaemonLogger.getInstance("KeyGrab");

    static final String DEVICE_NAME = "simulate-keys";
    private static final String CLONE_PHYS = "overdrive-keygrab";

    private static final int DECIDE_TIMEOUT_MS = 150;
    private static final int READ_TIMEOUT_MS = 250;
    private static final long CONFIG_POLL_MS = 3000;
    /** key_observer.json (press counts) is written at most this often, off the key loop. */
    private static final long FLUSH_MS = 30_000;
    private static final long RETRY_MS = 10000;
    private static final long BACKOFF_FIRST_MS = 30_000, BACKOFF_MAX_MS = 600_000;
    /**
     * The read loop ticks at least every READ_TIMEOUT_MS + DECIDE_TIMEOUT_MS. 2 s released the
     * grab five times in one drive (2026-11-23) under ordinary load; the watchdog is only a
     * safety net against a hung loop, so give it room.
     */
    private static final long STALL_MS = 5000;
    /** One loop iteration slower than this gets a timing line, to find what stalls. */
    private static final long SLOW_ITERATION_MS = 500;
    /** How long Android gets to open the clone before the grab is given up for this try. */
    private static final long CLONE_CONFIRM_MS = 3000;
    /** Grab attempts while a key is held down at the start (one every HELD_KEY_WAIT_MS). */
    private static final int HELD_KEY_TRIES = 10;
    private static final long HELD_KEY_WAIT_MS = 300;
    /** A failing session is retried after this, doubling up to BACKOFF_MAX_MS. */
    private static long errorBackoffMs = RETRY_MS;
    /** Shown by the daemon in its hello and fetched by the app over the daemon's HTTP API. */
    private static volatile String sessionToken;
    private static final int EOPNOTSUPP = 95;

    /** keymap.enabled && keymap.exclusiveCapture, from the config. Threads run only while true. */
    private static volatile boolean settingOn;
    private static Thread runThread, watcherThread, watchdogThread;
    private static volatile boolean active;
    /** elapsedRealtime of the loop's last tick, for the watchdog. */
    private static volatile long lastTick;
    private static volatile boolean stalled;
    /** uptimeMillis (the event clock) when the watchdog released the grab. */
    private static volatile long releasedAt;
    private static long backoffMs;
    /** What the loop is doing right now, for the watchdog's report. */
    private static volatile String phase = "idle";
    private static volatile Thread loopThread;
    /**
     * Setting on, car on and model allowed, refreshed by the watcher thread. Reading the config
     * file took up to 4 s on the car (2026-11-23, "slow iteration ... config=4068"), so the key
     * loop must never read it itself.
     */
    private static volatile boolean wantedFlag;
    /** Android keycodes with an enabled binding, refreshed by the watcher thread. */
    private static volatile Set<Integer> boundCodes = Collections.emptySet();
    private static String nativeLibDir;
    private static String lastError = "";

    /** Log lines from the key loop go through here, so a slow log write never holds a key. */
    private static final ThreadPoolExecutor LOG = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(256), r -> {
                Thread t = new Thread(r, "KeyGrabLog");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardPolicy());

    private KeyGrabDaemon() {}

    /** Called once from CameraDaemon startup. Reads the setting off the startup thread. */
    public static void start(String libDir) {
        nativeLibDir = libDir;
        Thread t = new Thread(KeyGrabDaemon::refresh, "KeyGrabStart");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Re-reads the setting and starts or stops the capture threads. Called at start and after a
     * key mapping save; with the setting off it starts nothing.
     */
    public static synchronized void refresh() {
        boolean on;
        try {
            // Not on DiLink 5, whatever the config says: the wheel keys never reach Android input there.
            on = UnifiedConfigManager.isKeymapEnabled()
                    && UnifiedConfigManager.getKeymap().optBoolean("exclusiveCapture", false)
                    && SteeringKeys.captureSupported();
        } catch (Throwable t) {
            on = false;
        }
        if (on != settingOn) log.info("exclusive capture setting " + (on ? "on" : "off"));
        settingOn = on;
        if (!on) {
            wantedFlag = false;   // the loop and the threads end within a poll
            return;
        }
        readConfig();
        watcherThread = startIfDead(watcherThread, KeyGrabDaemon::configWatcher, "KeyGrabConfig");
        watchdogThread = startIfDead(watchdogThread, KeyGrabDaemon::watchdog, "KeyGrabWatchdog");
        runThread = startIfDead(runThread, KeyGrabDaemon::run, "KeyGrab");
    }

    /**
     * True while the setting is on. When it is off, clears the calling thread's slot under the
     * same lock as {@link #refresh}, so an off-and-on-again toggle starts a fresh thread.
     */
    private static synchronized boolean keepRunning() {
        if (settingOn) return true;
        Thread me = Thread.currentThread();
        if (runThread == me) runThread = null;
        if (watcherThread == me) watcherThread = null;
        return false;
    }

    /** Like keepRunning, for the watchdog: it also stays while a grab is still held. */
    private static synchronized boolean keepWatching() {
        if (settingOn || active) return true;
        if (watchdogThread == Thread.currentThread()) watchdogThread = null;
        return false;
    }

    private static Thread startIfDead(Thread t, Runnable r, String name) {
        if (t != null && t.isAlive()) return t;
        Thread n = new Thread(r, name);
        n.setDaemon(true);
        n.start();
        return n;
    }

    /** True while the device is grabbed (keys are decided by the app when its bridge is up). */
    public static boolean isActive() { return active; }

    /**
     * Replays a native key tap (DOWN+UP) through the clone, for the dispatcher's
     * "block native single" replay. Returns false when not active or the keycode has no
     * raw code, so the caller falls back to {@code input keyevent}.
     */
    public static boolean injectAndroidKey(int androidCode) {
        KeyLayout l = SteeringKeys.layout();
        if (!active || l == null) return false;
        int raw = l.toRaw(androidCode);
        if (raw < 0) return false;
        int a = KeyGrabNative.nativeForward(raw, 1);
        int b = KeyGrabNative.nativeForward(raw, 0);
        log.info("inject key=" + androidCode + " raw=" + raw + " rc=" + a + "/" + b);
        return a == 0 && b == 0;
    }

    /**
     * Setting on, the car model confirmed or acknowledged by the owner ({@link
     * SteeringKeys#modelAllowed}), and the car on. Keys are only pressed with the car on, so the
     * grab follows ACC. Before AccSentryDaemon has reported ACC once (not authoritative), assume
     * on: a key pressed then means the car is on.
     */
    private static boolean wanted() {
        try {
            boolean acc = com.overdrive.app.monitor.AccMonitor.isAccOn()
                    || !com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative();
            return settingOn && acc && SteeringKeys.modelAllowed();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Reads wantedFlag and the bound keycodes. Watcher thread and refresh only. */
    private static void readConfig() {
        wantedFlag = wanted();
        Set<Integer> codes = new HashSet<>();
        try {
            JSONArray arr = UnifiedConfigManager.getKeymapBindings();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject b = arr.optJSONObject(i);
                if (b != null && b.optBoolean("enabled", true) && b.optInt("keycode", -1) > 0) {
                    codes.add(b.optInt("keycode"));
                }
            }
        } catch (Throwable ignored) { }
        // Keys with a steering-key automation trigger count as bound too.
        KeyLayout layout = SteeringKeys.layout();
        if (layout != null) {
            for (int i = 0; i < layout.size(); i++) {
                int code = layout.toAndroid(layout.rawAt(i));
                if (code > 0 && KeyAutomations.hasTrigger(code)) codes.add(code);
            }
        }
        boundCodes = Collections.unmodifiableSet(codes);
    }

    /** The connection from the app's KeyGrabBridge. Replaced when the app connects again. */
    private static final class Bridge {
        final Socket socket;
        final OutputStream out;
        final BufferedReader in;
        Bridge(Socket socket) throws java.io.IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
            this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        }
        void close() { try { socket.close(); } catch (Throwable ignored) { } }
    }

    private static volatile Bridge bridge;
    private static volatile long bridgeLostAt;

    /** The listening socket while a grab is on; closed when the grab ends. */
    private static volatile ServerSocket bridgeServer;
    private static volatile long lastRefusalLog;

    /**
     * Listens on 127.0.0.1:{@link KeyGrabBridge#PORT} while the grab is on and takes the app's
     * connection. Only OverDrive's own app may connect: the daemon runs as the shell user, which
     * can read the kernel's socket tables ({@link PeerUid}), the same check the web server uses for
     * loopback callers. A newer connection from the app replaces the old one.
     */
    private static void bridgeServer() {
        ServerSocket ss = null;
        try {
            // Another process may hold the port (a squatter): say so and keep trying. The app only
            // trusts a listener that shows this session's token, so a squatter gets nothing.
            long lastBindLog = 0;
            while (active) {
                ServerSocket s = new ServerSocket();
                try {
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), KeyGrabBridge.PORT), 2);
                    ss = s;
                    break;
                } catch (java.io.IOException busy) {
                    try { s.close(); } catch (Throwable ignored) { }
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastBindLog > 60_000) {
                        lastBindLog = now;
                        logLater("app bridge: port " + KeyGrabBridge.PORT + " is taken (" + busy.getMessage()
                                + "); keys pass unchanged, retrying");
                    }
                    Thread.sleep(2000);
                }
            }
            if (ss == null) return;
            bridgeServer = ss;
            if (!active) return;
            while (active) {
                Socket sock = ss.accept();
                int uid = PeerUid.of(sock);
                if (!OverDriveApps.isOwnApp(uid)) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastRefusalLog > 60_000) {
                        lastRefusalLog = now;
                        logLater("app bridge: refused connection from uid " + uid);
                    }
                    try { sock.close(); } catch (Throwable ignored) { }
                    continue;
                }
                try {
                    sock.setTcpNoDelay(true);
                    sock.setSoTimeout(1000);
                    Bridge b = new Bridge(sock);
                    String token = sessionToken;
                    if (token == null || !"OK".equals(send(b.out, b.in, "H " + token))) { b.close(); continue; }
                    sock.setSoTimeout(DECIDE_TIMEOUT_MS);
                    Bridge old = bridge;
                    bridge = b;
                    if (old != null) old.close();
                    long gone = bridgeLostAt == 0 ? 0 : SystemClock.elapsedRealtime() - bridgeLostAt;
                    log.info(gone == 0 ? "app bridge connected (uid " + uid + ")"
                            : "app bridge back after " + gone + " ms");
                    bridgeLostAt = 0;
                } catch (Throwable t) {
                    try { sock.close(); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable t) {
            if (active) logLater("app bridge: listen on " + KeyGrabBridge.PORT + " failed (" + t.getMessage()
                    + "); keys pass unchanged");
        } finally {
            if (bridgeServer == ss) bridgeServer = null;
            try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
        }
    }

    private static void dropBridge(Bridge b, String why) {
        if (bridge == b) bridge = null;
        b.close();
        if (bridgeLostAt == 0) bridgeLostAt = SystemClock.elapsedRealtime();
        logLater("app bridge lost (" + why + "); grab kept, keys pass unchanged until it is back");
    }

    private static void run() {
        while (keepRunning()) {
            try {
                if (!wantedFlag) { Thread.sleep(CONFIG_POLL_MS); continue; }
                String err = session();
                if (err != null) {
                    // Log a repeating failure once, not every retry, and back off: each try opens
                    // the device and creates the clone again.
                    if (!err.equals(lastError)) log.warn("not grabbing: " + err + "; next try in " + errorBackoffMs / 1000 + " s");
                    lastError = err;
                    long until = SystemClock.elapsedRealtime() + errorBackoffMs;
                    errorBackoffMs = Math.min(errorBackoffMs * 2, BACKOFF_MAX_MS);
                    while (settingOn && wantedFlag && SystemClock.elapsedRealtime() < until) Thread.sleep(500);
                } else {
                    lastError = "";
                    errorBackoffMs = RETRY_MS;
                }
                if (backoffMs > 0) {
                    log.warn("watchdog released the grab; next grab in " + backoffMs / 1000 + " s");
                    long until = SystemClock.elapsedRealtime() + backoffMs;
                    while (settingOn && SystemClock.elapsedRealtime() < until) Thread.sleep(CONFIG_POLL_MS);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                log.error("loop error: " + t);
                try { Thread.sleep(RETRY_MS); } catch (InterruptedException e) { return; }
            }
        }
        log.info("capture threads stopped (setting off)");
    }

    /**
     * One grab session. Returns null when it ended normally, or why it couldn't run. The grab
     * does not depend on the app: while the bridge is away every key is forwarded unchanged.
     */
    private static String session() throws Exception {
        if (!KeyGrabNative.load(nativeLibDir)) return "libkeygrab: " + KeyGrabNative.loadError();
        String device = findDevice();
        if (device == null) return "no input device named " + DEVICE_NAME;
        // After findDevice: the layout file is chosen by the device's vendor and product ids.
        KeyLayout layout = SteeringKeys.layout();
        if (layout == null) return "no key layout for " + DEVICE_NAME;

        // Android's devices with this name before the clone exists: the clone is the one that is new.
        java.util.Set<Integer> before = androidDeviceIdsNamed(DEVICE_NAME);
        if (before == null) return "can't read Android's input devices, so the clone can't be confirmed; not grabbing";
        int rc = KeyGrabNative.nativeOpen(device);
        if (rc == -EOPNOTSUPP) return device + " also reports a dial or axis (EV_REL/EV_ABS); not grabbing it";
        if (rc != 0) return "open " + device + " failed errno " + -rc;
        // Grab only once Android has opened the clone: otherwise every wheel key would be dead.
        String cloneProblem = waitForClone(before);
        if (cloneProblem != null) {
            KeyGrabNative.nativeClose();
            return cloneProblem;
        }
        rc = grabWithNoKeyHeld();
        if (rc != 0) {
            KeyGrabNative.nativeClose();
            return rc == -EBUSY_HELD ? "a key stayed held down at grab start" : "grab failed errno " + -rc;
        }
        KeyFlow flow = null;
        String why = "setup failed";
        try {
            // Keys pressed between open and grab reached Android directly; KeyFlow drops them.
            flow = new KeyFlow(SystemClock.uptimeMillis());
            stalled = false;
            lastTick = SystemClock.elapsedRealtime();
            bridge = null;
            bridgeLostAt = 0;
            sessionToken = newToken();
            active = true;
            log.info("GRAB ON " + device);
            Thread c = new Thread(KeyGrabDaemon::bridgeServer, "KeyGrabBridgeServer");
            c.setDaemon(true);
            c.start();
            why = loop(layout, flow);
        } finally {
            active = false;
            sessionToken = null;
            ServerSocket ss = bridgeServer;
            try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
            // Keys whose DOWN reached Android get their UP before the clone goes away.
            if (flow != null) {
                for (int raw : flow.forwardedDown()) KeyGrabNative.nativeForward(raw, 0);
            }
            KeyGrabNative.nativeGrab(false);
            Bridge b = bridge;
            bridge = null;
            if (b != null) {
                try { b.socket.setSoTimeout(500); send(b.out, b.in, "B"); } catch (Throwable ignored) { }
                b.close();
            }
            KeyGrabNative.nativeClose();
        }
        log.info("GRAB OFF (" + why + ")");
        if (why.startsWith("watchdog")) {
            backoffMs = backoffMs == 0 ? BACKOFF_FIRST_MS : Math.min(backoffMs * 2, BACKOFF_MAX_MS);
        } else {
            backoffMs = 0;
        }
        return null;
    }

    private static final int EBUSY_HELD = 16;

    /**
     * Grabs the source with no key down on it: a key held across the grab start would stay down
     * in Android, since its UP would only reach the clone. Retries for a few seconds. 0, a
     * negative errno, or -EBUSY_HELD when a key stayed down.
     */
    private static int grabWithNoKeyHeld() throws InterruptedException {
        for (int i = 0; i < HELD_KEY_TRIES; i++) {
            int rc = KeyGrabNative.nativeGrab(true);
            if (rc != 0) return rc;
            int down = KeyGrabNative.nativeKeysDown();
            if (down <= 0) return 0;   // none down, or the state can't be read: go on
            KeyGrabNative.nativeGrab(false);
            if (i == 0) log.info(down + " key(s) held down at grab start; waiting for release");
            Thread.sleep(HELD_KEY_WAIT_MS);
        }
        return -EBUSY_HELD;
    }

    /**
     * Waits until Android lists the clone: an input device with the wheel device's name whose id
     * was not there before the clone was made ([before]). Null when it does; a reason when it
     * never shows up or the list can't be read, as the grab would then leave the wheel keys dead.
     */
    private static String waitForClone(java.util.Set<Integer> before) throws InterruptedException {
        long until = SystemClock.elapsedRealtime() + CLONE_CONFIRM_MS;
        while (true) {
            java.util.Set<Integer> now = androidDeviceIdsNamed(DEVICE_NAME);
            if (now == null) return "can't read Android's input devices, so the clone can't be confirmed";
            if (isNewDevice(before, now)) return null;
            if (SystemClock.elapsedRealtime() >= until) {
                return "Android did not open the key clone within " + CLONE_CONFIRM_MS + " ms (" + now.size()
                        + " device(s) named " + DEVICE_NAME + ", none new)";
            }
            Thread.sleep(100);
        }
    }

    /** True when [now] has a device id that [before] didn't: the clone made in between. */
    static boolean isNewDevice(java.util.Set<Integer> before, java.util.Set<Integer> now) {
        for (int id : now) if (!before.contains(id)) return true;
        return false;
    }

    /** Ids of the input devices Android has open with this name, or null when the list can't be read. */
    private static java.util.Set<Integer> androidDeviceIdsNamed(String name) {
        try {
            Class<?> im = Class.forName("android.hardware.input.InputManager");
            Object m = im.getMethod("getInstance").invoke(null);
            int[] ids = (int[]) im.getMethod("getInputDeviceIds").invoke(m);
            java.lang.reflect.Method get = im.getMethod("getInputDevice", int.class);
            java.util.Set<Integer> out = new java.util.HashSet<>();
            for (int id : ids) {
                Object d = get.invoke(m, id);
                if (d instanceof android.view.InputDevice && name.equals(((android.view.InputDevice) d).getName())) out.add(id);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String newToken() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(java.util.Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    /** This grab session's bridge token, or null without a grab. For OverDrive's own app only. */
    public static String bridgeToken() { return sessionToken; }

    private static String loop(KeyLayout layout, KeyFlow flow) throws Exception {
        int[] ev = new int[4];
        loopThread = Thread.currentThread();
        try {
            while (true) {
                long now = SystemClock.elapsedRealtime();
                lastTick = now;
                if (stalled) return "watchdog: loop stalled (" + forwardHeld(ev, flow) + ")";
                long tRead, tPre = 0, tAuto = 0, tDecide = 0, tForward = 0;
                if (!wantedFlag) return "setting off or car off";
                phase = "read";
                long r0 = System.nanoTime();
                int rc = KeyGrabNative.nativeRead(ev, READ_TIMEOUT_MS);
                tRead = (System.nanoTime() - r0) / 1_000_000;
                if (rc < 0) return "read error errno " + -rc;
                String what = "timeout";
                if (rc > 0) {
                    int raw = ev[0], value = ev[1];
                    long evMs = ev[2] * 1000L + ev[3] / 1000;
                    int code = layout.toAndroid(raw);
                    long p0 = System.nanoTime();
                    if (SteeringKeys.record(DEVICE_NAME, raw, code, layout.label(raw), value)) {
                        logLater("first key on '" + DEVICE_NAME + "': raw=" + raw + " key=" + code
                                + " label=" + layout.label(raw));
                    }
                    // A key is bound when it has a binding or a steering-key automation trigger (both in
                    // boundCodes, read by the config watcher, so nothing here touches the automations).
                    KeyFlow.Verdict verdict = flow.decide(raw, value, evMs, SystemClock.uptimeMillis(),
                            code >= 0 && boundCodes.contains(code));
                    tPre = (System.nanoTime() - p0) / 1_000_000;
                    Bridge b = bridge;
                    boolean forward = verdict == KeyFlow.Verdict.FORWARD || verdict == KeyFlow.Verdict.TELL_AND_FORWARD;
                    String why = verdict.name().toLowerCase(java.util.Locale.ROOT);
                    // Automations first: a matched trigger consumes the DOWN; its repeats and UP then come as
                    // TELL and are handled here too, so the automation releases the key.
                    String auto = null;
                    if ((verdict == KeyFlow.Verdict.ASK || verdict == KeyFlow.Verdict.TELL) && code >= 0) {
                        phase = "automations key " + code;
                        long a0 = System.nanoTime();
                        auto = KeyAutomations.handle(code, value);
                        tAuto = (System.nanoTime() - a0) / 1_000_000;
                    }
                    if (auto != null) {
                        forward = false;
                        why = auto;
                    } else if ((verdict == KeyFlow.Verdict.ASK || verdict == KeyFlow.Verdict.TELL
                            || verdict == KeyFlow.Verdict.TELL_AND_FORWARD) && code >= 0) {
                        if (b == null) {
                            if (verdict == KeyFlow.Verdict.ASK) { forward = true; why = "pass (app away)"; }
                        } else {
                            phase = "decide key " + code;
                            long d0 = System.nanoTime();
                            String answer = null;
                            String lost = null;
                            try {
                                answer = send(b.out, b.in, "K " + code + " " + (value != 0 ? 1 : 0)
                                        + " " + (value == 2 ? 1 : 0));
                                if (answer == null) lost = "closed";
                            } catch (SocketTimeoutException e) {
                                lost = "no answer within " + DECIDE_TIMEOUT_MS + " ms";
                            } catch (java.io.IOException e) {
                                lost = e.getMessage();
                            }
                            tDecide = (System.nanoTime() - d0) / 1_000_000;
                            if (verdict == KeyFlow.Verdict.ASK) {
                                forward = !"C".equals(answer);
                                why = (forward ? "pass" : "consume") + " " + tDecide + "ms";
                            }
                            if (lost != null) dropBridge(b, lost + ", key " + code);
                        }
                    }
                    if (forward) {
                        phase = "forward";
                        long f0 = System.nanoTime();
                        KeyGrabNative.nativeForward(raw, value);
                        tForward = (System.nanoTime() - f0) / 1_000_000;
                    }
                    flow.done(raw, value, verdict, forward);
                    what = "raw=" + raw + " key=" + code + " " + valueName(value) + " " + why
                            + (forward ? " -> forwarded" : "");
                    logLater(what);
                }
                long total = SystemClock.elapsedRealtime() - now;
                if (total > SLOW_ITERATION_MS) {
                    logLater("slow iteration " + total + " ms: read=" + tRead + " pre=" + tPre + " automations=" + tAuto
                            + " decide=" + tDecide + " forward=" + tForward + " (" + what + ")");
                }
            }
        } finally {
            phase = "idle";
            loopThread = null;
        }
    }

    /**
     * After a watchdog release: keys that arrived while the device was still grabbed reached
     * nobody. The UP of a key whose DOWN was forwarded is always sent; other events only when
     * younger than {@link KeyFlow#MAX_AGE_MS}, so nothing fires late. Keys stamped after the
     * release were already delivered to Android directly and are skipped.
     */
    private static String forwardHeld(int[] ev, KeyFlow flow) {
        long cutoff = releasedAt;
        int forwarded = 0, dropped = 0, skipped = 0;
        while (KeyGrabNative.nativeRead(ev, 0) > 0) {
            int raw = ev[0], value = ev[1];
            long tMs = ev[2] * 1000L + ev[3] / 1000;
            if (tMs > cutoff) { skipped++; continue; }
            // Unbound: the stock behaviour (pass), within the age limit.
            KeyFlow.Verdict v = flow.decide(raw, value, tMs, SystemClock.uptimeMillis(), false);
            boolean send = v == KeyFlow.Verdict.FORWARD || v == KeyFlow.Verdict.TELL_AND_FORWARD;
            if (send) { KeyGrabNative.nativeForward(raw, value); forwarded++; } else dropped++;
            flow.done(raw, value, v, send);
        }
        return forwarded + " held key events forwarded, " + dropped + " too old or consumed dropped, "
                + skipped + " after release skipped";
    }

    private static String send(OutputStream out, BufferedReader in, String line) throws java.io.IOException {
        out.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return in.readLine();
    }

    private static void logLater(String line) {
        LOG.execute(() -> log.info(line));
    }

    private static String valueName(int v) { return v == 1 ? "DOWN" : v == 0 ? "UP" : "REPEAT"; }

    /**
     * /dev/input/eventN named simulate-keys, skipping our own clone (phys tag). Asks the device
     * nodes themselves: SELinux denies the shell domain /sys/class/input/<n>/device/name.
     */
    private static String findDevice() {
        File[] nodes = new File("/dev/input").listFiles();
        if (nodes == null) return null;
        java.util.Arrays.sort(nodes);
        for (File n : nodes) {
            if (!n.getName().startsWith("event")) continue;
            String info = KeyGrabNative.nativeDeviceInfo(n.getPath());
            if (info == null) continue;
            String[] f = info.split("\\|", -1);
            String name = f[0];
            String phys = f.length > 1 ? f[1] : "";
            if (DEVICE_NAME.equals(name) && !CLONE_PHYS.equals(phys)) {
                if (f.length >= 5) {
                    try {
                        SteeringKeys.setDeviceIds(Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4]));
                    } catch (NumberFormatException ignored) { }
                }
                return n.getPath();
            }
        }
        return null;
    }

    /**
     * Keeps [wantedFlag] and the bound keys current, off the key loop, and writes the press
     * counts now and then. Runs only while the setting is on.
     */
    private static void configWatcher() {
        long nextFlush = 0;
        while (keepRunning()) {
            long c0 = System.nanoTime();
            boolean before = wantedFlag;
            KeyAutomations.warmUp();   // before readConfig, which asks it for the trigger keys
            readConfig();
            long ms = (System.nanoTime() - c0) / 1_000_000;
            if (wantedFlag != before) log.info("wanted: " + (wantedFlag ? "on" : "off") + " (setting and car on/off)");
            if (ms > SLOW_ITERATION_MS) log.warn("config read took " + ms + " ms (off the key loop)");
            long now = SystemClock.elapsedRealtime();
            if (now >= nextFlush) {
                nextFlush = now + FLUSH_MS;
                SteeringKeys.flush();
            }
            try { Thread.sleep(CONFIG_POLL_MS); } catch (InterruptedException e) { return; }
        }
        wantedFlag = false;
        SteeringKeys.flush();
    }

    /**
     * Releases the grab if the read loop stops ticking, so the wheel keys can't go dead. Uses
     * elapsedRealtime, so a wall-clock change can't trip it. Runs while the setting is on or a
     * grab is still held.
     */
    private static void watchdog() {
        while (keepWatching()) {
            try { Thread.sleep(500); } catch (InterruptedException e) { return; }
            long idle = SystemClock.elapsedRealtime() - lastTick;
            if (active && !stalled && idle > STALL_MS) {
                releasedAt = SystemClock.uptimeMillis();
                stalled = true;
                int rc = KeyGrabNative.nativeGrab(false);
                StringBuilder where = new StringBuilder();
                Thread t = loopThread;
                if (t != null) {
                    StackTraceElement[] st = t.getStackTrace();
                    for (int i = 0; i < Math.min(st.length, 12); i++) where.append("\n    at ").append(st[i]);
                }
                log.error("watchdog: loop stalled " + idle + " ms in phase '" + phase
                        + "', grab released rc=" + rc + where);
            }
        }
    }
}
