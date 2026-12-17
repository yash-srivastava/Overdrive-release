package com.overdrive.app.priority;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** The app process's copy of the daemon's word: newest wins, a missed broadcast is caught up by the status poll. */
public class PriorityClientTest {
    private final List<String> heard = new ArrayList<>();
    private final PriorityClient.Listener listener = (held, reverse) -> heard.add(held + "/" + reverse);

    @Before
    public void setUp() {
        PriorityClient.resetForTest();
        PriorityClient.addListener(listener);
    }

    @After
    public void tearDown() {
        PriorityClient.resetForTest();
    }

    private static JSONObject status(boolean held, boolean reverse, long epoch, long seq) throws Exception {
        return new JSONObject().put(PriorityWord.STATUS_KEY, new JSONObject()
                .put(PriorityWord.EXTRA_HELD, held)
                .put(PriorityWord.EXTRA_REVERSE, reverse)
                .put(PriorityWord.EXTRA_EPOCH, epoch)
                .put(PriorityWord.EXTRA_SEQ, seq));
    }

    @Test
    public void nothingHoldsUntilTheDaemonSaysSo() {
        assertFalse(PriorityClient.held());
        assertFalse(PriorityClient.reverse());
    }

    @Test
    public void aBroadcastIsHeardOnceAndTold() {
        assertTrue(PriorityClient.apply(100L, 1L, true, true));
        assertTrue(PriorityClient.held());
        assertTrue(PriorityClient.reverse());
        // The same word again (the status poll's copy) changes nothing.
        assertFalse(PriorityClient.apply(100L, 1L, true, true));
        assertEquals(1, heard.size());
        assertEquals("true/true", heard.get(0));
    }

    @Test
    public void aStatusReadBeforeTheBroadcastCantUndoIt() throws Exception {
        PriorityClient.apply(100L, 3L, true, true);
        // The poll's reply was built at seq 2, before the view came up.
        PriorityClient.fromStatus(status(false, false, 100L, 2L));
        assertTrue(PriorityClient.held());
        // A later one counts.
        PriorityClient.fromStatus(status(false, false, 100L, 4L));
        assertFalse(PriorityClient.held());
    }

    @Test
    public void aMissedBroadcastIsCaughtUpByThePoll() throws Exception {
        PriorityClient.fromStatus(status(true, false, 100L, 7L));
        assertTrue(PriorityClient.held());
        assertFalse(PriorityClient.reverse());
        assertEquals("true/false", heard.get(0));
    }

    @Test
    public void aRestartedDaemonsWordCountsWhateverItsOrder() {
        PriorityClient.apply(100L, 9L, true, true);
        assertTrue(PriorityClient.apply(200L, 1L, false, false));
        assertFalse(PriorityClient.held());
    }

    @Test
    public void aDaemonWithoutTheWordHoldsNothing() throws Exception {
        PriorityClient.apply(100L, 1L, true, true);
        PriorityClient.fromStatus(new JSONObject().put("recordingStatus", new JSONObject()));
        assertFalse(PriorityClient.held());
        assertEquals("false/false", heard.get(heard.size() - 1));
        // An unreachable daemon (no status at all) leaves the last word for the next poll to settle.
        PriorityClient.apply(300L, 1L, true, false);
        PriorityClient.fromStatus(null);
        assertTrue(PriorityClient.held());
    }

    @Test
    public void aFailingListenerDoesntStopTheOthers() {
        PriorityClient.addListener((held, reverse) -> {
            throw new IllegalStateException("boom");
        });
        List<Boolean> late = new ArrayList<>();
        PriorityClient.addListener((held, reverse) -> late.add(held));
        PriorityClient.apply(100L, 1L, true, true);
        assertEquals(1, late.size());
    }
}
