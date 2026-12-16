package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.Test;

public class RestartMemoryTest {
    private static File tempDir() throws Exception {
        File dir = Files.createTempDirectory("restart-memory").toFile();
        dir.deleteOnExit();
        return dir;
    }

    @Test public void bootFiresOncePerBootId() throws Exception {
        File dir = tempDir();
        assertFalse(RestartMemory.bootAlreadyFired(dir, "boot-a"));
        RestartMemory.markBootFired(dir, "boot-a");
        assertTrue(RestartMemory.bootAlreadyFired(dir, "boot-a"));
        assertFalse(RestartMemory.bootAlreadyFired(dir, "boot-b"));
    }

    @Test public void unreadableBootIdAlwaysFires() throws Exception {
        File dir = tempDir();
        RestartMemory.markBootFired(dir, null);
        assertFalse(RestartMemory.bootAlreadyFired(dir, null));
    }

    @Test public void powerSideRoundTripsWithinOneBoot() throws Exception {
        File dir = tempDir();
        assertNull(RestartMemory.lastPowerOn(dir, "boot-a"));
        RestartMemory.rememberPowerOn(dir, false, "boot-a");
        assertEquals(Boolean.FALSE, RestartMemory.lastPowerOn(dir, "boot-a"));
        RestartMemory.rememberPowerOn(dir, true, "boot-a");
        assertEquals(Boolean.TRUE, RestartMemory.lastPowerOn(dir, "boot-a"));
    }

    @Test public void sameSideInAnotherBootFires() throws Exception {
        // The daemon died before the off edge: the file still says on, but a new boot must fire.
        File dir = tempDir();
        RestartMemory.rememberPowerOn(dir, true, "boot-a");
        assertNull(RestartMemory.lastPowerOn(dir, "boot-b"));
    }

    @Test public void unreadableBootIdNeverSuppressesPower() throws Exception {
        File dir = tempDir();
        RestartMemory.rememberPowerOn(dir, true, "boot-a");
        assertNull(RestartMemory.lastPowerOn(dir, null));
        RestartMemory.rememberPowerOn(dir, false, null);
        assertEquals(Boolean.TRUE, RestartMemory.lastPowerOn(dir, "boot-a"));
    }

    @Test public void garbageOrOldPowerFileIsUnknown() throws Exception {
        File dir = tempDir();
        Files.write(new File(dir, RestartMemory.POWER_FILE).toPath(), "acc boot-a".getBytes());
        assertNull(RestartMemory.lastPowerOn(dir, "boot-a"));
        Files.write(new File(dir, RestartMemory.POWER_FILE).toPath(), "on".getBytes());
        assertNull(RestartMemory.lastPowerOn(dir, "boot-a"));
    }
}
