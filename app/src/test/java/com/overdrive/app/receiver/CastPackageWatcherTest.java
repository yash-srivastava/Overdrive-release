package com.overdrive.app.receiver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CastPackageWatcherTest {

    @Test
    public void packageRemovalRequiresTheFullConfirmationWindow() {
        long missingSince = 1_000L;

        assertFalse(CastPackageWatcher.removalGraceElapsed(missingSince, 120_999L));
        assertTrue(CastPackageWatcher.removalGraceElapsed(missingSince, 121_000L));
    }

    @Test
    public void clockRegressionDoesNotConfirmPackageRemoval() {
        assertFalse(CastPackageWatcher.removalGraceElapsed(121_000L, 120_999L));
    }
}
