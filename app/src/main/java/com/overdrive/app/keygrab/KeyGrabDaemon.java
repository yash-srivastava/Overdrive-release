package com.overdrive.app.keygrab;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * Exclusive steering-wheel key capture, daemon side (UID 2000, the only process allowed
 * to open the input device).
 *
 * <p>When {@code keymap.enabled} and {@code keymap.exclusiveCapture} are both on, this grabs
 * the BYD "simulate-keys" evdev device and clones it through uinput. Each key goes to the
 * app's {@link KeyGrabBridge}, which runs it through
 * {@code KeyMapDispatcher.onKey} exactly as the accessibility filter would and answers
 * consume or pass. Passed keys are written to the clone, so the car's own handling sees
 * them unchanged; consumed keys never reach Android, including the actions BYD runs before
 * the accessibility filter (Phone, Mode, Mute, Voice long).
 *
 * <p>The grab follows the car: on while keymap.exclusiveCapture is on and ACC is on, off
 * otherwise. It does not depend on the app: if the bridge drops (app process restarted by
 * BYD or the a11y watchdog), the grab is kept and every key is forwarded unchanged until the
 * connector thread has the bridge back (retry every 250 ms). A stalled loop (watchdog) or a
 * read error releases the grab; the kernel releases it and removes the clone if this process
 * dies.
 */
public final class KeyGrabDaemon {

    private static final DaemonLogger log = DaemonLogger.getInstance("KeyGrab");

    static final String DEVICE_NAME = "simulate-keys";
    private static final String CLONE_PHYS = "overdrive-keygrab";

    private static final int DECIDE_TIMEOUT_MS = 150;
    private static final int READ_TIMEOUT_MS = 250;
    private static final long CONFIG_POLL_MS = 3000;
    /** How often the connector retries the app bridge while it is away. */
    private static final long BRIDGE_RETRY_MS = 250;
    private static final long RETRY_MS = 10000;
    /**
     * The read loop ticks at least every READ_TIMEOUT_MS + DECIDE_TIMEOUT_MS. 2 s released the
     * grab five times in one drive (2026-11-23) under ordinary load; the watchdog is only a
     * safety net against a hung loop, so give it room.
     */
    private static final long STALL_MS = 5000;
    /** One loop iteration slower than this gets a timing line, to find what stalls. */
    private static final long SLOW_ITERATION_MS = 500;
    /** Lets Android's EventHub open the clone before the source goes quiet. */
    private static final long CLONE_SETTLE_MS = 500;

    private static volatile boolean started;
    private static volatile boolean active;
    private static volatile long lastTick;
    private static volatile boolean stalled;
    /** Wall time the watchdog released the grab; keys read after a stall from before it are forwarded. */
    private static volatile long releasedAt;
    /** What the loop is doing right now, for the watchdog's report. */
    private static volatile String phase = "idle";
    private static volatile Thread loopThread;
    /**
     * keymap.enabled && keymap.exclusiveCapture, refreshed by its own thread. Reading the config
     * file took up to 4 s on the car (2026-11-23, "slow iteration ... config=4068"), so the key
     * loop must never read it itself.
     */
    private static volatile boolean wantedFlag;
    private static String nativeLibDir;
    private static String lastError = "";

    private KeyGrabDaemon() {}

    /** Idempotent. Called once from CameraDaemon startup. */
    public static synchronized void start(String libDir) {
        if (started) return;
        started = true;
        nativeLibDir = libDir;
        Thread t = new Thread(KeyGrabDaemon::run, "KeyGrab");
        t.setDaemon(true);
        t.start();
        Thread c = new Thread(KeyGrabDaemon::configWatcher, "KeyGrabConfig");
        c.setDaemon(true);
        c.start();
        Thread w = new Thread(KeyGrabDaemon::watchdog, "KeyGrabWatchdog");
        w.setDaemon(true);
        w.start();
        // Passive key logger, on every car and whatever the settings (never grabs).
        KeyObserver.start(libDir);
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
     * grab follows ACC.
     * Before AccSentryDaemon has reported ACC once (not authoritative), assume on: a key pressed
     * then means the car is on.
     */
    private static boolean wanted() {
        try {
            boolean setting = UnifiedConfigManager.isKeymapEnabled()
                    && UnifiedConfigManager.getKeymap().optBoolean("exclusiveCapture", false);
            boolean acc = com.overdrive.app.monitor.AccMonitor.isAccOn()
                    || !com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative();
            return setting && acc && SteeringKeys.modelAllowed();
        } catch (Throwable t) {
            return false;
        }
    }

    /** The connection to the app's KeyGrabBridge. Replaced by the connector thread when it drops. */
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

    /** Tries to (re)connect to the app's bridge every BRIDGE_RETRY_MS while the grab is on. */
    private static void connector() {
        while (active) {
            if (bridge == null) {
                Socket sock = new Socket();
                try {
                    sock.setTcpNoDelay(true);
                    sock.connect(new InetSocketAddress("127.0.0.1", KeyGrabBridge.PORT), 1000);
                    sock.setSoTimeout(1000);
                    Bridge b = new Bridge(sock);
                    if ("OK".equals(send(b.out, b.in, "H"))) {
                        sock.setSoTimeout(DECIDE_TIMEOUT_MS);
                        bridge = b;
                        long gone = bridgeLostAt == 0 ? 0 : System.currentTimeMillis() - bridgeLostAt;
                        log.info(gone == 0 ? "app bridge connected" : "app bridge back after " + gone + " ms");
                        bridgeLostAt = 0;
                    } else {
                        b.close();
                    }
                } catch (Throwable t) {
                    try { sock.close(); } catch (Throwable ignored) { }
                }
            }
            try { Thread.sleep(BRIDGE_RETRY_MS); } catch (InterruptedException e) { return; }
        }
    }

    private static void dropBridge(Bridge b, String why) {
        if (bridge == b) bridge = null;
        b.close();
        if (bridgeLostAt == 0) bridgeLostAt = System.currentTimeMillis();
        log.warn("app bridge lost (" + why + "); grab kept, keys pass unchanged until it is back");
    }

    private static void run() {
        while (true) {
            try {
                if (!wanted()) { Thread.sleep(CONFIG_POLL_MS); continue; }
                wantedFlag = true;   // just read; the watcher thread keeps it current from here
                String err = session();
                if (err != null) {
                    // Log a repeating failure once, not every retry.
                    if (!err.equals(lastError)) log.warn("not grabbing: " + err);
                    lastError = err;
                    Thread.sleep(RETRY_MS);
                } else {
                    lastError = "";
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                log.error("loop error: " + t);
                try { Thread.sleep(RETRY_MS); } catch (InterruptedException e) { return; }
            }
        }
    }

    /**
     * One grab session. Returns null when it ended normally, or why it couldn't run. The grab
     * does not depend on the app: while the bridge is away every key is forwarded unchanged.
     */
    private static String session() throws Exception {
        if (!KeyGrabNative.load(nativeLibDir)) return "libkeygrab: " + KeyGrabNative.loadError();
        KeyLayout layout = SteeringKeys.layout();
        if (layout == null) return "no key layout " + SteeringKeys.LAYOUT;
        String device = findDevice();
        if (device == null) return "no input device named " + DEVICE_NAME;

        int rc = KeyGrabNative.nativeOpen(device);
        if (rc != 0) return "open " + device + " failed errno " + -rc;
        Thread.sleep(CLONE_SETTLE_MS);
        rc = KeyGrabNative.nativeGrab(true);
        if (rc != 0) {
            KeyGrabNative.nativeClose();
            return "grab failed errno " + -rc;
        }
        stalled = false;
        lastTick = System.currentTimeMillis();
        bridge = null;
        bridgeLostAt = 0;
        active = true;
        log.info("GRAB ON " + device);
        Thread c = new Thread(KeyGrabDaemon::connector, "KeyGrabConnector");
        c.setDaemon(true);
        c.start();
        String why;
        try {
            why = loop(layout);
        } finally {
            active = false;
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
        return null;
    }

    private static String loop(KeyLayout layout) throws Exception {
        int[] ev = new int[4];
        loopThread = Thread.currentThread();
        try {
            while (true) {
                long now = System.currentTimeMillis();
                lastTick = now;
                if (stalled) return "watchdog: loop stalled (" + forwardHeld(ev) + ")";
                long tRead, tDecide = 0, tForward = 0, tLog = 0;
                if (!wantedFlag) return "setting off or car off";
                phase = "read";
                long r0 = System.nanoTime();
                int rc = KeyGrabNative.nativeRead(ev, READ_TIMEOUT_MS);
                tRead = (System.nanoTime() - r0) / 1_000_000;
                if (rc < 0) return "read error errno " + -rc;
                String what = "timeout";
                if (rc > 0) {
                    int raw = ev[0], value = ev[1];
                    int code = layout.toAndroid(raw);
                    if (SteeringKeys.record(DEVICE_NAME, raw, code, layout.label(raw), value,
                            ev[2] * 1000L + ev[3] / 1000)) {
                        log.info("first key on '" + DEVICE_NAME + "': raw=" + raw + " key=" + code
                                + " label=" + layout.label(raw));
                    }
                    Bridge b = bridge;
                    boolean consume = false;
                    phase = "automations key " + code;
                    String auto = code < 0 ? null : KeyAutomations.handle(code, value);
                    if (auto != null) {
                        consume = true;
                        what = auto;
                    } else if (code < 0) {
                        what = "raw=" + raw + " " + valueName(value) + " unmapped -> pass";
                    } else if (b == null) {
                        what = "raw=" + raw + " key=" + code + " " + valueName(value) + " pass (app away)";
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
                        consume = "C".equals(answer);
                        what = "raw=" + raw + " key=" + code + " " + valueName(value)
                                + (consume ? " consume" : " pass") + " " + tDecide + "ms";
                        if (lost != null) dropBridge(b, lost + ", key " + code);
                    }
                    if (!consume) {
                        phase = "forward";
                        long f0 = System.nanoTime();
                        KeyGrabNative.nativeForward(raw, value);
                        tForward = (System.nanoTime() - f0) / 1_000_000;
                    }
                    phase = "log";
                    long l0 = System.nanoTime();
                    log.info(what);
                    tLog = (System.nanoTime() - l0) / 1_000_000;
                }
                long total = System.currentTimeMillis() - now;
                if (total > SLOW_ITERATION_MS) {
                    log.warn("slow iteration " + total + " ms: read=" + tRead
                            + " decide=" + tDecide + " forward=" + tForward + " log=" + tLog + " (" + what + ")");
                }
            }
        } finally {
            phase = "idle";
            loopThread = null;
        }
    }

    /**
     * After a watchdog release: keys that arrived while the device was still grabbed reached
     * nobody, so forward them now. Keys stamped after the release were already delivered to
     * Android directly and are skipped, so nothing is doubled.
     */
    private static String forwardHeld(int[] ev) {
        long cutoff = releasedAt;
        int forwarded = 0, skipped = 0;
        while (KeyGrabNative.nativeRead(ev, 0) > 0) {
            long tMs = ev[2] * 1000L + ev[3] / 1000;
            if (tMs <= cutoff) {
                KeyGrabNative.nativeForward(ev[0], ev[1]);
                forwarded++;
                log.info("held during stall: raw=" + ev[0] + " " + valueName(ev[1]) + " -> forwarded");
            } else {
                skipped++;
            }
        }
        return forwarded + " held key events forwarded, " + skipped + " after release skipped";
    }

    private static String send(OutputStream out, BufferedReader in, String line) throws java.io.IOException {
        out.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return in.readLine();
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
            int bar = info.indexOf('|');
            String name = bar < 0 ? info : info.substring(0, bar);
            String phys = bar < 0 ? "" : info.substring(bar + 1);
            if (DEVICE_NAME.equals(name) && !CLONE_PHYS.equals(phys)) return n.getPath();
        }
        return null;
    }

    /** Keeps [wantedFlag] current, off the key loop; logs when a config read is slow. */
    private static void configWatcher() {
        while (true) {
            long c0 = System.nanoTime();
            boolean w = wanted();
            long ms = (System.nanoTime() - c0) / 1_000_000;
            if (w != wantedFlag) log.info("wanted: " + (w ? "on" : "off") + " (setting and car on/off)");
            wantedFlag = w;
            KeyAutomations.warmUp();
            if (ms > SLOW_ITERATION_MS) log.warn("config read took " + ms + " ms (off the key loop)");
            try { Thread.sleep(CONFIG_POLL_MS); } catch (InterruptedException e) { return; }
        }
    }

    /** Releases the grab if the read loop stops ticking, so the wheel keys can't go dead. */
    private static void watchdog() {
        while (true) {
            try { Thread.sleep(500); } catch (InterruptedException e) { return; }
            long idle = System.currentTimeMillis() - lastTick;
            if (active && !stalled && idle > STALL_MS) {
                releasedAt = System.currentTimeMillis();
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
