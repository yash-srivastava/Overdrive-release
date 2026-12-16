package com.overdrive.app.server;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The phone alerts of a hidden Service Mode visit (NotificationBus category
 * {@link com.overdrive.app.config.ServiceVisit#ALERT_CATEGORY}). Camera daemon.
 *
 * <p>ServiceModeManager calls these only for a hidden visit that keeps its alerts, while it holds its lock. Each call
 * only hands the alert to one ordered background thread, so the caller never waits for its delivery and a slow or
 * stuck delivery never holds up a visit. A visit's end is told once, after everything is restored:
 * {@link #expired()} when its end date ended it, otherwise {@link #ended(String)} with why it was ended. They go
 * nowhere until delivery is wired in.</p>
 */
public final class ServiceVisitAlerts {
    private ServiceVisitAlerts() {}

    /** Where the alerts go. Runs on the alert thread, one alert at a time, in the order they were told. */
    interface Sink {
        void started(long endsAtEpochMs);

        void ended(String reason);

        void expired();

        void restoreFailed(String error);
    }

    private static final Sink NONE = new Sink() {
        @Override public void started(long endsAtEpochMs) {}
        @Override public void ended(String reason) {}
        @Override public void expired() {}
        @Override public void restoreFailed(String error) {}
    };

    private static volatile Sink sink = NONE;
    private static volatile ExecutorService worker = newWorker();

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

    /** Tests: where the alerts go; null sends them nowhere again. */
    static void sinkForTest(Sink test) {
        sink = test == null ? NONE : test;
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

    /** Tests: a fresh alert thread, and the alerts going nowhere. */
    static void resetForTest() {
        worker.shutdownNow();
        worker = newWorker();
        sink = NONE;
    }
}
