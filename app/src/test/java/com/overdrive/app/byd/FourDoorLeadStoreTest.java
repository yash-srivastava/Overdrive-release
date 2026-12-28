package com.overdrive.app.byd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FourDoorLeadStoreTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void theLeadSurvivesADaemonRestartUntilItIsForgotten() {
        File marker = new File(folder.getRoot(), ".overdrive_four_door_first");
        assertFalse(new FourDoorLeadStore(marker).leads());

        new FourDoorLeadStore(marker).set(true);
        assertTrue("a new daemon process reads it back", new FourDoorLeadStore(marker).leads());

        new FourDoorLeadStore(marker).set(false);
        assertFalse(new FourDoorLeadStore(marker).leads());
    }

    @Test
    public void anUnwritableMarkerStillLeadsForThisProcess() throws Exception {
        File notADirectory = folder.newFile("not-a-directory");
        FourDoorLeadStore store = new FourDoorLeadStore(new File(notADirectory, ".overdrive_four_door_first"));

        store.set(true);

        assertTrue(store.leads());
    }
}
