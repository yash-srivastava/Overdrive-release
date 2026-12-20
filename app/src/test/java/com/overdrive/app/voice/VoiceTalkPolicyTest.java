package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.VoiceTalk;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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
        w.start("launcher");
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
        w.start("a");
        w.clear("b");
        assertSame("a", w.get());
        w.clear("a");
        assertNull(w.get());
    }

    @Test
    public void aWatcherLetGoHasItsDeathLinkUndone() {
        List<String> log = new ArrayList<>();
        VoiceTalkPolicy.Watch<String> w = new VoiceTalkPolicy.Watch<>(new VoiceTalkPolicy.Watch.Links<String>() {
            @Override public boolean link(String to) {
                log.add("link " + to);
                return !to.startsWith("dead");
            }

            @Override public void unlink(String to) {
                log.add("unlink " + to);
            }
        });
        assertTrue(w.start("home"));
        assertFalse("the same one again changes nothing", w.start("home"));
        w.stop("home"); // UNWATCH: the home went off screen
        assertNull(w.get());
        assertTrue(w.start("home")); // and came back
        assertTrue(w.start("bar")); // another replaces it: the one before lets go
        w.stop("home"); // not the watcher: nothing
        assertFalse(w.send(x -> { throw new IllegalStateException("dead object"); }));
        assertFalse("dead before it linked: it never watches", w.start("dead"));
        assertNull(w.get());
        assertTrue(w.start("home"));
        w.clear("home"); // it died: its link went with it, nothing to undo
        assertNull(w.get());
        assertEquals("one link at a time, each undone as it lets go",
                Arrays.asList("link home", "unlink home", "link home", "unlink home", "link bar", "unlink bar",
                        "link dead", "link home"), log);
    }

    @Test
    public void aCallerIsAskedEachCallButKeptFiveSecondsOnceAllowed() {
        VoiceTalkPolicy.Callers c = new VoiceTalkPolicy.Callers();
        int[] asked = {0};
        List<Integer> refused = new ArrayList<>();
        boolean[] signed = {true};
        VoiceTalkPolicy.Callers.Check check = uid -> {
            asked[0]++;
            return signed[0];
        };
        assertTrue(c.allowed(10119, 0, check, refused::add));
        assertTrue(c.allowed(10119, 4_999, check, refused::add));
        assertEquals("kept for a pane's stream of touches", 1, asked[0]);
        signed[0] = false; // reinstalled under a reused uid, signed by another key
        assertFalse("judged afresh after five seconds", c.allowed(10119, 5_000, check, refused::add));
        assertEquals(2, asked[0]);
        assertFalse(c.allowed(10119, 5_001, check, refused::add));
        assertEquals("a refused caller is asked again each call", 3, asked[0]);
        assertEquals("and logged once", Arrays.asList(10119), refused);
        assertFalse(c.allowed(10200, 5_002, check, refused::add));
        assertEquals(Arrays.asList(10119, 10200), refused);
        assertFalse("no caller (a message from inside) is never asked", c.allowed(-1, 5_003, check, refused::add));
        assertEquals(4, asked[0]);
    }

    @Test
    public void aRefusedCallersLogStaysBounded() {
        VoiceTalkPolicy.Callers c = new VoiceTalkPolicy.Callers();
        List<Integer> refused = new ArrayList<>();
        for (int uid = 20000; uid < 20100; uid++) c.allowed(uid, 0, x -> false, refused::add);
        assertEquals(VoiceTalkPolicy.Callers.MAX_LOGGED, refused.size());
    }

    @Test
    public void aLevelGoesOutOnlyFromInsideCore() {
        assertTrue("posted by core's own thread: no sending uid", VoiceTalkPolicy.fromInside(-1));
        assertFalse("any message over the link has its caller's uid", VoiceTalkPolicy.fromInside(10119));
        assertFalse(VoiceTalkPolicy.fromInside(0));
    }
}
