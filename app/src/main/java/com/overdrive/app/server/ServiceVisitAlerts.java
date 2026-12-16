package com.overdrive.app.server;

/**
 * The phone alerts of a hidden Service Mode visit (NotificationBus category
 * {@link com.overdrive.app.config.ServiceVisit#ALERT_CATEGORY}). Camera daemon.
 *
 * <p>ServiceModeManager calls these only for a hidden visit that keeps its alerts, while it holds its lock, so each
 * must return at once. A visit's end is told once, after everything is restored: {@link #expired()} when its end
 * date ended it, otherwise {@link #ended(String)} with why it was ended. They go nowhere until delivery is wired
 * in.</p>
 */
public final class ServiceVisitAlerts {
    private ServiceVisitAlerts() {}

    /** Where the alerts go. */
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

    /** The visit started and runs until [endsAtEpochMs]. */
    public static void started(long endsAtEpochMs) {
        try {
            sink.started(endsAtEpochMs);
        } catch (Throwable ignored) {
            // An alert must never break the visit.
        }
    }

    /** The visit was ended and everything is back: [reason] is manual, phone, telegram or combo. */
    public static void ended(String reason) {
        try {
            sink.ended(reason);
        } catch (Throwable ignored) {
            // An alert must never break the visit.
        }
    }

    /** The visit's end date passed and everything is back. */
    public static void expired() {
        try {
            sink.expired();
        } catch (Throwable ignored) {
            // An alert must never break the visit.
        }
    }

    /** Ending the visit is stuck on [error]; it keeps retrying. Told again only when the error changes. */
    public static void restoreFailed(String error) {
        try {
            sink.restoreFailed(error);
        } catch (Throwable ignored) {
            // An alert must never break the visit.
        }
    }

    /** Tests: where the alerts go; null sends them nowhere again. */
    static void sinkForTest(Sink test) {
        sink = test == null ? NONE : test;
    }
}
