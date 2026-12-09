package com.overdrive.app.keygrab;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;

import com.overdrive.app.server.PeerUid;
import com.overdrive.app.services.KeyMapDispatcher;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
 * <p>Same loopback pattern as TelenavIpcServer (daemon connects to the app). One line per
 * request, one line back:
 * {@code H} -> {@code OK} (grab starting), {@code K <keycode> <down 0|1> <repeat 0|1>} ->
 * {@code C} consume / {@code P} pass, {@code B} -> {@code OK} (grab released).
 *
 * <p>It listens only while keymap and exclusive capture are both on ({@link #setListening},
 * driven by the dispatcher's config snapshot), and only the daemon's UID (shell) may talk to
 * it: any other connection is closed before a line is read.
 */
public final class KeyGrabBridge {

    private static final String TAG = "KeyGrabBridge";
    public static final int PORT = 19884;
    private static final String APP_PROCESS = "com.overdrive.app";
    /** The daemon runs as the shell user. */
    private static final int SHELL_UID = 2000;
    /** Time for the first line (H) of a new connection, so a silent client can't hold the server. */
    private static final int HELLO_TIMEOUT_MS = 2000;
    /**
     * How long a key waits for the main thread before it is given up (and then never runs).
     * Below the daemon's 150 ms, with room for a decision already running to finish.
     */
    private static final long DECIDE_WAIT_MS = 100, RUNNING_GRACE_MS = 40;

    /** Created on first use, so the class loads without a looper (unit tests). */
    private static volatile Handler main;
    private static final Object LOCK = new Object();
    private static ServerSocket server;
    private static volatile boolean listening;
    private static volatile boolean active;

    private KeyGrabBridge() {}

    /** Main app process: loads the keymap snapshot once, which opens the bridge if capture is on. */
    public static void start() {
        if (!APP_PROCESS.equals(Application.getProcessName())) return;
        KeyMapDispatcher.INSTANCE.warmUp();
    }

    /** Opens or closes the listening socket. Called with every dispatcher config refresh. */
    public static void setListening(boolean on) {
        if (!APP_PROCESS.equals(Application.getProcessName())) return;
        synchronized (LOCK) {
            if (on == listening) return;
            listening = on;
            if (on) {
                Thread t = new Thread(KeyGrabBridge::serve, "keygrab-bridge");
                t.setDaemon(true);
                t.start();
            } else {
                try { if (server != null) server.close(); } catch (Throwable ignored) { }
                server = null;
            }
        }
        Log.i(TAG, on ? "listening (exclusive capture on)" : "closed (exclusive capture off)");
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

    private static void serve() {
        while (listening) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4);
                synchronized (LOCK) {
                    if (!listening) return;
                    server = ss;
                }
                while (listening) {
                    try (Socket s = ss.accept()) {
                        int uid = PeerUid.of(s);
                        if (uid != SHELL_UID) {
                            Log.w(TAG, "refused connection from uid " + uid);
                            continue;
                        }
                        handle(s);
                    } catch (Throwable t) {
                        if (listening) Log.w(TAG, "connection ended: " + t.getMessage());
                    } finally {
                        if (active) Log.i(TAG, "grab inactive (connection closed)");
                        active = false;
                    }
                }
            } catch (Throwable t) {
                if (!listening) return;
                Log.w(TAG, "bind/accept failed, retrying: " + t.getMessage());
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
            } finally {
                try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void handle(Socket s) throws Exception {
        s.setTcpNoDelay(true);
        s.setSoTimeout(HELLO_TIMEOUT_MS);
        BufferedReader in = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
        OutputStream out = s.getOutputStream();
        String line;
        while ((line = in.readLine()) != null) {
            String reply;
            if (line.startsWith("K ") && active) {
                reply = decide(line) ? "C" : "P";
            } else if ("H".equals(line)) {
                active = true;
                s.setSoTimeout(0);   // the daemon keeps the connection open between keys
                KeyMapDispatcher.INSTANCE.warmUp();
                Log.i(TAG, "grab active");
                reply = "OK";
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
        Boolean consumed = runWithin(h::post,
                () -> KeyMapDispatcher.INSTANCE.onKey(code, down, repeat), DECIDE_WAIT_MS, RUNNING_GRACE_MS);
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
