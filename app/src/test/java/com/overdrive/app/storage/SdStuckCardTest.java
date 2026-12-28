package com.overdrive.app.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** An SD card whose I/O never reaches the reader is not remounted: only detecting the reader again clears it. */
public class SdStuckCardTest {

    // Read on a DiLink 3 car with a stuck card, before and after one `sm mount`.
    private static final String STAT_BEFORE =
            "    8716   242267   526681   129030       13        0       13    67890        0    51790   196930";
    private static final String STAT_AFTER =
            "    8896   242267   531081   129030       13        0       13    67890        0    51790   196930";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File disk(String stat, String requests, String answered) throws Exception {
        File disk = tmp.newFolder();
        assertTrue(new File(disk, "device").mkdir());
        write(disk, "stat", stat);
        write(disk, "device/iorequest_cnt", requests);
        write(disk, "device/iodone_cnt", answered);
        return disk;
    }

    private static void write(File dir, String name, String text) throws Exception {
        Files.write(new File(dir, name).toPath(), (text + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    public void readsTheCountersOfAScsiDisk() throws Exception {
        assertArrayEquals(new long[]{8729, 7556, 7555},
                StorageManager.scsiIoCounters(disk(STAT_BEFORE, "0x1d84", "0x1d83")));
    }

    @Test
    public void stuckCardFromTheCarIsRecognised() throws Exception {
        assertTrue(StorageManager.failedBeforeReader(
                StorageManager.scsiIoCounters(disk(STAT_BEFORE, "0x1d84", "0x1d83")),
                StorageManager.scsiIoCounters(disk(STAT_AFTER, "0x1d84", "0x1d83"))));
    }

    @Test
    public void ioThatReachesTheReaderIsNotStuck() {
        long[] before = {100, 115, 115};
        assertFalse(StorageManager.failedBeforeReader(before, new long[]{102, 117, 117}));
        assertFalse(StorageManager.failedBeforeReader(before, new long[]{102, 116, 115}));  // sent, no answer
        assertFalse(StorageManager.failedBeforeReader(before, new long[]{102, 115, 117}));  // answers to earlier ones
        assertFalse(StorageManager.failedBeforeReader(before, new long[]{100, 115, 115}));  // no I/O at all
    }

    /** exFAT on a stuck card: every open fails at once and no I/O is counted at all. */
    @Test
    public void anIoErrorTheReaderNeverSawIsStuck() {
        long[] before = {8729, 7556, 7555};
        String eio = "open failed: EIO (I/O error)";
        assertFalse(StorageManager.failedBeforeReader(before, new long[]{8729, 7556, 7555}));
        assertTrue(StorageManager.refusedWithoutReader(eio, before, new long[]{8729, 7556, 7555}));
        assertFalse(StorageManager.refusedWithoutReader(eio, before, new long[]{8730, 7557, 7556}));  // the reader failed it
        assertFalse(StorageManager.refusedWithoutReader(eio, before, new long[]{8729, 7557, 7555}));  // still waiting for it
        assertFalse(StorageManager.refusedWithoutReader(eio, before, null));
        assertFalse(StorageManager.refusedWithoutReader(eio, null, before));
        // Read-only or no answer in time: the card may still be readable, or just slow.
        assertFalse(StorageManager.refusedWithoutReader("open failed: EROFS (Read-only file system)", before, before));
        assertFalse(StorageManager.refusedWithoutReader("no answer within 3 s", before, before));
        assertFalse(StorageManager.refusedWithoutReader(null, before, before));
    }

    @Test
    public void unknownCountersNeverMeanStuck() throws Exception {
        long[] io = {100, 115, 115};
        assertFalse(StorageManager.failedBeforeReader(null, io));
        assertFalse(StorageManager.failedBeforeReader(io, null));
        assertNull(StorageManager.scsiIoCounters(new File(tmp.getRoot(), "missing")));
        assertNull(StorageManager.scsiIoCounters(disk(STAT_BEFORE, "", "0x1d83")));
        File mmc = tmp.newFolder();  // no SCSI counters
        write(mmc, "stat", STAT_BEFORE);
        assertNull(StorageManager.scsiIoCounters(mmc));
    }

    @Test
    public void kernelThatHandlesMediaChangesKeepsTheRemount() throws Exception {
        File disk = disk(STAT_BEFORE, "0x1d84", "0x1d83");
        write(disk, "events", "media_change");
        assertNull(StorageManager.scsiIoCounters(disk));
    }

    @Test
    public void stuckCheckComesBeforeTheAlertAndTheRemounts() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int retest = src.indexOf("private void retestWriteFault(StorageType type)");
        int probe = src.indexOf("if (conclusive && ioBefore != null && probeSdStuck(f, sdRow[0], ioBefore)) return;", retest);
        int alert = src.indexOf("if (alert) notifyWriteFault(type, f);", retest);
        int remount = src.indexOf("requestWriteFaultRecovery(type, \"re-test\");", retest);
        assertTrue(retest > 0 && probe > retest && alert > probe && remount > alert);
        int pick = src.indexOf("String[] unreadable = pickUuidlessSdVolume(");
        int skip = src.indexOf("isSdStillStuck(sdIoCounters(unreadable[0]))", pick);
        int retry = src.indexOf("uuidlessSdVolume = volumeId;", pick);
        assertTrue(pick > 0 && skip > pick && retry > skip);
    }

    @Test
    public void everyRemountOfAnUnreadableCardIsMeasured() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int before = src.indexOf("long[] ioBefore = uuidlessSdVolume != null ? sdIoCounters(volumeId) : null;");
        int mount = src.indexOf("new String[]{\"sm\", \"mount\", volumeId}", before);
        int check = src.indexOf("checkSdStuck(volumeId, ioBefore);", mount);
        assertTrue(before > 0 && mount > before && check > mount);
        int recovery = src.indexOf("private void runWriteFaultRecovery(");
        int guard = src.indexOf("if (isSdStillStuck(ioBefore) || checkSdStuck(volumeId, ioBefore)) return;", recovery);
        int unmount = src.indexOf("new String[]{\"sm\", \"unmount\", volumeId}", recovery);
        assertTrue(recovery > 0 && guard > recovery && unmount > guard);
    }

    @Test
    public void stuckStateLastsWhileTheRequestCountIsFrozen() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        assertTrue(src.contains("sdStuckAtRequests = after[1];"));
        assertTrue(src.contains("return io != null && io[1] == sdStuckAtRequests;"));
    }

    @Test
    public void cardComingBackClearsTheStuckState() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int hook = src.indexOf("private void notifyIfVolumeCameOnline(");
        int clear = src.indexOf("sdStuckAtRequests = -1;", hook);
        assertTrue(hook > 0 && clear > hook && clear < src.indexOf("notifyRecordingsIndexOfStorageChange", hook));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
