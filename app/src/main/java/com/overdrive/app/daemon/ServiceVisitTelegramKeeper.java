package com.overdrive.app.daemon;

import org.json.JSONObject;

/**
 * The owner's Telegram bot during a hidden Service Mode visit, for AccSentryDaemon.
 *
 * <p>Parked-only mode stops the bot when the car comes on. While a hidden visit is on and the car is on, the bot is
 * wanted running instead: the owner's /service and the visit's alerts ride it. That holds however the car came to be
 * on with the bot down: stopped at ACC on before the visit started, or AccSentryDaemon (or the head unit) starting
 * with the car already on. The bot is asked for through the Telegram reconciler's own start path, so the owner's
 * Telegram must be set up to run, and a user stop and the parked-shutdown marker are honoured there. The start is
 * asked for again at every status check, forced, so a start that path skipped (a parked-shutdown marker left from
 * before, say) is tried again rather than counted as done.</p>
 *
 * <p>The visit holds the bot from its start until Service Mode clears its saved section: also while it ends, so the
 * bot stays up while a failed restore keeps retrying. The section is read as saved, and a read that fails keeps the
 * last answer. Once the section is cleared, the car-on stop is asked for again, and the configured mode applies as
 * before.</p>
 *
 * <p>With no hidden visit nothing here asks for anything, and the status check reads nothing strictly: Telegram's
 * mode first (only parked-only mode stops the bot at car on), then whether the config as cached holds a hidden visit;
 * the strict read of the visit only once one is saved, or while the bot is being kept for one. Pure: AccSentryDaemon
 * supplies the {@link Host}.</p>
 */
final class ServiceVisitTelegramKeeper {

    /** The latest ACC transition, read once: whether it left the car on (not in sentry), and its generation. */
    static final class Transition {
        final boolean carOn;
        final long generation;

        Transition(boolean carOn, long generation) {
            this.carOn = carOn;
            this.generation = generation;
        }
    }

    /** AccSentryDaemon, as the keeper uses it. */
    interface Host {
        /** The latest ACC transition, as one snapshot. */
        Transition latest();

        /** Service Mode's saved section as it is now, null when there is none; throws when it can't be read. */
        JSONObject savedVisit() throws Exception;

        /** The owner's Telegram is set up to run (auto-start, or the daemon switched on); null when unreadable. */
        Boolean telegramEnabled();

        /**
         * Telegram stops the bot when the car comes on (parked-only: auto-start without the daemon switched on), from
         * the config as cached; null when unreadable. Asked at every status check.
         */
        Boolean parkedOnly();

        /** The config as cached (no lock, may lag the file) holds a hidden visit: whether a strict read is worth it. */
        boolean visitSaved();

        /**
         * Asks the Telegram reconciler for the bot [running] at [generation]: its start or its stop path. [force]d,
         * that path runs again even when the reconciler counts the same request as done.
         */
        void request(long generation, boolean running, boolean force);

        void log(String message);
    }

    private final Host host;
    // The bot was asked to run for the visit. Guarded by this.
    private boolean keeping;
    // The last readable answer: a hidden visit holds the bot. Guarded by this.
    private boolean visitHolds;

    ServiceVisitTelegramKeeper(Host host) {
        this.host = host;
    }

    /** A hidden visit holds the bot from its start until its section is cleared, also while it ends. */
    static boolean holdsBot(JSONObject section) {
        return section != null
                && section.optBoolean("enabled", false)
                && section.optBoolean("hidden", false);
    }

    /**
     * The car-on stop in parked-only mode: true when a hidden visit wants the bot, so the stop must not run. The bot
     * is then asked to run, also when it is already down.
     */
    boolean keepInsteadOfStop(long generation) {
        if (!wanted(host.latest())) return false;
        synchronized (this) {
            keeping = true;
        }
        host.log("Telegram kept running: a hidden Service Mode visit is on");
        host.request(generation, true, true);
        return true;
    }

    /**
     * The status check: while the car is on, the bot is asked to run for a hidden visit, and the car-on stop is asked
     * for again once the visit is over. Parked, the park's own start owns the bot.
     */
    void tick() {
        Transition car = host.latest();
        if (!car.carOn) return;
        // Only parked-only mode stops the bot at car on: in any other there is nothing to keep, and nothing more is
        // read. Unreadable: as it is.
        Boolean parkedOnly = host.parkedOnly();
        if (parkedOnly == null) return;
        boolean kept;
        synchronized (this) {
            kept = keeping;
        }
        // No strict read outside a visit: one must be saved (as cached), or the bot already kept for one.
        boolean wanted = parkedOnly && (kept || host.visitSaved()) && wanted(car);
        boolean stopAgain;
        synchronized (this) {
            // A mode that runs the bot at car on itself needs no stop.
            stopAgain = !wanted && keeping && parkedOnly;
            keeping = wanted;
        }
        if (wanted) {
            host.request(car.generation, true, true);
        } else if (stopAgain) {
            host.log("Hidden Service Mode visit over: Telegram back to its configured mode");
            host.request(car.generation, false, false);
        }
    }

    private boolean wanted(Transition car) {
        return car.carOn && visitHolds() && Boolean.TRUE.equals(host.telegramEnabled());
    }

    /** The saved section's answer, or the last one when it can't be read now. */
    private boolean visitHolds() {
        JSONObject section;
        try {
            section = host.savedVisit();
        } catch (Throwable unreadable) {
            synchronized (this) {
                return visitHolds;
            }
        }
        boolean holds = holdsBot(section);
        synchronized (this) {
            visitHolds = holds;
        }
        return holds;
    }
}
