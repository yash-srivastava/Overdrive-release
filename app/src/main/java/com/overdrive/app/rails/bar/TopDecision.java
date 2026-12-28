package com.overdrive.app.rails.bar;

import androidx.annotation.NonNull;

import com.overdrive.rails.bar.BarContract;

/**
 * Whether the top band shows over the app in front, or why it steps aside ({@code BarContract.TOP_ASIDE_*}). Pure: the
 * band's controller ({@link BarTop}) gathers the inputs. A lower reason wins, so a pull-down over a fullscreen app (whose
 * fullscreen flag reads false while the shade shows) still counts as the pull-down.
 */
final class TopDecision {
    private TopDecision() {}

    /** What the decision looks at; plain fields. */
    static final class TopInputs {
        /** The toggle ("OverDrive top bar over apps") is on. */
        boolean enabled;
        /** A launcher is attached and drew the band's first frame. */
        boolean rendererReady;
        /** Display 0's screen is on. */
        boolean screenOn;
        /** BYD's camera view is up or the car is in R. */
        boolean nativeScreen;
        /** BYD's voice assistant (or another known BYD overlay) shows inside the strip. */
        boolean overlay;
        /** Our home is in front (it draws its own strip). */
        boolean homeFront;
        /** The app in front hides the status bar. */
        boolean fullscreen;
        /**
         * projbands: the app in front is one of BYD's receivers whose strips are known: its picture never grows into
         * the top strip, so its fullscreen flag puts nothing aside (the band would only leave the strip empty).
         */
        boolean knownBands;
        /** A heads-up shows where the band would cover it. */
        boolean headsUpCovered;
        /** {@code BarContract.TOP_*}: the self-check's result. */
        int support = BarContract.TOP_UNCHECKED;
        /** {@code TopDumps.PULL_*}: the pull-down window as last read. */
        int pull = TopDumps.PULL_CLOSED;
        /** A pull-down is opening, or closing after it was open (it reads visible but not focusable meanwhile). */
        boolean pullClosing;
    }

    /** {@code BarContract.TOP_ASIDE_*} for {@code in}. */
    static int aside(@NonNull TopInputs in) {
        if (!in.enabled || in.support != BarContract.TOP_OK || !in.rendererReady) return BarContract.TOP_ASIDE_OFF;
        if (!in.screenOn) return BarContract.TOP_ASIDE_SCREEN_OFF;
        if (in.nativeScreen) return BarContract.TOP_ASIDE_NATIVE;
        if (in.pull == TopDumps.PULL_OPEN || in.pullClosing
                || (in.pull == TopDumps.PULL_HEADS_UP && in.headsUpCovered)) {
            return BarContract.TOP_ASIDE_PULLDOWN;
        }
        if (in.overlay) return BarContract.TOP_ASIDE_OVERLAY;
        if (in.homeFront) return BarContract.TOP_ASIDE_HOME;
        if (in.fullscreen && !in.knownBands) return BarContract.TOP_ASIDE_FULLSCREEN;
        return BarContract.TOP_ASIDE_NONE;
    }

    /**
     * A pull-down that was open (or closing) still is until its window reads closed: Android 13's shade reads visible
     * but not focusable for 250-500 ms on its way closed, which is not a heads-up.
     */
    static boolean stillClosing(boolean wasOpenOrClosing, int pull) {
        return wasOpenOrClosing && pull != TopDumps.PULL_CLOSED;
    }
}
