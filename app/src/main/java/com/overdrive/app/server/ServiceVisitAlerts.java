package com.overdrive.app.server;

import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.notifications.NotificationBus;
import com.overdrive.app.notifications.NotificationEvent;

import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The phone alerts of a hidden Service Mode visit: NotificationBus category
 * {@link com.overdrive.app.config.ServiceVisit#ALERT_CATEGORY}, so Web Push, Telegram and the notification log.
 * Camera daemon.
 *
 * <p>Every call only hands the alert to one ordered background thread, so the caller never waits for its delivery
 * and a slow or stuck delivery never holds up a visit (ServiceModeManager calls in while it holds its lock).</p>
 *
 * <ul>
 *   <li>ServiceModeManager tells a visit's start, and its end once everything is restored: {@link #expired()} when
 *       its end date ended it, otherwise {@link #ended(String)} with why. Only for a visit that keeps its alerts.</li>
 *   <li>{@link #restoreFailed(String)} for every hidden visit, even one that keeps no alerts: a failed restore is a
 *       safety signal. Told again only when the error changes.</li>
 *   <li>The car itself, only during a hidden visit that keeps its alerts: switched on, once per ACC-on edge
 *       ({@link #accChanged}, from AccMonitor); driven faster than {@link #DRIVING_KMH}, once per ACC cycle
 *       ({@link #speed}, the telemetry the trip log reads). Both carry the last known location when there is one.
 *       Nothing is told for the car until {@link #install()} runs, which only the camera daemon does.</li>
 * </ul>
 */
public final class ServiceVisitAlerts {
    private ServiceVisitAlerts() {}

    /** What each alert is, as its {@code data.event}. */
    static final String STARTED = "started";
    static final String ENDED = "ended";
    static final String EXPIRED = "expired";
    static final String RESTORE_FAILED = "restore_failed";
    static final String CAR_ON = "car_on";
    static final String DRIVING = "driving";
    /** Faster than this, in km/h, the car is being driven. */
    static final int DRIVING_KMH = 5;
    private static final String PAGE = "/service-mode";
    private static final int MAX_ERROR_CHARS = 500;

    /** Where the alerts go. Runs on the alert thread, one alert at a time, in the order they were told. */
    interface Sink {
        void started(long endsAtEpochMs);

        void ended(String reason);

        void expired();

        void restoreFailed(String error);

        /** The car was switched on; [locationUrl] is a map link to its last known place, or null. */
        default void carOn(String locationUrl) {}

        /** The car is being driven at [speedKmh]; [locationUrl] as for {@link #carOn}. */
        default void driving(int speedKmh, String locationUrl) {}
    }

    private static final Sink NONE = new Sink() {
        @Override public void started(long endsAtEpochMs) {}
        @Override public void ended(String reason) {}
        @Override public void expired() {}
        @Override public void restoreFailed(String error) {}
    };

    private static volatile Sink sink = new BusSink(event -> NotificationBus.get().publish(event));
    private static volatile ExecutorService worker = newWorker();
    private static volatile Supplier<String> location = ServiceVisitAlerts::lastKnownLocation;

    // The car's ACC cycle, as AccMonitor reports it. Guarded by CAR.
    private static final Object CAR = new Object();
    private static boolean installed;
    /** The last ACC report, null before the first. */
    private static Boolean accOn;
    /** An ACC-on edge reported before install(): told then, if the car is still on. */
    private static boolean carOnBeforeInstall;
    /** The driving alert was told in this ACC cycle. */
    private static boolean drivenThisCycle;

    /** The visit started and runs until [endsAtEpochMs]. */
    public static void started(long endsAtEpochMs) {
        post(target -> target.started(endsAtEpochMs));
    }

    /** The visit was ended and everything is back: [reason] is manual, phone, telegram or combo. */
    public static void ended(String reason) {
        post(target -> target.ended(reason));
    }

    /** The visit's end date passed and everything is back. */
    public static void expired() {
        post(Sink::expired);
    }

    /** Ending the visit is stuck on [error]; it keeps retrying. Told again only when the error changes. */
    public static void restoreFailed(String error) {
        post(target -> target.restoreFailed(error));
    }

    /**
     * Camera daemon, once its Service Mode gates are installed: the car's edges are told from now on, and an ACC-on
     * edge reported before (the head unit woke with the car) is told now when the car is still on.
     */
    public static void install() {
        boolean tellCarOn;
        synchronized (CAR) {
            installed = true;
            tellCarOn = carOnBeforeInstall && Boolean.TRUE.equals(accOn);
            carOnBeforeInstall = false;
        }
        if (tellCarOn) carOnIfWanted();
    }

    /** AccMonitor's ACC edges (de-duplicated there; a repeat is ignored here too). Any thread; returns at once. */
    public static void accChanged(boolean on) {
        boolean edge;
        boolean live;
        synchronized (CAR) {
            edge = on && !Boolean.TRUE.equals(accOn);
            accOn = on;
            if (edge || !on) drivenThisCycle = false;
            live = installed;
            if (!live) carOnBeforeInstall = on;
        }
        if (edge && live) carOnIfWanted();
    }

    /**
     * The car's speed in km/h (-1 when unknown) each time the telemetry the trip log reads is published. Any thread;
     * returns at once, and costs one compare when the car is slow or no hidden visit is on.
     */
    public static void speed(int kmh) {
        if (kmh <= DRIVING_KMH || !ServiceVisit.isHidden()) return;
        synchronized (CAR) {
            if (!installed || drivenThisCycle || Boolean.FALSE.equals(accOn)) return;
            if (!ServiceVisit.keeps(ServiceVisit.KEEP_ALERTS)) return;
            drivenThisCycle = true;
        }
        post(target -> target.driving(kmh, locationNow()));
    }

    private static void carOnIfWanted() {
        if (!ServiceVisit.isHidden() || !ServiceVisit.keeps(ServiceVisit.KEEP_ALERTS)) return;
        post(target -> target.carOn(locationNow()));
    }

    /** The last known place as a map link, or null. Read on the alert thread. */
    private static String locationNow() {
        try {
            return location.get();
        } catch (Throwable unknown) {
            return null;
        }
    }

    private static String lastKnownLocation() {
        com.overdrive.app.monitor.GpsMonitor.GpsFixSnapshot fix =
                com.overdrive.app.monitor.GpsMonitor.getInstance().getFixSnapshot();
        if (fix == null || !fix.hasLocation()) return null;
        return String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", fix.latitude, fix.longitude);
    }

    /** Queues [alert] for the alert thread and returns at once. */
    private static void post(Consumer<Sink> alert) {
        Sink target = sink;
        try {
            worker.execute(() -> {
                try {
                    alert.accept(target);
                } catch (Throwable ignored) {
                    // An alert must never break the visit or the alerts after it.
                }
            });
        } catch (Throwable rejected) {
            // Only a shut-down worker (tests) refuses: the alert is dropped, never run on the caller.
        }
    }

    private static ExecutorService newWorker() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ServiceVisitAlerts");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** The camera daemon's delivery: each alert as one NotificationBus event of the visit's category. */
    static final class BusSink implements Sink {
        private final Consumer<NotificationEvent> bus;

        BusSink(Consumer<NotificationEvent> bus) {
            this.bus = bus;
        }

        @Override public void started(long endsAtEpochMs) {
            publish(STARTED, NotificationEvent.Severity.WARN, "notifications.service_visit_started_title",
                    Messages.get("notifications.service_visit_started_body", localTime(endsAtEpochMs)),
                    new JSONObject(), null);
        }

        @Override public void ended(String reason) {
            String why = reason == null ? ServiceModeManager.END_MANUAL : reason;
            String key;
            switch (why) {
                case ServiceModeManager.END_PHONE:
                case ServiceModeManager.END_TELEGRAM:
                case ServiceModeManager.END_COMBO:
                    key = "notifications.service_visit_ended_" + why;
                    break;
                default:
                    key = "notifications.service_visit_ended_manual";
                    break;
            }
            JSONObject data = new JSONObject();
            put(data, "reason", why);
            publish(ENDED, NotificationEvent.Severity.WARN, "notifications.service_visit_ended_title",
                    Messages.get(key), data, null);
        }

        @Override public void expired() {
            publish(EXPIRED, NotificationEvent.Severity.WARN, "notifications.service_visit_expired_title",
                    Messages.get("notifications.service_visit_expired_body"), new JSONObject(), null);
        }

        @Override public void restoreFailed(String error) {
            String detail = error == null ? "" : error.trim();
            if (detail.length() > MAX_ERROR_CHARS) detail = detail.substring(0, MAX_ERROR_CHARS) + "…";
            publish(RESTORE_FAILED, NotificationEvent.Severity.CRITICAL,
                    "notifications.service_visit_restore_failed_title",
                    Messages.get("notifications.service_visit_restore_failed_body", detail), new JSONObject(), null);
        }

        @Override public void carOn(String locationUrl) {
            publish(CAR_ON, NotificationEvent.Severity.WARN, "notifications.service_visit_car_on_title",
                    Messages.get("notifications.service_visit_car_on_body"), new JSONObject(), locationUrl);
        }

        @Override public void driving(int speedKmh, String locationUrl) {
            JSONObject data = new JSONObject();
            put(data, "speedKmh", speedKmh);
            publish(DRIVING, NotificationEvent.Severity.WARN, "notifications.service_visit_driving_title",
                    Messages.get("notifications.service_visit_driving_body"), data, locationUrl);
        }

        private void publish(String event, NotificationEvent.Severity severity, String titleKey, String body,
                             JSONObject data, String locationUrl) {
            String text = body;
            put(data, "event", event);
            if (locationUrl != null && !locationUrl.isEmpty()) {
                put(data, "locationUrl", locationUrl);
                text = body + "\n" + Messages.get("notifications.service_visit_location", locationUrl);
            }
            bus.accept(new NotificationEvent(ServiceVisit.ALERT_CATEGORY, severity, Messages.get(titleKey), text,
                    "service-visit-" + event, PAGE, data));
        }

        private static void put(JSONObject data, String key, Object value) {
            try {
                data.put(key, value);
            } catch (JSONException impossible) {
                // A string key with a string or number never fails.
            }
        }

        /** [epochMs] in the head unit's own time zone, as the page shows the end date. */
        private static String localTime(long epochMs) {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            format.setTimeZone(TimeZone.getDefault());
            return format.format(new Date(epochMs));
        }
    }

    /** Tests: where the alerts go; null sends them nowhere. */
    static void sinkForTest(Sink test) {
        sink = test == null ? NONE : test;
    }

    /** Tests: [test] as the sink, then {@link #install()} as the camera daemon runs it. */
    static void installForTest(Sink test) {
        sinkForTest(test);
        install();
    }

    /** Tests: the last known place; null restores the GPS fix. */
    static void locationForTest(Supplier<String> test) {
        location = test == null ? ServiceVisitAlerts::lastKnownLocation : test;
    }

    /** Tests: waits until every alert told so far was delivered. */
    static void drainForTest() {
        CountDownLatch done = new CountDownLatch(1);
        worker.execute(done::countDown);
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Tests: a fresh alert thread, the alerts going nowhere, and no ACC cycle seen. */
    static void resetForTest() {
        worker.shutdownNow();
        worker = newWorker();
        sink = NONE;
        location = ServiceVisitAlerts::lastKnownLocation;
        synchronized (CAR) {
            installed = false;
            accOn = null;
            carOnBeforeInstall = false;
            drivenThisCycle = false;
        }
    }
}
