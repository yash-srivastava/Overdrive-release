package com.overdrive.app.recording;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * #1802, #2898: drive recording starts in R only on a camera that is already open, and a start
 * that is no longer wanted stops early.
 */
public class ReverseGearRecordingStartTest {

    private static final String RMM =
            "app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java";

    @Test
    public void rStartsOnlyOnACameraThatIsAlreadyOpen() {
        int[] drivingGearsButR = {RecordingModeManager.GEAR_D, RecordingModeManager.GEAR_N,
                RecordingModeManager.GEAR_S, RecordingModeManager.GEAR_M};
        for (boolean open : new boolean[] {false, true}) {
            for (int gear : drivingGearsButR) {
                assertTrue(RecordingModeManager.startsDriveRecording(gear, open));
            }
            assertFalse(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_P, open));
        }
        assertTrue(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_R, true));
        // A closed camera in R waits for the next driving gear.
        assertFalse(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_R, false));
        // A recording already running continues through R.
        assertTrue(RecordingModeManager.isDrivingGear(RecordingModeManager.GEAR_R));
    }

    @Test
    public void everyStartPathUsesTheStartGear() throws Exception {
        String rmm = flat(read(RMM));
        String open = "pipeline.isRunning()";
        // Gear change, setMode, user re-select, periodic retry, boot and the warmup worker.
        assertTrue(rmm.contains(
                "if (startsDriveRecording(gear, " + open + ") && accIsOn && !modeActive) {"));
        assertTrue(rmm.contains("shouldActivate = startsDriveRecording(currentGear, " + open + ");"));
        assertTrue(rmm.contains(
                "shouldActivateReselect = startsDriveRecording(currentGear, " + open + ");"));
        assertTrue(rmm.contains(
                "(currentMode == Mode.DRIVE_MODE && startsDriveRecording(currentGear, " + open + "))"));
        assertTrue(rmm.contains(
                "targetMode == Mode.DRIVE_MODE && startsDriveRecording(gearNow, " + open + ")"));
        assertTrue(rmm.contains("&& !startsDriveRecording(currentGear, " + open + "))) {"));
        assertTrue(rmm.contains("|| startsDriveRecording(currentGear, false));"));
        assertTrue(rmm.contains("boolean cameraOpen = " + open + "; if (mode == Mode.DRIVE_MODE"
                + " && !startsDriveRecording(gearNow, cameraOpen)) {"));
        // A switch to drive recording keeps the camera up only for a start that will come.
        assertTrue(rmm.contains(
                "case DRIVE_MODE: return startsDriveRecording(currentGear, " + open + ");"));
        // Stopping still uses isDrivingGear, so D -> R keeps a running recording.
        assertTrue(rmm.contains("boolean nowDriving = isDrivingGear(gear);"));
        assertTrue(rmm.contains("} else if (!nowDriving && (wasDriving || modeActive)) {"));
    }

    @Test
    public void coldOpenInRNeverReachesTheReverseWaitOrTheWarmup() throws Exception {
        String worker = between(read(RMM), "private void activateModeWithWarmup(final Mode mode,"
                + " final String reason, final boolean force) {", "// 8s gives");
        int cold = worker.indexOf("if (!pipeline.isRunning()) {");
        int closedCamera = worker.indexOf("|| startsDriveRecording(currentGear, false));", cold);
        int skip = worker.indexOf("if (!stillRequired.getAsBoolean()) {", closedCamera);
        int stop = worker.indexOf("return;", skip);
        int reverseWait = worker.indexOf("ReverseViewCameraGate.awaitLeaveReverse(");
        int warmup = worker.indexOf("avcWarmup.warmupAndWait(stillRequired)");
        assertTrue(cold > 0 && closedCamera > cold && skip > closedCamera);
        assertTrue(stop > skip && reverseWait > stop && warmup > reverseWait);
    }

    @Test
    public void dashcamMirrorInRWaitsForAnOpenCameraOrTheNextGear() throws Exception {
        String rmm = read(RMM);
        String drive = between(between(rmm, "private void activateModeBody(",
                "private void deactivateMode("), "case DRIVE_MODE:", "case PROXIMITY_GUARD:");
        int record = drive.indexOf("pipeline.startRecording();");
        int gate = drive.indexOf(
                "if (currentGear != GEAR_R || OemDashcamMirror.isDashcamCameraOpen()) {", record);
        assertTrue(record > 0 && gate > record);
        assertTrue(drive.indexOf("OemDashcamMirror.onPanoRecordingStarted();") > gate);
        // A drive start in R keeps the open camera: no FPS restart there.
        assertTrue(rmm.contains("boolean keepCameraInReverse = mode == Mode.DRIVE_MODE"
                + " && currentGear == GEAR_R;"));
        assertTrue(rmm.contains("&& !keepCameraInReverse) {"));

        String gear = flat(between(rmm, "private void onGearChangedLocked(int gear) {",
                "public boolean isAccOn() {"));
        assertTrue(gear.contains("dashcamAfterReverse = previousGear == GEAR_R && nowDriving"
                + " && (modeActive || activatingCameraOwner);"));
        assertTrue(gear.contains(
                "if (dashcamAfterReverse) { OemDashcamMirror.onReverseEnded(); }"));

        String mirror = flat(read(
                "app/src/main/java/com/overdrive/app/recording/OemDashcamMirror.java"));
        assertTrue(mirror.contains("return oem != null && oem.isRunning();"));
        assertTrue(mirror.contains(
                "if (oem == null || !oem.isRecording()) onPanoRecordingStarted();"));
    }

    @Test
    public void startStepsReCheckThatTheModeIsStillWanted() throws Exception {
        String rmm = read(RMM);
        String wanted = between(rmm, "private boolean activationStillWanted(",
                "private void abandonActivation(");
        assertTrue(wanted.contains("CameraDaemon.isCameraStartEpochCurrent(cameraStartEpoch)"));
        assertTrue(wanted.contains("&& accIsOn"));
        assertTrue(wanted.contains("&& currentMode == mode"));
        assertTrue(wanted.contains("startsDriveRecording(currentGear, cameraOpen)"));

        String body = between(rmm, "private void activateModeBody(", "private void deactivateMode(");
        assertStartChecked(between(body, "case CONTINUOUS:", "case DRIVE_MODE:"),
                "pipeline.startRecording();");
        assertStartChecked(between(body, "case DRIVE_MODE:", "case PROXIMITY_GUARD:"),
                "pipeline.startRecording();");
        assertStartChecked(body.substring(body.indexOf("case PROXIMITY_GUARD:")),
                "proximityController.start();");

        String abandon = between(rmm, "private void abandonActivation(", "private void activateModeBody(");
        int release = abandon.indexOf("activatingCameraOwner = false;");
        assertTrue(release > 0);
        assertTrue(abandon.indexOf("deactivateMode(mode);") > release);
        assertTrue(abandon.indexOf("reconcileCameraProfile();") > release);
    }

    @Test
    public void releasingStopSkipsTheDiscardedDashcamRecalc() throws Exception {
        String stop = between(read(RMM), "private void deactivateMode(", "private boolean bsKeepWarmActive()");
        for (String branch : new String[] {
                between(stop, "case CONTINUOUS:", "case DRIVE_MODE:"),
                between(stop, "case DRIVE_MODE:", "case PROXIMITY_GUARD:")}) {
            int releases = branch.indexOf("if (releasesCameras) {");
            int stopPipeline = branch.indexOf("pipeline.stop();", releases);
            int otherwise = branch.indexOf("} else {", stopPipeline);
            int mirror = branch.indexOf("OemDashcamMirror.onPanoRecordingStopped();");
            assertTrue(releases > branch.indexOf("pipeline.stopRecording();"));
            assertTrue(stopPipeline > releases && otherwise > stopPipeline);
            assertTrue(mirror > otherwise);
            assertTrue(branch.indexOf("OemDashcamMirror.onPanoRecordingStopped();", mirror + 1) < 0);
        }
    }

    @Test
    public void statusPillsDoNotFlagRAsAFault() throws Exception {
        // the pill's rules (over other apps and on OverDrive's home) live in StatusPillModel
        String overlay = read("app/src/main/java/com/overdrive/app/overlay/StatusPillModel.java");
        assertTrue(overlay.contains(
                "return isDrivingGear(gear) && !\"R\".equals(gear);"));
        String web = read("app/src/main/assets/web/shared/recording.js");
        assertTrue(web.contains(
                "var driving = (gear === 'D' || gear === 'S' || gear === 'M' || gear === 'N');"));
    }

    private static void assertStartChecked(String branch, String firstOwnerStep) {
        // Before the open the camera is closed; after it, only a camera open before this start
        // lets R through.
        int before = branch.indexOf("activationStillWanted(mode, cameraStartEpoch, false)");
        int start = branch.indexOf("pipeline.start(false, cameraStartEpoch);");
        int after = branch.indexOf(
                "activationStillWanted(mode, cameraStartEpoch, !startedPipeline)", start);
        int owner = branch.indexOf(firstOwnerStep);
        int keepAlive = branch.indexOf("CameraDaemon.startAvcKeepAliveIfNeeded();");
        assertTrue(branch, before > 0 && start > before);
        assertTrue(branch, after > start && owner > after && keepAlive > owner);
    }

    private static String between(String source, String start, String end) {
        int a = source.indexOf(start);
        assertTrue("missing " + start, a >= 0);
        int b = source.indexOf(end, a + start.length());
        assertTrue("missing " + end, b > a);
        return source.substring(a, b);
    }

    private static String flat(String source) {
        return source.replaceAll("\\s+", " ");
    }

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
