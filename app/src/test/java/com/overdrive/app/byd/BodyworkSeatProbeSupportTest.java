package com.overdrive.app.byd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BodyworkSeatProbeSupportTest {

    @Test
    public void everyAxisNotSupportedMeansNoSeatMemory() {
        assertTrue(BodyworkSeatProbe.allNotSupported(new int[]{-10013, -10013, -10013}));
    }

    @Test
    public void anyAxisTheCarKnowsKeepsTheFeature() {
        // -10011 is "no value yet" (asleep), not "not equipped".
        assertFalse(BodyworkSeatProbe.allNotSupported(new int[]{-10013, -10011, -10013}));
        assertFalse(BodyworkSeatProbe.allNotSupported(new int[]{-10013, 64, -10013}));
        assertFalse(BodyworkSeatProbe.allNotSupported(new int[]{-10013, Integer.MIN_VALUE}));
    }

    @Test
    public void noReadsIsNotProof() {
        assertFalse(BodyworkSeatProbe.allNotSupported(new int[0]));
        assertFalse(BodyworkSeatProbe.allNotSupported(null));
    }
}
