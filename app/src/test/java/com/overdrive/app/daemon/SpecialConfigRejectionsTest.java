package com.overdrive.app.daemon;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** #1786: a rejected best-effort Special Config key isn't re-sent in the same process. */
public class SpecialConfigRejectionsTest {

    private static final int ISP_NEED = 0x4090103E;
    private static final int ISP_STATE = 0x4090103C;
    private static final int KEEP_ALIVE = 782237711;

    @Test
    public void bestEffortKeyIsSkippedAfterFirstRejection() {
        SpecialConfigRejections r = new SpecialConfigRejections();
        assertFalse(r.shouldSkip(ISP_NEED));
        assertTrue("first rejection is remembered (logs once)", r.recordRejection(ISP_NEED, true));
        assertFalse("second record doesn't log again", r.recordRejection(ISP_NEED, true));
        assertTrue(r.shouldSkip(ISP_NEED));
        assertFalse("per key", r.shouldSkip(ISP_STATE));
    }

    @Test
    public void functionalKeyIsAlwaysRetried() {
        SpecialConfigRejections r = new SpecialConfigRejections();
        assertFalse(r.recordRejection(KEEP_ALIVE, false));
        assertFalse(r.shouldSkip(KEEP_ALIVE));
    }

    @Test
    public void onlyTheIspKeysAreBestEffort() {
        assertTrue(SpecialConfigRejections.isBestEffort(ISP_NEED));
        assertTrue(SpecialConfigRejections.isBestEffort(ISP_STATE));
        assertFalse(SpecialConfigRejections.isBestEffort(KEEP_ALIVE));
        assertFalse(SpecialConfigRejections.isBestEffort(782237728));
    }
}
