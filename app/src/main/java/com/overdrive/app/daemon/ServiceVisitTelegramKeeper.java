package com.overdrive.app.daemon;

/**
 * The owner's Telegram bot during a hidden Service Mode visit, for AccSentryDaemon.
 *
 * <p>Parked-only mode stops the bot when the car comes on. While a hidden visit is on and the car is on, the bot is
 * wanted running instead: the owner's /service and the visit's alerts ride it. That holds however the car came to be
 * on with the bot down: stopped at ACC on before the visit started, or AccSentryDaemon (or the head unit) starting
 * with the car already on. The bot is asked for through the Telegram reconciler's own start path, so the owner's
 * Telegram must be set up to run, and a user stop and the parked-shutdown marker are honoured there. Once the visit
 * is over, the car-on stop is asked for again, and the configured mode applies as before.</p>
 *
 * <p>With no hidden visit nothing here asks for anything. Pure: AccSentryDaemon supplies the {@link Host}.</p>
 */
final class ServiceVisitTelegramKeeper {

    /** AccSentryDaemon, as the keeper uses it. */
    interface Host {
        /** The latest ACC transition left the car on (not in sentry). */
        boolean carOn();

        /** That transition's generation. */
        long generation();

        /** A hidden Service Mode visit is on, from the shared config. */
        boolean hiddenVisit();

        /** The owner's Telegram is set up to run (auto-start, or the daemon switched on); null when unreadable. */
        Boolean telegramEnabled();

        /** Asks the Telegram reconciler for the bot [running] at [generation]: its start or its stop path. */
        void request(long generation, boolean running);

        void log(String message);
    }

    private final Host host;
    // The bot was asked to run for the visit. Guarded by this.
    private boolean keeping;

    ServiceVisitTelegramKeeper(Host host) {
        this.host = host;
    }

    /**
     * The car-on stop in parked-only mode: true when a hidden visit wants the bot, so the stop must not run. The bot
     * is then asked to run, also when it is already down.
     */
    boolean keepInsteadOfStop(long generation) {
        if (!wanted()) return false;
        synchronized (this) {
            keeping = true;
        }
        host.log("Telegram kept running: a hidden Service Mode visit is on");
        host.request(generation, true);
        return true;
    }

    /**
     * The status check: while the car is on, the bot is asked to run for a hidden visit, and the car-on stop is asked
     * for again once the visit is over. Parked, the park's own start owns the bot.
     */
    void tick() {
        if (!host.carOn()) return;
        boolean wanted = wanted();
        long generation = host.generation();
        boolean stopAgain;
        synchronized (this) {
            stopAgain = !wanted && keeping;
            keeping = wanted;
        }
        if (wanted) {
            host.request(generation, true);
        } else if (stopAgain) {
            host.log("Hidden Service Mode visit over: Telegram back to its configured mode");
            host.request(generation, false);
        }
    }

    private boolean wanted() {
        return host.carOn() && host.hiddenVisit() && Boolean.TRUE.equals(host.telegramEnabled());
    }
}
