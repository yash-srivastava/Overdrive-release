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

/** A reader that stops receiving SCSI requests needs a guarded parked USB power cycle. */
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
    public void stuckReaderRequestsGuardedUsbRecovery() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int retest = src.indexOf("private void retestWriteFault(StorageType type)");
        int probe = src.indexOf("if (conclusive && ioBefore != null && probeSdStuck(f, sdRow[0], ioBefore)) {", retest);
        int request = src.indexOf("requestWriteFaultRecovery(type, \"stuck-reader\");", probe);
        int recovery = src.indexOf("private void runWriteFaultRecovery(");
        int stuck = src.indexOf("stuckReader = sd", recovery);
        int preflight = src.indexOf("SdUsbRecoverySignal.prepareAndAwait(20_000L)", stuck);
        int unmount = src.indexOf("new String[]{\"sm\", \"unmount\", volumeId}", preflight);
        int reset = src.indexOf("SdUsbRecoverySignal.requestAndAwait(sdRecoveryToken, 20_000L)", unmount);
        int recoveryEnd = src.indexOf("private boolean mountSdAfterUsbRebindLocked", recovery);
        assertTrue(retest > 0 && probe > retest && request > probe);
        int earlyReturn = src.indexOf("return;", request);
        int alert = src.indexOf("if (alert) notifyWriteFault(type, f);", request);
        assertTrue(earlyReturn > request && alert > earlyReturn);
        assertTrue(stuck > recovery && preflight > stuck && unmount > preflight && reset > unmount);
        assertTrue(src.contains("!probeWired.get()"));
        assertTrue(src.contains("recordingActive.get()"));
        assertTrue(src.contains("activeTripFilePath != null"));
        assertTrue(src.contains("out.exitCode <= 0 || stuckReader"));
        assertFalse(src.substring(recovery, recoveryEnd).contains("surveillanceActive.get()"));
        int normalMount = src.indexOf("} else {\n                    back = mountPublicVolumeLocked(sd, volumeId, uuid);", reset);
        int rebindEnd = src.indexOf("private boolean commitMountedVolumeLocked", recoveryEnd);
        assertTrue(normalMount > reset && rebindEnd > recoveryEnd);
        assertFalse(src.substring(reset, normalMount).contains("mountPublicVolumeLocked"));
        assertFalse(src.substring(recoveryEnd, rebindEnd).contains("mountPublicVolumeLocked"));
        assertTrue(src.contains("only a head unit"));
        assertTrue(src.contains("restarting the head unit usually brings it back"));
    }

    @Test
    public void parkedUsbPowerCycleIsRestrictedToIdleDilink3() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(src.contains("android.os.Build.VERSION.SDK_INT == 29"));
        assertTrue(src.contains("inSentryMode"));
        assertTrue(src.contains("isKeepUsbPowerOnAccOff()"));
        assertTrue(src.contains("!isDilink4CameraMode()"));
        assertTrue(src.contains("!isDilink5CameraMode()"));
        assertTrue(src.contains("!isCameraPipelineActiveForSdRecovery()"));
        assertTrue(src.contains("camera_pipeline_active_lease"));
        assertTrue(src.contains("consumePrepareRequest()"));
        assertTrue(src.contains("preparedSdUsbRecoveryToken"));
        assertTrue(src.contains("isSdUsbRecoveryEligible(generation)"));
        assertTrue(src.contains("goToSleep"));
        assertTrue(src.contains("performSystemWakeUp()"));
    }

    @Test
    public void cameraPipelineLeaseCoversLegacyDiLink3() throws Exception {
        String camera = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        int heartbeat = camera.indexOf("public static void startCameraActiveHeartbeatIfNeeded()");
        int heartbeatEnd = camera.indexOf("public static void stopCameraActiveHeartbeat()", heartbeat);
        assertTrue(heartbeat > 0 && heartbeatEnd > heartbeat);
        String body = camera.substring(heartbeat, heartbeatEnd);
        assertTrue(body.contains("publishCameraPipelineLease()"));
        assertTrue(body.contains("clearCameraPipelineLease()"));
        assertFalse(body.contains("if (!isDilink4ModeActive()) return;"));
        assertTrue(camera.contains("ScratchRoot.path(\"camera_pipeline_active_lease\")"));

        String sentry = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        assertTrue(sentry.contains("isCameraPipelineActiveForSdRecovery()"));
        assertTrue(sentry.contains("CAMERA_PIPELINE_LEASE_PATH"));
    }

    @Test
    public void everyRemountOfAnUnreadableCardIsMeasured() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/storage/StorageManager.java");
        int before = src.indexOf("long[] ioBefore = uuidlessSdVolume != null ? sdIoCounters(volumeId) : null;");
        int mount = src.indexOf("new String[]{\"sm\", \"mount\", volumeId}", before);
        int check = src.indexOf("checkSdStuck(volumeId, ioBefore);", mount);
        assertTrue(before > 0 && mount > before && check > mount);
        int recovery = src.indexOf("private void runWriteFaultRecovery(");
        int stuck = src.indexOf("stuckReader = sd", recovery);
        int preflight = src.indexOf("prepareAndAwait(20_000L)", stuck);
        int unmount = src.indexOf("new String[]{\"sm\", \"unmount\", volumeId}", preflight);
        int reset = src.indexOf("requestAndAwait(sdRecoveryToken, 20_000L)", unmount);
        assertTrue(recovery > 0 && stuck > recovery && preflight > stuck
                && unmount > preflight && reset > unmount);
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
