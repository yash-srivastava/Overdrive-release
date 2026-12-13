package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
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
}
