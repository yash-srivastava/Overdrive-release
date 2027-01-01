package com.overdrive.app.navmap.cluster;

import java.util.Locale;

/**
 * Windshield HUD turn state for one app process. Plain Java: the framework calls are injected so
 * the timing can be exercised offline. All methods run on one thread.
 */
final class WindshieldHudSession {
    static final long CONNECT_WAIT_MS = 3_000L, START_GAP_MS = 220L;
    static final long RESEND_MS = 2_000L, IDLE_CLEAR_MS = 200_000L, CONNECT_RETRY_MS = 60_000L;
    static final long MAP_SETTLE_MS = 2_000L, REOPEN_PAUSE_MS = 1_000L, REOPEN_GAP_MS = 30_000L;

    interface Hud {
        void connect() throws Exception;
        void naviState(int state) throws Exception;
        void supplier(int supplier) throws Exception;
        void distance(String text) throws Exception;
        void road(String name) throws Exception;
        void turn(int icon, long metres) throws Exception;
        /** 0 when no map is on the cluster. */
        int mapFocus();
    }

    interface Scheduler {
        long now();
        void later(Runnable task, long delayMs);
        void cancel(Runnable task);
    }

    /** Whether the HUD may still be showing something, across app restarts. */
    interface Memory {
        boolean shown();
        void shown(boolean value);
    }

    private final Hud hud;
    private final Scheduler scheduler;
    private final Memory memory;
    private boolean connected, opening, open, hasTurn;
    private long connectedAt, failedAt = Long.MIN_VALUE / 2, metres;
    private long reopenedAt = Long.MIN_VALUE / 2;
    private int icon, mapFocus;
    private String road = "";
    private Runnable openTask, updateTask, resendTask, idleTask, stopTask, reopenTask;

    WindshieldHudSession(Hud hud, Scheduler scheduler, Memory memory) {
        this.hud = hud;
        this.scheduler = scheduler;
        this.memory = memory;
    }

    /** True when the turn was taken: showed, queued behind the connect wait, or about to show. */
    boolean show(int icon, int metres, String road) {
        this.icon = icon;
        this.metres = Math.max(0, metres);
        this.road = road == null ? "" : road;
        hasTurn = true;
        cancel(stopTask); stopTask = null;
        scheduleIdleClear();
        if (open) return update();
        if (!connected) {
            if (scheduler.now() - failedAt < CONNECT_RETRY_MS) return false;
            try {
                hud.connect();
            } catch (Exception failed) {
                cancel(idleTask); idleTask = null;
                hasTurn = false;
                failedAt = scheduler.now();
                return false;
            }
            connected = true;
            connectedAt = scheduler.now();
        }
        // One open at a time: inside the connect wait or the start gap, only the latest turn
        // changes, and the pending update takes it.
        if (!opening) {
            opening = true;
            openTask = () -> { openTask = null; start(); };
            scheduler.later(openTask, Math.max(0, connectedAt + CONNECT_WAIT_MS - scheduler.now()));
        }
        return true;
    }

    /** Stops the HUD, whether or not this process opened it. */
    boolean clear() {
        cancelAll();
        opening = open = hasTurn = false;
        if (!connected) {
            try {
                hud.connect();
            } catch (Exception failed) {
                failedAt = scheduler.now();
                return false;
            }
            connected = true;
            connectedAt = scheduler.now();
        }
        // The library needs the 3 s after getInstance before its first call.
        long wait = Math.max(0, connectedAt + CONNECT_WAIT_MS - scheduler.now());
        if (wait == 0) {
            sendStop();
            return true;
        }
        stopTask = () -> { stopTask = null; sendStop(); };
        scheduler.later(stopTask, wait);
        return true;
    }

    /** A restart may have left a turn on the HUD with no session to clear it. */
    void restore() {
        if (open || opening || !memory.shown()) return;
        clear();
    }

    private void start() {
        memory.shown(true);
        try {
            hud.naviState(2);
            hud.supplier(10);
        } catch (Exception failed) {
            // The HUD may still show an old turn, so the idle clear stays.
            reset();
            return;
        }
        // A map already up does not drop a HUD opened after it.
        mapFocus = hud.mapFocus();
        cancel(updateTask);
        updateTask = () -> { updateTask = null; opening = false; if (hasTurn) update(); };
        scheduler.later(updateTask, START_GAP_MS);
    }

    private boolean update() {
        if (!hasTurn) return true;
        try {
            hud.distance(distanceText((int) metres));
            hud.road(road);
            hud.turn(icon, metres);
        } catch (Exception failed) {
            reset();
            return false;
        }
        open = true;
        cancel(resendTask);
        resendTask = () -> { resendTask = null; if (open && hasTurn) update(); };
        scheduler.later(resendTask, RESEND_MS);
        watchMap();
        return true;
    }

    /** The car drops the HUD arrow when the cluster map comes up, so open the HUD again. */
    private void watchMap() {
        int focus = hud.mapFocus();
        if (focus != 0 && focus != mapFocus) {
            cancel(reopenTask);
            reopenTask = () -> { reopenTask = null; reopen(); };
            scheduler.later(reopenTask, Math.max(MAP_SETTLE_MS,
                    reopenedAt + REOPEN_GAP_MS - scheduler.now()));
        }
        mapFocus = focus;
    }

    /** Stop and start the HUD: the only way the car brings the arrow back. */
    private void reopen() {
        if (!open || !hasTurn) return;
        reopenedAt = scheduler.now();
        cancel(resendTask); resendTask = null;
        open = false;
        opening = true;
        sendStop();
        openTask = () -> { openTask = null; start(); };
        scheduler.later(openTask, REOPEN_PAUSE_MS);
    }

    private void scheduleIdleClear() {
        cancel(idleTask);
        idleTask = () -> { idleTask = null; doStop(); };
        scheduler.later(idleTask, IDLE_CLEAR_MS);
    }

    private void doStop() {
        cancelAll();
        opening = open = hasTurn = false;
        sendStop();
    }

    /** Both calls are attempted; their return values do not report rendering. */
    private void sendStop() {
        try { hud.naviState(4); } catch (Exception ignored) {}
        try { hud.supplier(0); } catch (Exception ignored) {}
        memory.shown(false);
    }

    /** After a call threw: a later show must open again, but the idle clear stays. */
    private void reset() {
        opening = open = false;
        cancel(resendTask); resendTask = null;
        cancel(updateTask); updateTask = null;
        cancel(reopenTask); reopenTask = null;
        if (hasTurn) scheduleIdleClear();
    }

    private void cancelAll() {
        cancel(openTask); openTask = null;
        cancel(updateTask); updateTask = null;
        cancel(resendTask); resendTask = null;
        cancel(idleTask); idleTask = null;
        cancel(stopTask); stopTask = null;
        cancel(reopenTask); reopenTask = null;
    }

    private void cancel(Runnable task) {
        if (task != null) scheduler.cancel(task);
    }

    static String distanceText(int metres) {
        return metres < 1000 ? metres + " m" : String.format(Locale.US, "%.1f km", metres / 1000f);
    }
}
