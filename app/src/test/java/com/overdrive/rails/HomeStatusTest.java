package com.overdrive.rails;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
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
    }
}
