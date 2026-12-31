package com.overdrive.app.rails.panes;

import androidx.annotation.Nullable;

import java.util.function.LongConsumer;

/**
 * panecopy: notices a screen that stopped for good while a pane's app drew straight into its layer. While one does, on a
 * firmware nothing is known of yet, the screen is asked something it can only answer while it draws, every
 * {@link #ASK_EVERY_MS}. {@link #STRIKES} questions in a row without an answer: it froze. A minute of answers while the app
 * draws: it is fine, and nothing is asked again.
 *
 * <p>Calls nothing of Android's, so it goes on while everything that talks to the screen hangs. One thread's, except the
 * answers.
 */
final class PaneFreeze {
    static final int NOTHING = 0;
    static final int FINE = 1;
    static final int FROZE = 2;

    static final long ASK_EVERY_MS = 3_000L;
    /** No answer by then counts against the screen; a head unit that is only busy answers the next one. */
    static final long ANSWER_MS = 4_000L;
    static final int STRIKES = 2;
    /** Frames of one layer that say its app really draws: about as many as Android remembers of a layer (127). */
    static final long FRAMES = 120L;
    /** Answers in a row that are enough then: a minute of drawing. */
    static final int ENOUGH = 20;

    interface Screen {
        /** Asks on another thread: {@code answered} gets the frames the pane's layer had so far, or -1 (not told). */
        void ask(LongConsumer answered);
    }

    private final Screen screen;
    private boolean open;
    private long nextAt;
    private long askedAt;
    private int strikes;
    private int answers;
    /** Counts the questions: an answer to an earlier one is no answer to this one. */
    private int question;
    private boolean waiting;
    private volatile long[] answer = {0L, 0L};

    /** {@code open}: nothing is known yet of how this firmware takes it. */
    PaneFreeze(boolean open, Screen screen) {
        this.open = open;
        this.screen = screen;
    }

    boolean open() {
        return open;
    }

    /**
     * About once a second, {@code now} in uptime ms. {@code drawing}: an app in a pane draws straight.
     * {@link #FINE} or {@link #FROZE} once, when it is known; else {@link #NOTHING}.
     */
    int look(long now, boolean drawing) {
        if (!open) return NOTHING;
        if (!drawing) {
            waiting = false;
            strikes = 0;
            answers = 0;
            nextAt = now + ASK_EVERY_MS;
            return NOTHING;
        }
        if (waiting) {
            long[] a = answer;
            if (a[0] == question) {
                waiting = false;
                strikes = 0;
                nextAt = now + ASK_EVERY_MS;
                answers = a[1] < FRAMES ? 0 : answers + 1;
                return answers >= ENOUGH ? known(FINE) : NOTHING;
            }
            if (now - askedAt < ANSWER_MS) return NOTHING;
            answers = 0;
            if (++strikes >= STRIKES) return known(FROZE);
            ask(now);
            return NOTHING;
        }
        if (now >= nextAt) ask(now);
        return NOTHING;
    }

    private int known(int verdict) {
        open = false;
        return verdict;
    }

    private void ask(long now) {
        int q = ++question;
        waiting = true;
        askedAt = now;
        screen.ask(frames -> answer = new long[] {q, frames});
    }

    static String name(@Nullable Integer verdict) {
        return verdict == null || verdict == NOTHING ? "unknown" : verdict == FINE ? "fine" : "froze";
    }
}
