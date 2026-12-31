package com.overdrive.app.launcher;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PackageMissingTrackerTest {
    @Test
    public void missingExpiresAfterGracePeriod() {
        PackageMissingTracker tracker = new PackageMissingTracker(60_000L);
        tracker.observe(false, 1_000L);
        assertFalse(tracker.isExpired(60_999L));
        assertTrue(tracker.isExpired(61_000L));
    }

    @Test
    public void installedAtGraceRecheckPreservesSettings() {
        PackageMissingTracker tracker = new PackageMissingTracker(60_000L);
        tracker.observe(false, 1_000L);
        tracker.observe(true, 61_000L);
        assertFalse(tracker.isExpired(61_000L));
    }
}
