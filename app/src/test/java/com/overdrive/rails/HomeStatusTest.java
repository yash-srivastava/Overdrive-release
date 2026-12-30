package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.HomeStatus;

import org.junit.Test;

/** The main app's status chips for the home: a malformed extra shows nothing rather than garbage. */
public class HomeStatusTest {

    @Test
    public void missingArraysAreNoChips() {
        assertSame(HomeStatus.NONE, HomeStatus.of(null, new int[] {1}, new String[] {"REC"}));
        assertSame(HomeStatus.NONE, HomeStatus.of(new int[0], new int[0], new String[0]));
        assertTrue(HomeStatus.NONE.isEmpty());
    }

    @Test
    public void unknownKindsTonesAndEmptyLabelsAreDropped() {
        HomeStatus s = HomeStatus.of(
                new int[] {HomeStatus.KIND_REC, 9, HomeStatus.KIND_MIC, HomeStatus.KIND_TRIP},
                new int[] {HomeStatus.TONE_LIVE, HomeStatus.TONE_LIVE, 7, HomeStatus.TONE_FAULT},
                new String[] {"REC", "X", "MIC", "  "});
        assertEquals(1, s.size());
        assertEquals(HomeStatus.KIND_REC, s.kind(0));
    }

    @Test
    public void eachKindShowsOnceAndTheShortestArrayDecides() {
        HomeStatus s = HomeStatus.of(
                new int[] {HomeStatus.KIND_REC, HomeStatus.KIND_REC, HomeStatus.KIND_MIC, HomeStatus.KIND_CLIP},
                new int[] {HomeStatus.TONE_LIVE, HomeStatus.TONE_OFF, HomeStatus.TONE_ARMED},
                new String[] {"REC", "OFF", "MIC", "CLIP"});
        assertEquals(2, s.size());
        assertEquals(HomeStatus.TONE_LIVE, s.tone(0));
        assertEquals(HomeStatus.KIND_MIC, s.kind(1));
        assertEquals(HomeStatus.TONE_ARMED, s.tone(1));
    }

    @Test
    public void labelsAreTrimmedAndCut() {
        HomeStatus s = HomeStatus.of(new int[] {HomeStatus.KIND_TRIP}, new int[] {HomeStatus.TONE_LIVE},
                new String[] {"  a-very-long-trip-label  "});
        assertEquals(HomeStatus.MAX_LABEL, s.label(0).length());
        assertEquals("a-very-long-", s.label(0));
    }

    @Test
    public void equalChipsAreEqual() {
        HomeStatus a = HomeStatus.of(new int[] {1, 2}, new int[] {1, 2}, new String[] {"REC", "MIC"});
        HomeStatus b = HomeStatus.of(new int[] {1, 2}, new int[] {1, 2}, new String[] {"REC", "MIC"});
        HomeStatus c = HomeStatus.of(new int[] {1, 2}, new int[] {1, 3}, new String[] {"REC", "MIC"});
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        // a target is part of what a chip is
        HomeStatus d = HomeStatus.of(new int[] {1, 2}, new int[] {1, 2}, new String[] {"REC", "MIC"},
                new String[] {null, "assistant_voice"});
        assertNotEquals(a, d);
        assertEquals(d, HomeStatus.of(new int[] {1, 2}, new int[] {1, 2}, new String[] {"REC", "MIC"},
                new String[] {null, "assistant_voice"}));
        assertEquals(a, HomeStatus.of(new int[] {1, 2}, new int[] {1, 2}, new String[] {"REC", "MIC"},
                new String[] {null, null}));
    }

    @Test
    public void targetsAreOptionalAndOnlyPageNames() {
        // an older main app sends none: no chip has a target
        HomeStatus old = HomeStatus.of(new int[] {HomeStatus.KIND_MIC}, new int[] {HomeStatus.TONE_OFF},
                new String[] {"MIC"});
        assertNull(old.target(0));
        assertNull(old.targetOf(HomeStatus.KIND_MIC));
        HomeStatus s = HomeStatus.of(
                new int[] {HomeStatus.KIND_REC, HomeStatus.KIND_MIC, HomeStatus.KIND_CLIP, HomeStatus.KIND_TRIP},
                new int[] {HomeStatus.TONE_LIVE, HomeStatus.TONE_LIVE, HomeStatus.TONE_OFF, HomeStatus.TONE_LIVE},
                new String[] {"REC", "MIC", "CLIP", "TRIP"},
                new String[] {"Recordings", "assistant_voice", "../x"});
        assertEquals(4, s.size());
        // not a page name: no target, the home's own choice
        assertNull(s.target(0));
        assertEquals("assistant_voice", s.target(1));
        assertEquals("assistant_voice", s.targetOf(HomeStatus.KIND_MIC));
        assertNull(s.target(2));
        // a shorter array leaves the rest without
        assertNull(s.target(3));
        assertNull(HomeStatus.NONE.targetOf(HomeStatus.KIND_MIC));
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i <= HomeStatus.MAX_TARGET; i++) longName.append('a');
        assertNull(HomeStatus.of(new int[] {HomeStatus.KIND_MIC}, new int[] {HomeStatus.TONE_OFF},
                new String[] {"MIC"}, new String[] {longName.toString()}).target(0));
    }

    @Test
    public void aDroppedChipTakesItsTargetWithIt() {
        HomeStatus s = HomeStatus.of(
                new int[] {9, HomeStatus.KIND_MIC},
                new int[] {HomeStatus.TONE_LIVE, HomeStatus.TONE_LIVE},
                new String[] {"X", "MIC"},
                new String[] {"recordings", "remote_communication"});
        assertEquals(1, s.size());
        assertEquals("remote_communication", s.target(0));
    }

    // ── the voice assistant's talk state (VoiceTalk) ─────────────────────────────────────────────────────────────

    private static HomeStatus rec(int voice) {
        return HomeStatus.of(new int[] {HomeStatus.KIND_REC}, new int[] {HomeStatus.TONE_LIVE}, new String[] {"REC"},
                null, voice);
    }

    @Test
    public void theTalkStateRidesWithTheChips() {
        HomeStatus idle = rec(com.overdrive.rails.bar.VoiceTalk.IDLE);
        assertEquals(1, idle.size());
        assertEquals(com.overdrive.rails.bar.VoiceTalk.IDLE, idle.voice());
        assertEquals(idle, rec(com.overdrive.rails.bar.VoiceTalk.IDLE));
        assertEquals(idle.hashCode(), rec(com.overdrive.rails.bar.VoiceTalk.IDLE).hashCode());
        // a change of state alone is a change: the home hears it
        assertNotEquals(idle, rec(com.overdrive.rails.bar.VoiceTalk.LISTENING));
        assertTrue(idle.toString().contains("idle"));
    }

    @Test
    public void aTalkStateAloneIsNotNone() {
        HomeStatus s = HomeStatus.of(new int[0], new int[0], new String[0], null,
                com.overdrive.rails.bar.VoiceTalk.LISTENING);
        assertTrue(s.isEmpty());
        assertFalse(s.isNone());
        assertEquals(com.overdrive.rails.bar.VoiceTalk.LISTENING, s.voice());
        assertTrue(HomeStatus.NONE.isNone());
    }

    @Test
    public void anUnknownTalkStateReadsAsNone() {
        assertEquals(com.overdrive.rails.bar.VoiceTalk.NONE, rec(9).voice());
        assertEquals(com.overdrive.rails.bar.VoiceTalk.NONE, rec(-1).voice());
        assertSame(HomeStatus.NONE, HomeStatus.of(new int[0], new int[0], new String[0], null, 9));
        assertSame(HomeStatus.NONE, HomeStatus.of(null, null, null, null, com.overdrive.rails.bar.VoiceTalk.IDLE));
    }

    @Test
    public void padChipCarriesLeftRightBits() {
        HomeStatus s = HomeStatus.of(new int[] {HomeStatus.KIND_PAD}, new int[] {HomeStatus.TONE_LIVE},
                new String[] {"PAD"}, null, com.overdrive.rails.bar.VoiceTalk.NONE,
                new int[] {HomeStatus.PAD_LEFT | HomeStatus.PAD_RIGHT});
        assertEquals(1, s.size());
        assertEquals(HomeStatus.KIND_PAD, s.kind(0));
        assertEquals(HomeStatus.PAD_LEFT | HomeStatus.PAD_RIGHT, s.padState(0));
        assertEquals(HomeStatus.PAD_LEFT | HomeStatus.PAD_RIGHT, s.padStateOf(HomeStatus.KIND_PAD));
        assertEquals(0, s.padStateOf(HomeStatus.KIND_REC));
        // unknown bits and non-pad kinds read 0
        HomeStatus t = HomeStatus.of(new int[] {HomeStatus.KIND_REC}, new int[] {HomeStatus.TONE_LIVE},
                new String[] {"REC"}, null, com.overdrive.rails.bar.VoiceTalk.NONE, new int[] {7});
        assertEquals(0, t.padState(0));
        // absent padStates reads 0
        assertEquals(0, HomeStatus.of(new int[] {HomeStatus.KIND_PAD}, new int[] {HomeStatus.TONE_OFF},
                new String[] {"PAD"}).padState(0));
        // unknown pad bits mask to left/right only
        assertEquals(HomeStatus.PAD_LEFT | HomeStatus.PAD_RIGHT,
                HomeStatus.of(new int[] {HomeStatus.KIND_PAD}, new int[] {HomeStatus.TONE_LIVE},
                        new String[] {"PAD"}, null, com.overdrive.rails.bar.VoiceTalk.NONE, new int[] {7}).padState(0));
        // equality differs only on pad bits
        assertNotEquals(s, HomeStatus.of(new int[] {HomeStatus.KIND_PAD}, new int[] {HomeStatus.TONE_LIVE},
                new String[] {"PAD"}, null, com.overdrive.rails.bar.VoiceTalk.NONE, new int[] {HomeStatus.PAD_LEFT}));
    }

    @Test
    public void chipsWithoutTheExtraHaveNone() {
        HomeStatus s = HomeStatus.of(new int[] {HomeStatus.KIND_REC}, new int[] {HomeStatus.TONE_LIVE},
                new String[] {"REC"});
        assertEquals(com.overdrive.rails.bar.VoiceTalk.NONE, s.voice());
        assertEquals(com.overdrive.rails.bar.VoiceTalk.NONE, HomeStatus.NONE.voice());
        assertEquals(s, rec(com.overdrive.rails.bar.VoiceTalk.NONE));
    }
}
