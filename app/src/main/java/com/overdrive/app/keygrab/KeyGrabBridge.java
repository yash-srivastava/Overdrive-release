package com.overdrive.app.keygrab;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;

import com.overdrive.app.services.KeyMapDispatcher;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * App-process end of exclusive key capture. {@link KeyGrabDaemon} grabs the wheel-key
 * device and asks here, per key, whether {@link KeyMapDispatcher} consumes it, so the
 * bindings, gesture logic and key capture behave exactly as with the accessibility filter.
 *
 * <p>Same loopback pattern as TelenavIpcServer (daemon connects to the app). One line per
 * request, one line back:
 * {@code H} -> {@code OK} (grab starting), {@code K <keycode> <down 0|1> <repeat 0|1>} ->
 * {@code C} consume / {@code P} pass, {@code B} -> {@code OK} (grab released).
 */
public final class KeyGrabBridge {

    private static final String TAG = "KeyGrabBridge";
    public static final int PORT = 19884;
    private static final String APP_PROCESS = "com.overdrive.app";
    /** Below the daemon's 150 ms so the daemon always gets an answer. */
    private static final long DECIDE_WAIT_MS = 120;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean started;
    private static volatile boolean active;

    private KeyGrabBridge() {}

    /** Idempotent; main app process only. */
    public static synchronized void start() {
        if (started || !APP_PROCESS.equals(Application.getProcessName())) return;
        started = true;
        Thread t = new Thread(KeyGrabBridge::serve, "keygrab-bridge");
        t.setDaemon(true);
        t.start();
    }

    /** True while the daemon holds the grab and routes keys through here. */
    public static boolean isActive() { return active; }

    /**
     * True for a key the accessibility filter must pass untouched: while the grab is on,
     * the real device is silent, so a key from a device with that name came from the
     * daemon's clone and was already decided here.
     */
    public static boolean isForwardedEvent(KeyEvent event) {
        if (!active) return false;
        InputDevice d = event.getDevice();
        return d != null && KeyGrabDaemon.DEVICE_NAME.equals(d.getName());
    }

    private static void serve() {
        while (true) {
            try (ServerSocket ss = new ServerSocket()) {
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4);
                while (true) {
                    try (Socket s = ss.accept()) {
                        handle(s);
                    } catch (Throwable t) {
                        Log.w(TAG, "connection ended: " + t.getMessage());
                    } finally {
                        if (active) Log.i(TAG, "grab inactive (connection closed)");
                        active = false;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "bind/accept failed, retrying: " + t.getMessage());
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private static void handle(Socket s) throws Exception {
        s.setTcpNoDelay(true);
        BufferedReader in = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
        OutputStream out = s.getOutputStream();
        String line;
        while ((line = in.readLine()) != null) {
            String reply;
            if (line.startsWith("K ")) {
                reply = decide(line) ? "C" : "P";
            } else if ("H".equals(line)) {
                active = true;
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
        FutureTask<Boolean> task = new FutureTask<>(
                () -> KeyMapDispatcher.INSTANCE.onKey(code, down, repeat));
        MAIN.post(task);
        try {
            return task.get(DECIDE_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            // Main thread busy or dispatcher error: pass, the stock behaviour.
            Log.w(TAG, "decide key=" + code + " down=" + down + " failed, passing: " + t);
            return false;
        }
    }
}
