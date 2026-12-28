package com.overdrive.app.byd;

import static com.overdrive.app.byd.UnlockMethodMemory.Method.CLOUD;
import static com.overdrive.app.byd.UnlockMethodMemory.Method.FOUR_DOOR;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UnlockMethodMemoryTest {
    private static final String OFF_WIFI = UnlockMethodMemory.situation(0, true);
    private static final String ON_WIFI = UnlockMethodMemory.situation(2, true);

    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void situationsAreCarPowerAndWifi() {
        assertEquals("off.wifi", OFF_WIFI);
        assertEquals("on.wifi", ON_WIFI);
        assertEquals("off.no_wifi", UnlockMethodMemory.situation(0, false));
        assertEquals("unknown.no_wifi", UnlockMethodMemory.situation(BydVehicleData.UNAVAILABLE, false));
    }

    @Test
    public void eachSituationKeepsItsOwnMethodAcrossADaemonRestart() {
        File file = new File(folder.getRoot(), "methods");
        UnlockMethodMemory memory = new UnlockMethodMemory(file);
        assertFalse(memory.leads(OFF_WIFI, CLOUD));
        memory.worked(OFF_WIFI, CLOUD);
        memory.worked(ON_WIFI, FOUR_DOOR);

        UnlockMethodMemory restarted = new UnlockMethodMemory(file);
        assertTrue(restarted.leads(OFF_WIFI, CLOUD));
        assertFalse(restarted.leads(OFF_WIFI, FOUR_DOOR));
        assertTrue(restarted.leads(ON_WIFI, FOUR_DOOR));
    }

    @Test
    public void onlyTheSecondMissInARowForgetsTheMethod() {
        File file = new File(folder.getRoot(), "methods");
        UnlockMethodMemory memory = new UnlockMethodMemory(file);
        memory.worked(OFF_WIFI, CLOUD);

        assertFalse(memory.missed(OFF_WIFI, CLOUD));
        memory.worked(OFF_WIFI, CLOUD);
        assertFalse("an unlock in between starts the count again", memory.missed(OFF_WIFI, CLOUD));

        UnlockMethodMemory restarted = new UnlockMethodMemory(file);
        assertTrue(restarted.leads(OFF_WIFI, CLOUD));
        assertTrue("the first miss survives the restart", restarted.missed(OFF_WIFI, CLOUD));
        assertFalse(new UnlockMethodMemory(file).leads(OFF_WIFI, CLOUD));
    }

    @Test
    public void anUnwritableFileStillCountsForThisProcessAndADamagedOneIsIgnored() throws Exception {
        File file = folder.newFile("not-a-directory");
        UnlockMethodMemory unwritable = new UnlockMethodMemory(new File(file, "methods"));
        unwritable.worked(OFF_WIFI, CLOUD);
        assertTrue(unwritable.leads(OFF_WIFI, CLOUD));

        Files.write(file.toPath(), "off.wifi=CLOUD\non.wifi=\\u00".getBytes("UTF-8"));
        assertFalse(new UnlockMethodMemory(file).leads(OFF_WIFI, CLOUD));
    }

    @Test
    public void theCloudLeadsOnlyOnceItWasNeededTwiceInARow() {
        File file = new File(folder.getRoot(), "methods");
        UnlockMethodMemory memory = new UnlockMethodMemory(file);
        assertFalse(memory.cloudWorked(OFF_WIFI));
        assertFalse("the car may just have been busy", memory.leads(OFF_WIFI, CLOUD));
        memory.localWorked(OFF_WIFI);
        assertFalse("a local unlock in between starts over", memory.cloudWorked(OFF_WIFI));
        assertFalse("another situation doesn't count", memory.cloudWorked(ON_WIFI));

        UnlockMethodMemory restarted = new UnlockMethodMemory(file);
        assertTrue(restarted.cloudWorked(OFF_WIFI));
        assertTrue(restarted.leads(OFF_WIFI, CLOUD));
        assertTrue("it stays in front while it works", restarted.cloudWorked(OFF_WIFI));

        restarted.worked(ON_WIFI, FOUR_DOOR);
        assertFalse("the four-door write is local too", restarted.cloudWorked(ON_WIFI));
        assertTrue(restarted.leads(ON_WIFI, FOUR_DOOR));
    }
}
