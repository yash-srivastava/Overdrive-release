package com.overdrive.app.keygrab;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;

import com.overdrive.app.services.KeyMapDispatcher;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * App-process end of exclusive key capture. {@link KeyGrabDaemon} grabs the wheel-key
 * device and asks here, per bound key, whether {@link KeyMapDispatcher} consumes it, so the
 * bindings, gesture logic and key capture behave exactly as with the accessibility filter.
 *
 * <p>The app connects to the daemon on loopback, and the daemon asks over that connection. One
 * line per request, one line back:
 * {@code H <token>} -> {@code OK} (grab starting; the token proves the daemon), {@code K <keycode> <down 0|1> <repeat 0|1>} ->
 * {@code C} consume / {@code P} pass, {@code B} -> {@code OK} (grab released).
 *
 * <p>It connects only while keymap and exclusive capture are both on ({@link #setListening},
 * driven by the dispatcher's config snapshot). The daemon listens only while it holds the grab
 * and accepts only OverDrive's own app: as the shell user it can read the kernel's socket tables
 * to see who connects, which an app process on the head unit is not allowed to do.
 */
public final class KeyGrabBridge {

    private static final String TAG = "KeyGrabBridge";
    public static final int PORT = 19884;
    private static final String APP_PROCESS = "com.overdrive.app";
    /** How long to wait for the daemon's first line (H) on a new connection. */
    private static final int HELLO_TIMEOUT_MS = 2000;
    /** Retry while the daemon is not listening (no grab: car off, or capture starting). */
    private static final long RETRY_MS = 2000;
    /**
     * How long a key waits for the main thread before it is given up (and then never runs).
     * Below the daemon's 150 ms, with room for a decision already running to finish.
     */
    private static final long DECIDE_WAIT_MS = 100, RUNNING_GRACE_MS = 40;

    /** Created on first use, so the class loads without a looper (unit tests). */
    private static volatile Handler main;
    private static final Object LOCK = new Object();
    private static Socket current;
    private static volatile boolean listening;
    /** Bumped on every start, so a connector thread from an earlier start stops. */
    private static volatile int generation;
    private static volatile boolean active;

    private KeyGrabBridge() {}

    /** Main app process: loads the keymap snapshot once, which opens the bridge if capture is on. */
    public static void start() {
        if (!APP_PROCESS.equals(Application.getProcessName())) return;
        KeyMapDispatcher.INSTANCE.warmUp();
    }

    /** Starts or stops connecting to the daemon. Called with every dispatcher config refresh. */
    public static void setListening(boolean on) {
        if (!APP_PROCESS.equals(Application.getProcessName())) return;
        synchronized (LOCK) {
            if (on == listening) return;
            listening = on;
            if (on) {
                int gen = ++generation;
                Thread t = new Thread(() -> serve(gen), "keygrab-bridge");
                t.setDaemon(true);
                t.start();
            } else {
                try { if (current != null) current.close(); } catch (Throwable ignored) { }
                current = null;
            }
        }
        Log.i(TAG, on ? "connecting (exclusive capture on)" : "stopped (exclusive capture off)");
    }

    /** Forwarded events the dispatcher already saw through the bridge. */
    static final KeySeen SEEN = new KeySeen();

    /**
     * For the a11y filter, with a forwarded event from the clone: true when the dispatcher already
     * ran this event through the bridge, so it must not see the copy again. Otherwise (an unbound
     * key the daemon passed alone, or a key forwarded while the app was away or late) the caller
     * hands it to the hidden Service Mode exit watch, which every wheel key must reach once.
     */
    public static boolean seenByBridge(KeyEvent event) {
        return SEEN.take(event.getKeyCode(), event.getAction() == KeyEvent.ACTION_DOWN,
                event.getRepeatCount(), android.os.SystemClock.uptimeMillis());
    }

    /** True while the daemon holds the grab and routes keys through here. */
    public static boolean isActive() { return active; }

    /**
     * True for a key the accessibility filter must pass untouched: while the grab is on,
     * the real device is silent, so a key from a device with that name came from the
     * daemon's clone and was already decided.
     */
    public static boolean isForwardedEvent(KeyEvent event) {
        if (!active) return false;
        InputDevice d = event.getDevice();
        return d != null && KeyGrabDaemon.DEVICE_NAME.equals(d.getName());
    }

    private static void serve(int gen) {
        boolean logged = false;
        while (listening && gen == generation) {
            Socket s = new Socket();
            try {
                synchronized (LOCK) {
                    if (!listening || gen != generation) return;
                    current = s;
                }
                s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 1000);
                Log.i(TAG, "connected to the key daemon");
                logged = false;
                handle(s);
            } catch (Throwable t) {
                // Refused while the daemon holds no grab (car off): retry quietly.
                if (listening && !logged) { Log.i(TAG, "daemon not listening: " + t.getMessage()); logged = true; }
            } finally {
                try { s.close(); } catch (Throwable ignored) { }
                if (active) Log.i(TAG, "grab inactive (connection closed)");
                active = false;
            }
            try { Thread.sleep(RETRY_MS); } catch (InterruptedException e) { return; }
        }
    }

    private static void handle(Socket s) throws Exception {
        s.setTcpNoDelay(true);
        s.setSoTimeout(HELLO_TIMEOUT_MS);
        // Lines are read with a length cap, so a listener can't make the app buffer without end.
        java.io.InputStream in = new java.io.BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        // The first line must be the daemon's hello with this grab session's token, fetched over
        // the daemon's HTTP API (only OverDrive's own app may read it). Anything else listening on
        // the port can't show it, so the connection is closed before a single line is acted on.
        String first = readLine(in, MAX_HELLO_BYTES);
        if (first == null) return;
        String expected = fetchToken();
        if (!helloMatches(first, expected)) {
            Log.w(TAG, "closed: the listener did not show this session's token"
                    + (expected == null ? " (no token from the daemon)" : ""));
            return;
        }
        active = true;
        s.setSoTimeout(0);   // the daemon keeps the connection open between keys
        KeyMapDispatcher.INSTANCE.warmUp();
        Log.i(TAG, "grab active");
        out.write("OK\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String line;
        while ((line = readLine(in, MAX_LINE_BYTES)) != null) {
            String reply;
            if (line.startsWith("K ") && active) {
                reply = decide(line) ? "C" : "P";
            } else if ("B".equals(line)) {
                active = false;
                Log.i(TAG, "grab inactive");
                reply = "OK";
            } else {
                reply = "ERR";
            }
            out.write((reply + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    /** Longest hello ("H " and the 32-character token) and key line the bridge reads, with room. */
    static final int MAX_HELLO_BYTES = 128, MAX_LINE_BYTES = 64;

    /**
     * One line of ASCII without its end, or null at end of stream. Throws when it runs over
     * [max] bytes, which ends the connection.
     */
    static String readLine(java.io.InputStream in, int max) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c == '\r') continue;
            if (sb.length() >= max) throw new java.io.IOException("line over " + max + " bytes");
            sb.append((char) c);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** True when [hello] is the daemon's hello with [token]; false for anything else or no token. */
    static boolean helloMatches(String hello, String token) {
        if (hello == null || token == null || token.isEmpty() || !hello.startsWith("H ")) return false;
        return java.security.MessageDigest.isEqual(
                hello.substring(2).trim().getBytes(StandardCharsets.US_ASCII),
                token.getBytes(StandardCharsets.US_ASCII));
    }

    /** This grab session's token from the daemon's HTTP API, or null. */
    private static String fetchToken() {
        try {
            java.net.HttpURLConnection c = com.overdrive.app.util.DaemonHttpClient.open(
                    "/api/keymap/bridge-token", "GET", 1000, 1000);
            try {
                if (c.getResponseCode() != 200) return null;
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                try (java.io.InputStream is = c.getInputStream()) {
                    byte[] buf = new byte[512];
                    for (int n; (n = is.read(buf)) > 0 && b.size() < 4096; ) b.write(buf, 0, n);
                }
                String t = new org.json.JSONObject(b.toString("UTF-8")).optString("token", "");
                return t.isEmpty() ? null : t;
            } finally {
                c.disconnect();
            }
        } catch (Throwable t) {
            Log.w(TAG, "bridge token fetch failed: " + t.getMessage());
            return null;
        }
    }

    /** Runs the key through the dispatcher on the main thread, as the a11y filter does. */
    private static boolean decide(String line) {
        String[] f = line.split(" ");
        if (f.length < 4) return false;
        final int code;
        final boolean down;
        final int repeat;
        try {
            code = Integer.parseInt(f[1]);
            down = "1".equals(f[2]);
            repeat = Integer.parseInt(f[3]);
        } catch (NumberFormatException e) {
            return false;
        }
        Handler h = main;
        if (h == null) main = h = new Handler(Looper.getMainLooper());
        if (!down) {
            // An UP never waits and is never given up: the dispatcher must see it, even late, or
            // its gesture state keeps the key held. Its answer doesn't matter: an UP whose DOWN
            // was forwarded is forwarded and one whose DOWN was consumed stays consumed (KeyFlow).
            // The forwarded copy then reaches the a11y filter after this task (both on the main
            // thread, posted in that order), so the filter knows the dispatcher already saw it.
            boolean forwarded = SEEN.downPassed(code);
            h.post(() -> {
                if (forwarded) SEEN.mark(code, false, repeat, android.os.SystemClock.uptimeMillis());
                KeyMapDispatcher.INSTANCE.onKey(code, false, repeat);
            });
            SEEN.downEnded(code);
            return false;
        }
        Boolean consumed = runWithin(h::post, () -> {
            boolean c = KeyMapDispatcher.INSTANCE.onKey(code, down, repeat);
            // A passed DOWN, or a repeat of a key whose DOWN passed, is forwarded: note that the
            // dispatcher (and its Service Mode exit watch) already saw it.
            if (repeat == 0 ? !c : SEEN.downPassed(code))
                SEEN.mark(code, true, repeat, android.os.SystemClock.uptimeMillis());
            return c;
        }, DECIDE_WAIT_MS, RUNNING_GRACE_MS);
        if (repeat == 0) SEEN.downDecided(code, consumed == null || !consumed);
        if (consumed == null) {
            // Main thread busy: pass, the stock behaviour. The queued decision never runs, so
            // the dispatcher can't mark the key as owned or fire its action late.
            Log.w(TAG, "decide key=" + code + " down=" + down + " timed out, passing");
            return false;
        }
        return consumed;
    }

    /**
     * Runs {@code work} on {@code executor} and waits up to {@code waitMs}. If it has not
     * started by then it is given up and never runs (null). If it already started, waits up to
     * {@code graceMs} more for its result, so a decision that ran is never reported as "pass".
     */
    static Boolean runWithin(Executor executor, Callable<Boolean> work, long waitMs, long graceMs) {
        final AtomicInteger state = new AtomicInteger(0);   // 0 queued, 1 running, 2 given up
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            if (!state.compareAndSet(0, 1)) return null;
            return work.call();
        });
        executor.execute(task);
        try {
            return task.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            if (state.compareAndSet(0, 2)) return null;
            try {
                return task.get(graceMs, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
