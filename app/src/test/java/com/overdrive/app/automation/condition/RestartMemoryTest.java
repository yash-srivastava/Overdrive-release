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

    @Test public void powerSideRoundTrips() throws Exception {
        File dir = tempDir();
        assertNull(RestartMemory.lastPowerOn(dir));
        RestartMemory.rememberPowerOn(dir, false);
        assertEquals(Boolean.FALSE, RestartMemory.lastPowerOn(dir));
        RestartMemory.rememberPowerOn(dir, true);
        assertEquals(Boolean.TRUE, RestartMemory.lastPowerOn(dir));
    }

    @Test public void garbagePowerFileIsUnknown() throws Exception {
        File dir = tempDir();
        Files.write(new File(dir, RestartMemory.POWER_FILE).toPath(), "acc".getBytes());
        assertNull(RestartMemory.lastPowerOn(dir));
    }
}
