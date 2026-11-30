package com.overdrive.app.surveillance.impact;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ParkedImpactControllerSafetyTest {

    @Test
    public void ownerPresenceGuardCoversStartupUnlockAndCharging() {
        assertTrue(ParkedImpactController.shouldSuppressImpactDeterrent(
                119_999L, true, true));
        assertFalse(ParkedImpactController.shouldSuppressImpactDeterrent(
                120_000L, true, true));
        assertTrue(ParkedImpactController.shouldSuppressImpactDeterrent(
                180_000L, false, true));
        assertTrue(ParkedImpactController.shouldSuppressImpactDeterrent(
                180_000L, true, false));
    }

    @Test
    public void unknownOrStaleOwnerReadingsFailSafe() {
        assertTrue(ParkedImpactController.shouldSuppressImpactDeterrent(
                180_000L, false, true));
        assertTrue(ParkedImpactController.shouldSuppressImpactDeterrent(
                180_000L, true, false));
    }
}
