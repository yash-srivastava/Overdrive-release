package com.overdrive.app.remoteaccess;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.OtaReportListeners;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Daemon-owned CAN 384 receiver for BYD100F. Its BYD service only delivers OTA
 * frames to callers holding the signature BYDAUTO_OTA_GET permission: the app UID is refused and
 * the shell daemon is not. It runs only while the app's fob worker keeps renewing its lease.
 */
public final class KeyFobDaemonReceiver {
    static final long LEASE_MS = 8_000L;
    /** Wait after a failed start or a callback error, so a failing receiver is not restarted on every renewal. */
    static final long RETRY_MS = 10_000L;
    static final int HISTORY = 8;
    private static final int VEHICLE_DATA = 1048, TABLE_FEATURE = 0xaa000020;
    private static final byte[] ADD = {0, 0, 1, (byte) 0x80, 0, 0, 1, 1};
    private static final byte[] REMOVE = {0, 0, 1, (byte) 0x80, 0, 0, 1, 2};
    private static final String MARKER = "keyfob_daemon_can384_table_pending";

    /** Frames of one receiver generation. SDK callbacks hold the listener-map lock and only take this one. */
    static final class Frames {
        final long generation;
        private final ArrayDeque<long[]> recent = new ArrayDeque<>();
        private long sequence;
        private boolean failed;

        Frames(long generation) { this.generation = generation; }

        synchronized void record(int mask, long observedAtMs) {
            recent.addLast(new long[]{++sequence, mask, observedAtMs});
            while (recent.size() > HISTORY) recent.removeFirst();
        }

        synchronized void fail() { failed = true; }
        synchronized boolean failed() { return failed; }

        /** Latest sequence plus the retained frames newer than afterSequence. */
        synchronized JSONObject since(long afterSequence) throws Exception {
            JSONArray events = new JSONArray();
            for (long[] frame : recent) {
                if (frame[0] <= afterSequence) continue;
                events.put(new JSONObject().put("sequence", frame[0]).put("rawMask", frame[1])
                        .put("observedAtElapsedMs", frame[2]));
            }
            return new JSONObject().put("generation", generation).put("latestSequence", sequence)
                    .put("oldestSequence", recent.isEmpty() ? sequence + 1 : recent.peekFirst()[0])
                    .put("events", events);
        }
    }

    private static long generation;
    private static long leaseUntilMs = -1L;
    private static long retryAtMs = -1L;
    private static boolean registered, tableRegistered;
    private static String reason = "idle";
    private static Frames frames = new Frames(0);
    private static Object manager, otaDevice, listener;
    private static Method unregister;
    private static ScheduledExecutorService lease;

    private KeyFobDaemonReceiver() {}

    /** Starts or renews the receiver (wanted) or stops it, then reports frames after afterSequence. */
    public static synchronized JSONObject renew(Context context, boolean wanted, long knownGeneration,
                                                long afterSequence) throws Exception {
        if (!wanted) {
            stopLocked("idle");
        } else {
            long now = SystemClock.elapsedRealtime();
            if (registered && frames.failed()) {
                stopLocked("native_callback_error");
                retryAtMs = now + RETRY_MS;
            }
            // A new generation tells the app its previous baseline is gone.
            if (!registered && now >= retryAtMs) startLocked(context);
            if (registered) leaseUntilMs = SystemClock.elapsedRealtime() + LEASE_MS;
        }
        boolean active = registered && tableRegistered && !frames.failed();
        JSONObject state = frames.since(knownGeneration == frames.generation ? afterSequence : Long.MAX_VALUE);
        return state.put("active", active).put("registered", registered)
                .put("tableRegistered", tableRegistered)
                .put("reason", active ? "listening" : frames.failed() ? "native_callback_error" : reason);
    }

    private static void startLocked(Context context) {
        stopLocked("idle");
        generation++;
        final Frames current = new Frames(generation);
        frames = current;
        // #1860: the D50F frame layout is unknown, so only exact known lengths decode and the first
        // callback buffers are logged raw. BYD100F keeps its own decoder.
        final KeyFobD50fExperiment.FrameLog d50fFrames = KeyFobD50fExperiment.isD50f()
                ? new KeyFobD50fExperiment.FrameLog(generation) : null;
        try {
            if (context == null) throw new IllegalStateException("receiver_unavailable");
            manager = context.getSystemService("auto");
            otaDevice = BydDeviceHelper.getDevice("android.hardware.bydauto.ota.BYDAutoOtaDevice", context);
            if (manager == null || otaDevice == null) throw new IllegalStateException("receiver_unavailable");
            Class<?> type = Class.forName("android.hardware.IBYDAutoListener", false,
                    otaDevice.getClass().getClassLoader());
            unregister = otaDevice.getClass().getMethod("unregisterListener", type);
            listener = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("equals".equals(name)) return args != null && proxy == args[0];
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        if ("toString".equals(name)) return "OverDriveKeyFobDaemonReceiver";
                        if ("onError".equals(name)) current.fail();
                        if ("onDataEventChanged".equals(name) && args != null && args.length == 2
                                && Integer.valueOf(OtaReportListeners.DYNAMIC_REPORT).equals(args[0])
                                && args[1] != null) {
                            try {
                                Object frame = args[1].getClass().getField("bufferDataValue").get(args[1]);
                                byte[] bytes = frame instanceof byte[] ? (byte[]) frame : null;
                                int mask = d50fFrames != null ? KeyFobCanDecoder.decodeExactLayout(bytes)
                                        : KeyFobCanDecoder.decodeTimeCountedMask(bytes);
                                if (d50fFrames != null) {
                                    String line = d50fFrames.line(bytes, mask);
                                    if (line != null) com.overdrive.app.daemon.CameraDaemon.log(line);
                                    String owner = OwnerUnlockSignal.observe(bytes);
                                    if (owner != null) com.overdrive.app.daemon.CameraDaemon.log(
                                            KeyFobD50fExperiment.LOG_PREFIX + "owner unlock " + owner);
                                }
                                if (mask != -2) current.record(mask, SystemClock.elapsedRealtime());
                            } catch (ReflectiveOperationException | RuntimeException invalid) {
                                current.fail();
                            }
                        }
                        return null;
                    });
            if (!OtaReportListeners.register(otaDevice, type, listener))
                throw new IllegalStateException("registration_failed");
            registered = true;
            File marker = ScratchRoot.file(MARKER);
            if (!marker.exists() && !marker.createNewFile()) throw new IllegalStateException("table_unavailable");
            Object result = manager.getClass().getMethod("setBuffer", int.class, int.class, byte[].class)
                    .invoke(manager, VEHICLE_DATA, TABLE_FEATURE, (Object) ADD);
            if (!Integer.valueOf(0).equals(result)) throw new IllegalStateException("table_unavailable");
            tableRegistered = true;
            reason = "listening";
            lease = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "OverDrive-KeyFob-DaemonLease");
                thread.setDaemon(true);
                return thread;
            });
            lease.scheduleWithFixedDelay(KeyFobDaemonReceiver::expire, LEASE_MS / 2, LEASE_MS / 2,
                    TimeUnit.MILLISECONDS);
        } catch (Throwable unavailable) {
            String failure = unavailable.getMessage();
            stopLocked("registration_failed".equals(failure) || "table_unavailable".equals(failure)
                    ? failure : "receiver_unavailable");
            retryAtMs = SystemClock.elapsedRealtime() + RETRY_MS;
        }
    }

    private static synchronized void expire() {
        if (registered && SystemClock.elapsedRealtime() > leaseUntilMs) stopLocked("idle");
    }

    private static void stopLocked(String nextReason) {
        if (lease != null) {
            lease.shutdown();
            lease = null;
        }
        File marker = ScratchRoot.file(MARKER);
        if ((tableRegistered || marker.exists()) && manager != null) {
            try {
                Object result = manager.getClass().getMethod("setBuffer", int.class, int.class, byte[].class)
                        .invoke(manager, VEHICLE_DATA, TABLE_FEATURE, (Object) REMOVE);
                if (!Integer.valueOf(0).equals(result)) {
                    if (tableRegistered) nextReason = "cleanup_failed";
                } else {
                    tableRegistered = false;
                    if (!marker.delete()) nextReason = "cleanup_failed";
                }
            } catch (Throwable unavailable) {
                nextReason = "cleanup_failed";
            }
        }
        // A failed removal stays recorded, so the next start or stop tries it again.
        if (listener != null && otaDevice != null && unregister != null) {
            try {
                unregister.invoke(otaDevice, listener);
            } catch (Throwable unavailable) {
                nextReason = "cleanup_failed";
            }
        }
        listener = null;
        registered = false;
        leaseUntilMs = -1L;
        reason = nextReason;
    }
}
