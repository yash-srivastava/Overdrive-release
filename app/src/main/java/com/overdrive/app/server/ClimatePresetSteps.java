package com.overdrive.app.server;

/**
 * Runs a climate preset's settings one at a time and checks that each took. The head unit accepts writes that come within
 * milliseconds of each other but can drop all but the last (seen on a Seal: the driver seat and the temperature stayed as
 * they were while every write answered success), so the answer to a write says nothing about the car.
 */
final class ClimatePresetSteps {
    /** How long a write gets before the car is asked, how often it is asked and for how long, and how often it is sent. */
    static final long SETTLE_MS = 500, POLL_MS = 250, CONFIRM_MS = 2_000;
    static final int SENDS = 3;
    /** All settings together: a button is waiting for the answer. */
    static final long BUDGET_MS = 20_000;

    interface Step {
        /** Writes the setting; false when the car refused it. */
        boolean send();

        /** Whether the car has the setting now; null when it can't tell. */
        Boolean holds();
    }

    interface Clock {
        long now();

        void sleep(long ms) throws InterruptedException;
    }

    private final Clock clock;
    private final long deadline;

    ClimatePresetSteps(Clock clock) {
        this.clock = clock;
        deadline = clock.now() + BUDGET_MS;
    }

    /** Sends the setting until the car has it. True too when the car can't tell. */
    boolean run(Step step) throws InterruptedException {
        return settle(step, false);
    }

    /** As {@link #run}, for a setting that was written already. */
    boolean confirm(Step step) throws InterruptedException {
        return settle(step, true);
    }

    private boolean settle(Step step, boolean sent) throws InterruptedException {
        for (int i = 0; i < SENDS; i++) {
            if ((i > 0 || !sent) && !step.send()) return false;
            clock.sleep(SETTLE_MS);
            Boolean holds = step.holds();
            for (long until = clock.now() + CONFIRM_MS; Boolean.FALSE.equals(holds) && clock.now() < until; holds = step.holds()) {
                clock.sleep(POLL_MS);
            }
            if (!Boolean.FALSE.equals(holds)) return true;
            if (clock.now() >= deadline) return false;
        }
        return false;
    }
}
