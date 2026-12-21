package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.BarContract;

import org.junit.Test;

/** When the top band shows, and why it steps aside: one reason at a time, then the ones that meet. */
public class TopDecisionTest {

    /** Everything that lets the band show. */
    private static TopDecision.TopInputs shown() {
        TopDecision.TopInputs in = new TopDecision.TopInputs();
        in.enabled = true;
        in.support = BarContract.TOP_OK;
        in.rendererReady = true;
        in.screenOn = true;
        in.pull = TopDumps.PULL_CLOSED;
        return in;
    }

    @Test
    public void everythingFine_isNone() {
        assertEquals(BarContract.TOP_ASIDE_NONE, TopDecision.aside(shown()));
    }

    @Test
    public void off_whenTheToggleIsOffUnsupportedOrNotDrawn() {
        TopDecision.TopInputs in = shown();
        in.enabled = false;
        assertEquals(BarContract.TOP_ASIDE_OFF, TopDecision.aside(in));
        for (int support : new int[] {BarContract.TOP_OLD_CORE, BarContract.TOP_SDK, BarContract.TOP_NO_WINDOW,
                BarContract.TOP_NO_FRAME, BarContract.TOP_NOT_TRUSTED, BarContract.TOP_NO_PULLDOWN,
                BarContract.TOP_PULLDOWN_FAILED, BarContract.TOP_UNCHECKED}) {
            in = shown();
            in.support = support;
            assertEquals("support " + support, BarContract.TOP_ASIDE_OFF, TopDecision.aside(in));
        }
        in = shown();
        in.rendererReady = false;
        assertEquals(BarContract.TOP_ASIDE_OFF, TopDecision.aside(in));
    }

    @Test
    public void screenOff_alone() {
        TopDecision.TopInputs in = shown();
        in.screenOn = false;
        assertEquals(BarContract.TOP_ASIDE_SCREEN_OFF, TopDecision.aside(in));
    }

    @Test
    public void nativeScreen_alone() {
        TopDecision.TopInputs in = shown();
        in.nativeScreen = true;
        assertEquals(BarContract.TOP_ASIDE_NATIVE, TopDecision.aside(in));
    }

    @Test
    public void pullDown_openOrClosingOrACoveredHeadsUp() {
        TopDecision.TopInputs in = shown();
        in.pull = TopDumps.PULL_OPEN;
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, TopDecision.aside(in));
        in = shown();
        in.pullClosing = true;
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, TopDecision.aside(in));
        in = shown();
        in.pull = TopDumps.PULL_HEADS_UP;
        in.headsUpCovered = true;
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, TopDecision.aside(in));
    }

    @Test
    public void headsUpNotCovered_isNone() {
        TopDecision.TopInputs in = shown();
        in.pull = TopDumps.PULL_HEADS_UP;
        assertEquals(BarContract.TOP_ASIDE_NONE, TopDecision.aside(in));
    }

    @Test
    public void overlay_alone() {
        TopDecision.TopInputs in = shown();
        in.overlay = true;
        assertEquals(BarContract.TOP_ASIDE_OVERLAY, TopDecision.aside(in));
    }

    @Test
    public void home_alone() {
        TopDecision.TopInputs in = shown();
        in.homeFront = true;
        assertEquals(BarContract.TOP_ASIDE_HOME, TopDecision.aside(in));
    }

    @Test
    public void fullscreen_alone() {
        TopDecision.TopInputs in = shown();
        in.fullscreen = true;
        assertEquals(BarContract.TOP_ASIDE_FULLSCREEN, TopDecision.aside(in));
    }

    @Test
    public void fullscreenReceiverWhoseStripsAreKnown_staysShownForEverythingElse() {
        // projbands: BYD's receiver hiding the status bar leaves its top strip all the same: the band stays over it
        TopDecision.TopInputs in = shown();
        in.fullscreen = true;
        in.knownBands = true;
        assertEquals(BarContract.TOP_ASIDE_NONE, TopDecision.aside(in));
        // every other reason still puts it aside
        in.pull = TopDumps.PULL_OPEN;
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, TopDecision.aside(in));
        in = shown();
        in.knownBands = true;
        in.nativeScreen = true;
        assertEquals(BarContract.TOP_ASIDE_NATIVE, TopDecision.aside(in));
        in = shown();
        in.knownBands = true;
        in.overlay = true;
        assertEquals(BarContract.TOP_ASIDE_OVERLAY, TopDecision.aside(in));
        in = shown();
        in.knownBands = true;
        in.enabled = false;
        assertEquals(BarContract.TOP_ASIDE_OFF, TopDecision.aside(in));
    }

    @Test
    public void pullOpenOverFullscreen_isPulldown() {
        // The fullscreen check reads false while the shade shows; with both set the pull-down still wins.
        TopDecision.TopInputs in = shown();
        in.fullscreen = true;
        in.pull = TopDumps.PULL_OPEN;
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, TopDecision.aside(in));
    }

    @Test
    public void homeAndFullscreen_isHome() {
        TopDecision.TopInputs in = shown();
        in.homeFront = true;
        in.fullscreen = true;
        assertEquals(BarContract.TOP_ASIDE_HOME, TopDecision.aside(in));
    }

    @Test
    public void lowerNumberWins() {
        TopDecision.TopInputs in = shown();
        in.screenOn = false;
        in.nativeScreen = true;
        in.pull = TopDumps.PULL_OPEN;
        in.overlay = true;
        in.homeFront = true;
        in.fullscreen = true;
        assertEquals(BarContract.TOP_ASIDE_SCREEN_OFF, TopDecision.aside(in));
        in.enabled = false;
        assertEquals(BarContract.TOP_ASIDE_OFF, TopDecision.aside(in));
        in = shown();
        in.nativeScreen = true;
        in.pull = TopDumps.PULL_OPEN;
        assertEquals(BarContract.TOP_ASIDE_NATIVE, TopDecision.aside(in));
        in = shown();
        in.pull = TopDumps.PULL_OPEN;
        in.overlay = true;
        assertEquals(BarContract.TOP_ASIDE_PULLDOWN, TopDecision.aside(in));
        in = shown();
        in.overlay = true;
        in.homeFront = true;
        assertEquals(BarContract.TOP_ASIDE_OVERLAY, TopDecision.aside(in));
    }

    @Test
    public void closingSequence_staysAsideUntilClosed() {
        // Android 13's shade on its way closed reads visible but not focusable (like a heads-up) for 250-500 ms.
        int[] reads = {TopDumps.PULL_OPEN, TopDumps.PULL_HEADS_UP, TopDumps.PULL_CLOSED};
        int[] want = {BarContract.TOP_ASIDE_PULLDOWN, BarContract.TOP_ASIDE_PULLDOWN, BarContract.TOP_ASIDE_NONE};
        boolean cycle = false;
        for (int i = 0; i < reads.length; i++) {
            TopDecision.TopInputs in = shown();
            in.pull = reads[i];
            cycle = reads[i] == TopDumps.PULL_OPEN || TopDecision.stillClosing(cycle, reads[i]);
            in.pullClosing = cycle;
            assertEquals("read " + i, want[i], TopDecision.aside(in));
        }
    }

    @Test
    public void headsUpFromClosed_isNone() {
        boolean cycle = TopDecision.stillClosing(false, TopDumps.PULL_HEADS_UP);
        assertFalse(cycle);
        TopDecision.TopInputs in = shown();
        in.pull = TopDumps.PULL_HEADS_UP;
        in.pullClosing = cycle;
        assertEquals(BarContract.TOP_ASIDE_NONE, TopDecision.aside(in));
    }

    @Test
    public void stillClosing_untilClosedOnly() {
        assertTrue(TopDecision.stillClosing(true, TopDumps.PULL_OPEN));
        assertTrue(TopDecision.stillClosing(true, TopDumps.PULL_HEADS_UP));
        assertFalse(TopDecision.stillClosing(true, TopDumps.PULL_CLOSED));
        assertFalse(TopDecision.stillClosing(false, TopDumps.PULL_OPEN));
        assertFalse(TopDecision.stillClosing(false, TopDumps.PULL_CLOSED));
    }
}
