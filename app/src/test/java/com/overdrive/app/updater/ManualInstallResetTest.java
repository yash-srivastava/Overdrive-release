package com.overdrive.app.updater;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ManualInstallResetTest {
    private static final long FIRST = 1_000L, BOOT = 5_000L, INSTALL = 6_000L;

    @Test
    public void daemonsAreResetOncePerInstallOverAnEarlierVersion() {
        assertTrue(UpdateLifecycle.needsReset(FIRST, INSTALL, 0L, BOOT));
        assertFalse("already reset for this install", UpdateLifecycle.needsReset(FIRST, INSTALL, INSTALL, BOOT));
        assertTrue("installed again since", UpdateLifecycle.needsReset(FIRST, 7_000L, INSTALL, BOOT));
    }

    @Test
    public void nothingToResetWithoutOldDaemons() {
        assertFalse("first install", UpdateLifecycle.needsReset(INSTALL, INSTALL, 0L, BOOT));
        assertFalse("the head unit restarted since", UpdateLifecycle.needsReset(FIRST, INSTALL, 0L, 8_000L));
    }
}
