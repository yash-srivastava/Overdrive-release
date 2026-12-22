package com.overdrive.app.receiver;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CastPackageWatcherFallbackTest {
    @Test
    public void missingPackageIsHandledOnceUntilItIsInstalledAgain() {
        String pkg = "com.overdrive.test.castwatcher.missing";

        assertTrue(CastPackageWatcher.shouldHandleMissingPackage(pkg, false));
        assertFalse(CastPackageWatcher.shouldHandleMissingPackage(pkg, false));
        assertFalse(CastPackageWatcher.shouldHandleMissingPackage(pkg, true));
        assertTrue(CastPackageWatcher.shouldHandleMissingPackage(pkg, false));
    }

    @Test
    public void emptyPackageNamesAreIgnored() {
        assertFalse(CastPackageWatcher.shouldHandleMissingPackage(null, false));
        assertFalse(CastPackageWatcher.shouldHandleMissingPackage("", false));
    }
}
