package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SdReaderReattachTest {
    private static final String READER = "usb1/1-1/1-1.3/1-1.3.1";
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File disk(int host, String name) throws IOException {
        File disk = new File(tmp.getRoot(), READER + "/1-1.3.1:1.0/host" + host + "/target" + host + ":0:0/" + host + ":0:0:0/block/" + name);
        assertTrue(disk.mkdirs());
        return disk;
    }

    @Test
    public void theReaderIsFoundFromTheCardsPartition() throws Exception {
        File partition = new File(disk(1, "sdg"), "sdg1");
        File usb = SdReaderReattach.interfaceOf(partition);
        assertEquals("1-1.3.1:1.0", usb.getName());
        write(usb.getParentFile(), "busnum", "1");
        write(usb.getParentFile(), "devnum", "9");
        assertEquals("/dev/bus/usb/001/009", SdReaderReattach.deviceName(usb.getParentFile()));
        assertNull(SdReaderReattach.interfaceOf(new File("/sys/devices/platform/soc/4744000.sdhci/mmc_host/mmc0/mmc0:0001/block/mmcblk0")));
    }

    @Test
    public void aReattachedReaderHasAnotherDisk() throws Exception {
        File old = disk(1, "sdg");
        File usb = SdReaderReattach.interfaceOf(old);
        assertEquals(old, SdReaderReattach.diskOf(usb));
        assertTrue(new File(usb, "host1").renameTo(new File(tmp.getRoot(), "gone")));
        assertNull(SdReaderReattach.diskOf(usb));
        assertEquals(disk(2, "sdg"), SdReaderReattach.diskOf(usb));
    }

    @Test
    public void aCardThatKeepsFailingIsLeftAlone() {
        SdReaderReattach.Budget budget = new SdReaderReattach.Budget();
        long now = 5_000L;
        for (int i = 0; i < SdReaderReattach.Budget.TRIES; i++) {
            assertTrue(budget.take(now));
            assertFalse(budget.take(now + SdReaderReattach.Budget.GAP_MS - 1));
            now += SdReaderReattach.Budget.GAP_MS;
        }
        assertTrue(budget.isSpent(now));
        assertFalse(budget.take(now));
        assertFalse(budget.isSpent(5_000L + SdReaderReattach.Budget.WINDOW_MS));
        assertTrue(budget.take(5_000L + SdReaderReattach.Budget.WINDOW_MS));
    }

    /** Once unmounted, a stuck card can't be mounted again, so a reader that is out of reach must leave it as it is. */
    @Test
    public void theReaderIsInHandBeforeTheCardIsUnmounted() throws Exception {
        String src = new String(Files.readAllBytes(Paths.get("src/main/java/com/overdrive/app/storage/StorageManager.java")), StandardCharsets.UTF_8);
        int run = src.indexOf("private boolean runReaderReattach(String volumeId)");
        int open = src.indexOf("SdReaderReattach.open(", run);
        int unmount = src.indexOf("unmountStuckCard(volumeId);", run);
        int again = src.indexOf("reader.reattach();", run);
        assertTrue(run > 0 && open > run && unmount > open && again > unmount);
        int restart = src.indexOf("private void checkStuckCardRestart()");
        assertTrue("the head unit restarts only when this has failed", src.indexOf("!sdStuckTold", restart) > restart);
    }

    private static void write(File dir, String name, String text) throws IOException {
        Files.write(new File(dir, name).toPath(), (text + "\n").getBytes(StandardCharsets.US_ASCII));
    }
}
