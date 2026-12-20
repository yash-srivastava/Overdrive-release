package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.VoiceTalk;

import org.junit.Test;

/**
 * The launcher's talk buttons and the main app agree on the wire: the states, a press's answers and the link's
 * messages keep their numbers across versions, and a level travels as a byte that comes back within one step.
 */
public class VoiceTalkTest {

    @Test
    public void codesAreStableAndOnlyKnownStatesRead() {
        assertEquals(1, VoiceTalk.VERSION);
        assertEquals(0, VoiceTalk.NONE);
        assertEquals(1, VoiceTalk.OFF);
        assertEquals(2, VoiceTalk.UNAVAILABLE);
        assertEquals(3, VoiceTalk.IDLE);
        assertEquals(4, VoiceTalk.LISTENING);
        assertEquals(5, VoiceTalk.THINKING);
        assertEquals(6, VoiceTalk.SPEAKING);
        assertEquals(0, VoiceTalk.TALK_STARTED);
        assertEquals(1, VoiceTalk.TALK_ENDED);
        assertEquals(2, VoiceTalk.TALK_OFF);
        assertEquals(3, VoiceTalk.TALK_UNAVAILABLE);
        assertEquals(4, VoiceTalk.TALK_NOT_NOW_CALL);
        assertEquals(5, VoiceTalk.TALK_NOT_NOW_CAMERA);
        assertEquals(6, VoiceTalk.TALK_REFUSED);
        assertEquals(1, VoiceTalk.MSG_TALK);
        assertEquals(2, VoiceTalk.MSG_WATCH);
        assertEquals(3, VoiceTalk.MSG_UNWATCH);
        assertEquals(11, VoiceTalk.MSG_TALK_RESULT);
        assertEquals(12, VoiceTalk.MSG_LEVEL);
        assertEquals("com.overdrive.app.extra.STATUS_VOICE", VoiceTalk.EXTRA_VOICE);
        assertEquals("com.overdrive.app.extra.STATUS_VOICE_LINK", VoiceTalk.EXTRA_VOICE_LINK);
        assertEquals(255, VoiceTalk.LEVEL_MAX);
        assertEquals(67, VoiceTalk.LEVEL_MIN_INTERVAL_MS);

        assertFalse(VoiceTalk.known(VoiceTalk.NONE));
        for (int s = VoiceTalk.OFF; s <= VoiceTalk.SPEAKING; s++) assertTrue(VoiceTalk.known(s));
        assertFalse(VoiceTalk.known(7));
        assertFalse(VoiceTalk.known(-1));
        assertFalse(VoiceTalk.inTurn(VoiceTalk.IDLE));
        assertFalse(VoiceTalk.inTurn(VoiceTalk.OFF));
        assertTrue(VoiceTalk.inTurn(VoiceTalk.LISTENING));
        assertTrue(VoiceTalk.inTurn(VoiceTalk.THINKING));
        assertTrue(VoiceTalk.inTurn(VoiceTalk.SPEAKING));
        assertFalse(VoiceTalk.inTurn(7));
        assertEquals("listening", VoiceTalk.name(VoiceTalk.LISTENING));
        assertEquals("state-9", VoiceTalk.name(9));
    }

    @Test
    public void levelsRoundTripWithinOneStep() {
        for (float x : new float[] {0f, 0.5f, 1f, 0.123f}) {
            assertEquals(x, VoiceTalk.level(VoiceTalk.levelCode(x)), 1f / 255f);
        }
        assertEquals(0, VoiceTalk.levelCode(-1f));
        assertEquals(255, VoiceTalk.levelCode(2f));
        assertEquals(0, VoiceTalk.levelCode(Float.NaN));
        assertEquals(1f, VoiceTalk.level(999), 0f);
        assertEquals(0f, VoiceTalk.level(-5), 0f);
    }
}
