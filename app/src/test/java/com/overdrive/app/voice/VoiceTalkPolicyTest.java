package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.VoiceTalk;

import org.junit.Test;

/**
 * A press from the launcher's talk buttons is the steering-wheel key's push-to-talk: it starts a turn when the
 * assistant is ready and ends the one running, and says why when it can't; the level goes to a watching launcher at
 * most fifteen times a second and only when it moves, and a launcher that went away is forgotten at once.
 */
public class VoiceTalkPolicyTest {

    @Test
    public void aPressStartsATurnWhenReady() {
        assertEquals(VoiceTalk.TALK_STARTED, VoiceTalkPolicy.decide(true, VoiceTalk.IDLE, false, false));
    }

    @Test
    public void aPressDuringATurnEndsIt() {
        for (int s : new int[] {VoiceTalk.LISTENING, VoiceTalk.THINKING, VoiceTalk.SPEAKING}) {
            assertEquals(VoiceTalk.TALK_ENDED, VoiceTalkPolicy.decide(true, s, false, false));
            // a turn that runs on a call or under the camera view still ends with a press
            assertEquals(VoiceTalk.TALK_ENDED, VoiceTalkPolicy.decide(true, s, true, true));
        }
    }

    @Test
    public void offUnavailableCallAndCameraSayWhy() {
        assertEquals(VoiceTalk.TALK_OFF, VoiceTalkPolicy.decide(false, VoiceTalk.OFF, false, false));
        assertEquals(VoiceTalk.TALK_OFF, VoiceTalkPolicy.decide(false, VoiceTalk.IDLE, true, true));
        assertEquals(VoiceTalk.TALK_NOT_NOW_CALL, VoiceTalkPolicy.decide(true, VoiceTalk.IDLE, true, false));
        assertEquals(VoiceTalk.TALK_NOT_NOW_CALL, VoiceTalkPolicy.decide(true, VoiceTalk.IDLE, true, true));
        assertEquals(VoiceTalk.TALK_NOT_NOW_CAMERA, VoiceTalkPolicy.decide(true, VoiceTalk.IDLE, false, true));
        assertEquals(VoiceTalk.TALK_UNAVAILABLE, VoiceTalkPolicy.decide(true, VoiceTalk.UNAVAILABLE, false, false));
        assertEquals(VoiceTalk.TALK_UNAVAILABLE, VoiceTalkPolicy.decide(true, VoiceTalk.NONE, false, false));
    }

    @Test
    public void levelsGoAtMostFifteenTimesASecondAndOnlyWhenTheyMove() {
        VoiceTalkPolicy.LevelGate g = new VoiceTalkPolicy.LevelGate();
        assertEquals(VoiceTalk.levelCode(0.5f), g.next(1000, 0.5f));
        assertEquals(-1, g.next(1030, 0.9f));
        // past the interval but the same code: nothing
        assertEquals(-1, g.next(1070, 0.5f));
        assertEquals(VoiceTalk.levelCode(0.8f), g.next(1070, 0.8f));
        assertEquals(-1, g.next(1070 + VoiceTalk.LEVEL_MIN_INTERVAL_MS - 1, 0.1f));
        assertEquals(VoiceTalk.levelCode(0.1f), g.next(1070 + VoiceTalk.LEVEL_MIN_INTERVAL_MS, 0.1f));
        // a new turn starts from nothing sent
        g.reset();
        assertEquals(VoiceTalk.levelCode(0.1f), g.next(1071 + VoiceTalk.LEVEL_MIN_INTERVAL_MS, 0.1f));
    }

    @Test
    public void aWatcherThatFailsIsDropped() {
        VoiceTalkPolicy.Watch<String> w = new VoiceTalkPolicy.Watch<>();
        assertFalse(w.send(x -> { throw new AssertionError("nobody watches"); }));
        w.set("launcher");
        int[] sent = {0};
        assertTrue(w.send(x -> sent[0]++));
        assertEquals(1, sent[0]);
        assertFalse(w.send(x -> { throw new IllegalStateException("dead object"); }));
        assertNull(w.get());
        assertFalse(w.send(x -> sent[0]++));
        assertEquals(1, sent[0]);
    }

    @Test
    public void onlyTheWatcherItselfStopsWatching() {
        VoiceTalkPolicy.Watch<String> w = new VoiceTalkPolicy.Watch<>();
        w.set("a");
        w.clear("b");
        assertSame("a", w.get());
        w.clear("a");
        assertNull(w.get());
    }
}
