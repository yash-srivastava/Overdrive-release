package com.overdrive.app.navmap.cluster;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.os.SystemClock;

import com.overdrive.app.BuildConfig;
import com.overdrive.app.daemon.CameraDaemon;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Daemon-side HUD sender with its own worker: neither side waits for the other. */
final class WindshieldHudWriter {
    interface Transport {
        /** False when the app did not take it. */
        boolean turn(ClusterGuidanceFrame frame);
        boolean clear();
    }

    static final int MAX_ATTEMPTS = 8;
    private final Transport transport;
    private final Executor worker;
    // Guarded by this.
    private ClusterGuidanceFrame pending;
    private boolean owed, clearWanted, posted;
    private int failures, shows;
    private String status = "idle";

    WindshieldHudWriter() {
        this(new BroadcastTransport(), Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "WindshieldHud");
            thread.setDaemon(true);
            return thread;
        }));
    }

    WindshieldHudWriter(Transport transport, Executor worker) {
        this.transport = transport;
        this.worker = worker;
    }

    /** Latest frame wins; a clear that has not run yet is dropped. */
    void show(ClusterGuidanceFrame frame) {
        synchronized (this) {
            pending = frame; shows++; clearWanted = false; failures = 0;
            status = "showing"; postLocked();
        }
    }
    /** Cheap: the daemon calls this with its own lock held. Never blocks or sends here. */
    void clear() {
        synchronized (this) {
            if (!owed && pending == null) return;
            pending = null;
            // Nothing ever reached the HUD, so there is nothing to stop.
            if (!owed) { status = "idle"; return; }
            clearWanted = true; status = "clearing"; postLocked();
        }
    }
    /** The watchdog: one retry per call, never a loop. */
    void retry() {
        synchronized (this) {
            if (!clearWanted || !owed || failures >= MAX_ATTEMPTS) return;
            postLocked();
        }
    }

    synchronized String status() { return status; }
    private void postLocked() {
        if (posted) return;
        posted = true;
        try { worker.execute(this::run); } catch (Throwable rejected) { posted = false; }
    }
    private void run() {
        while (true) {
            ClusterGuidanceFrame frame;
            boolean clear, taken;
            int at;
            synchronized (this) {
                if (pending != null) {
                    frame = pending; pending = null; clear = false; at = 0;
                    // It may reach the HUD, even if this send fails or is never answered.
                    owed = true; status = "showing";
                } else if (clearWanted) {
                    frame = null; clear = true; at = shows; clearWanted = false; status = "clearing";
                } else {
                    posted = false;
                    return;
                }
            }
            try { taken = clear ? transport.clear() : transport.turn(frame); }
            catch (Throwable failed) { taken = false; }
            synchronized (this) {
                if (!clear) { if (!taken) status = "not_taken"; continue; }
                if (shows != at) {
                    // A turn arrived during the send: the HUD is stopping anyway, and that turn
                    // goes out now instead of being cleared later.
                    failures = 0; status = "showing"; continue;
                }
                if (taken) { owed = false; failures = 0; status = "idle"; continue; }
                // Stays wanted, but only retry() queues it again.
                clearWanted = true; failures++; status = "clear_failed"; posted = false;
                return;
            }
        }
    }
    /** Broadcast transport; see {@link WindshieldHudReceiver}. */
    private static final class BroadcastTransport implements Transport {
        private static final long WAIT_MS = 1_500L;
        @Override public boolean turn(ClusterGuidanceFrame frame) {
            return send(intent().putExtra(WindshieldHudReceiver.EXTRA_ICON, frame.hudIcon())
                    .putExtra(WindshieldHudReceiver.EXTRA_METRES, frame.distanceMeters)
                    .putExtra(WindshieldHudReceiver.EXTRA_ROAD, frame.roadName));
        }
        @Override public boolean clear() {
            return send(intent().putExtra(WindshieldHudReceiver.EXTRA_CLEAR, true));
        }
        private static Intent intent() {
            return new Intent(WindshieldHudReceiver.ACTION)
                    .setComponent(new ComponentName(BuildConfig.APPLICATION_ID,
                            WindshieldHudReceiver.class.getName()))
                    // BYD's power service force-stops the app at ACC-off; stopped apps get no broadcasts.
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    .putExtra(WindshieldHudReceiver.EXTRA_DEADLINE, SystemClock.elapsedRealtime() + WAIT_MS);
        }
        private static boolean send(Intent intent) {
            Context context = CameraDaemon.getAppContext();
            if (context == null) return false;
            CountDownLatch done = new CountDownLatch(1);
            AtomicBoolean taken = new AtomicBoolean();
            intent.putExtra(WindshieldHudReceiver.EXTRA_REPLY, new ResultReceiver(null) {
                @Override protected void onReceiveResult(int code, Bundle data) {
                    taken.set(code == WindshieldHudReceiver.RESULT_TAKEN);
                    done.countDown();
                }
            });
            try { context.sendBroadcast(intent); } catch (Throwable unavailable) { return false; }
            try { done.await(WAIT_MS + 1_000L, TimeUnit.MILLISECONDS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return taken.get();
        }
    }
}
