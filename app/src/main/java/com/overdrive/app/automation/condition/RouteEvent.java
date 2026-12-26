package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.logging.DaemonLogger;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * {@code routeGuidance}: whether a route is being navigated, as the app process tells it (navmap.RouteSignal; the daemon
 * sees neither the OverDrive map's trip nor other apps' notifications).
 *
 * <p>"started" is an observed edge, so it fires even as the first word after a daemon start. "running", said once a
 * minute, only stores: a restarted daemon knows the route again without firing. After {@link #SILENT_MS} without a word
 * the app is gone and its route with it.
 */
public final class RouteEvent {
    private static final DaemonLogger logger = DaemonLogger.getInstance("Automations");
    private static final long SILENT_MS = 3 * 60_000L;
    /** {@link #SILENT_MS}; shorter in tests. */
    static volatile long silentMs = SILENT_MS;

    private static final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "AutomationRoute");
        thread.setDaemon(true);
        return thread;
    });

    static {
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(5L, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
    }

    private static ScheduledFuture<?> silence;
    private static boolean started;

    private RouteEvent() {}

    /** Daemon start: no route until the app says so, stored silently. */
    public static synchronized void start() {
        if (started) return;
        started = true;
        if (Automations.getStateValue(BydEvent.ROUTE_GUIDANCE) == null) {
            Automations.runSilentSeed(() -> Automations.update(BydEvent.ROUTE_GUIDANCE, "off", true));
        }
    }

    /** The app's word; false when it is none of the three (Automations.publishExternalEvent). */
    public static boolean relayed(String word) {
        if ("started".equals(word)) {
            awaitNextWord(true);
            logger.info("Route guidance: a route started");
            Automations.updateObservedEdge(BydEvent.ROUTE_GUIDANCE, "on");
        } else if ("running".equals(word)) {
            awaitNextWord(true);
            Automations.runSilentSeed(() -> Automations.update(BydEvent.ROUTE_GUIDANCE, "on", true));
        } else if ("ended".equals(word)) {
            awaitNextWord(false);
            logger.info("Route guidance: no route");
            Automations.update(BydEvent.ROUTE_GUIDANCE, "off", true);
        } else {
            return false;
        }
        return true;
    }

    private static synchronized void awaitNextWord(boolean running) {
        if (silence != null) silence.cancel(false);
        silence = running ? timer.schedule(() -> {
            logger.info("Route guidance: the app went quiet, so the route counts as ended");
            Automations.update(BydEvent.ROUTE_GUIDANCE, "off", true);
        }, silentMs, TimeUnit.MILLISECONDS) : null;
    }
}
