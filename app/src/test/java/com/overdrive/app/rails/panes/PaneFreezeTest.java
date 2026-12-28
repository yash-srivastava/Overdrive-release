package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.function.LongConsumer;

/** panecopy: a screen that stops for good while a pane draws straight into its layer is noticed, and nothing else is. */
public class PaneFreezeTest {
    /** The questions asked and not answered yet. */
    private final ArrayDeque<LongConsumer> asked = new ArrayDeque<>();
    private final PaneFreeze watch = new PaneFreeze(true, asked::add);
    private long now = 50_000L;

    @Test
    public void aScreenThatStopsIsNoticedWithinSeconds() {
        long from = now;
        int verdict = PaneFreeze.NOTHING;
        while (verdict == PaneFreeze.NOTHING && now - from < 60_000L) verdict = look(true);
        assertEquals(PaneFreeze.FROZE, verdict);
        assertTrue((now - from) + " ms", now - from <= 13_000L);
        // told once
        for (int i = 0; i < 30; i++) assertEquals(PaneFreeze.NOTHING, look(true));
    }

    @Test
    public void alsoOnceItRanWellForAWhile() {
        for (int i = 0; i < 10; i++) {
            assertEquals(PaneFreeze.NOTHING, look(true));
            answer(40);
        }
        int verdict = PaneFreeze.NOTHING;
        for (int i = 0; i < 13 && verdict == PaneFreeze.NOTHING; i++) verdict = look(true);
        assertEquals(PaneFreeze.FROZE, verdict);
    }

    @Test
    public void aScreenThatAnswersWhileAnAppDrawsAndDrawsIsFineForGood() {
        long from = now;
        int verdict = PaneFreeze.NOTHING;
        while (verdict == PaneFreeze.NOTHING && now - from < 200_000L) {
            verdict = look(true);
            answer(Math.min(127, (now - from) / 16));
        }
        assertEquals(PaneFreeze.FINE, verdict);
        // not on its first frames: the screen had a minute to stop
        assertTrue((now - from) + " ms", now - from >= 60_000L);
        assertFalse(watch.open());
        for (int i = 0; i < 30; i++) assertEquals(PaneFreeze.NOTHING, look(true));
        assertTrue("nothing is asked any more", asked.isEmpty());
    }

    @Test
    public void anAppThatHardlyDrawsProvesNothingEitherWay() {
        for (int i = 0; i < 600; i++) {
            assertEquals(PaneFreeze.NOTHING, look(true));
            answer(2);
        }
        assertTrue(watch.open());
    }

    @Test
    public void aHeadUnitThatIsBusyNowAndThenIsLeftAlone() {
        for (int i = 0; i < 40; i++) {
            // one question goes unanswered until the next is asked, which is answered at once (the first one too, late)
            while (asked.size() < 2) assertEquals(PaneFreeze.NOTHING, look(true));
            answer(5);
            assertEquals(PaneFreeze.NOTHING, look(true));
        }
    }

    @Test
    public void aLateAnswerIsNoAnswerToTheNextQuestion() {
        while (asked.size() < 2) assertEquals(PaneFreeze.NOTHING, look(true));
        asked.poll().accept(5L); // what the screen said to the first question once it gave up waiting
        int verdict = PaneFreeze.NOTHING;
        for (int i = 0; i < 6 && verdict == PaneFreeze.NOTHING; i++) verdict = look(true);
        assertEquals(PaneFreeze.FROZE, verdict);
    }

    @Test
    public void nothingIsAskedWhileNoAppDrawsStraight() {
        for (int i = 0; i < 60; i++) assertEquals(PaneFreeze.NOTHING, look(false));
        assertTrue(asked.isEmpty());
        // a pane that hides while a question waits starts over when it shows again
        while (asked.isEmpty()) look(true);
        look(true);
        look(true);
        look(false);
        asked.clear();
        for (int i = 0; i < 6; i++) assertEquals(PaneFreeze.NOTHING, look(true));
    }

    @Test
    public void framesThatCantBeCountedProveNothing() {
        for (int i = 0; i < 600; i++) {
            assertEquals(PaneFreeze.NOTHING, look(true));
            answer(-1);
        }
        assertTrue(watch.open());
    }

    @Test
    public void aHeadUnitThatIsKnownIsNotWatched() {
        PaneFreeze known = new PaneFreeze(false, asked::add);
        for (int i = 0; i < 60; i++) assertEquals(PaneFreeze.NOTHING, known.look(now += 1_000L, true));
        assertTrue(asked.isEmpty());
    }

    private int look(boolean drawing) {
        return watch.look(now += 1_000L, drawing);
    }

    private void answer(long frames) {
        while (!asked.isEmpty()) asked.poll().accept(frames);
    }
}
