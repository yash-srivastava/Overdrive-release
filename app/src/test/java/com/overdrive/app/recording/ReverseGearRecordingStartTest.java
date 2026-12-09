package com.overdrive.app.recording;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** #1802: drive recording never starts in R, and a start that is no longer wanted stops early. */
public class ReverseGearRecordingStartTest {

    private static final String RMM =
            "app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java";

    @Test
    public void rStartsNothingButKeepsARunningRecording() {
        assertTrue(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_D));
        assertTrue(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_N));
        assertTrue(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_S));
        assertTrue(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_M));
        assertFalse(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_R));
        assertFalse(RecordingModeManager.startsDriveRecording(RecordingModeManager.GEAR_P));
        // A recording already running continues through R.
        assertTrue(RecordingModeManager.isDrivingGear(RecordingModeManager.GEAR_R));
    }

    @Test
    public void everyStartPathUsesTheStartGear() throws Exception {
        String rmm = read(RMM);
        // Gear change, setMode, user re-select, periodic retry, boot and the warmup worker.
        assertTrue(rmm.contains("if (startsDriveRecording(gear) && accIsOn && !modeActive) {"));
        assertTrue(rmm.contains("shouldActivate = startsDriveRecording(currentGear);"));
        assertTrue(rmm.contains("shouldActivateReselect = startsDriveRecording(currentGear);"));
        assertTrue(rmm.contains(
                "(currentMode == Mode.DRIVE_MODE && startsDriveRecording(currentGear))"));
        assertTrue(rmm.contains(
                "targetMode == Mode.DRIVE_MODE && startsDriveRecording(gearNow)"));
        assertTrue(rmm.contains("&& !startsDriveRecording(currentGear))) {"));
        assertTrue(rmm.contains("|| startsDriveRecording(currentGear));"));
        assertTrue(rmm.contains("if (mode == Mode.DRIVE_MODE && !startsDriveRecording(gearNow)) {"));
        // A switch to drive recording in R doesn't keep the camera up for a start that won't come.
        assertTrue(rmm.contains("case DRIVE_MODE:      return startsDriveRecording(currentGear);"));
        // Stopping still uses isDrivingGear, so D -> R keeps a running recording.
        assertTrue(rmm.contains("boolean nowDriving = isDrivingGear(gear);"));
        assertTrue(rmm.contains("} else if (!nowDriving && (wasDriving || modeActive)) {"));
    }

    @Test
    public void startStepsReCheckThatTheModeIsStillWanted() throws Exception {
        String rmm = read(RMM);
        String wanted = between(rmm, "private boolean activationStillWanted(",
                "private void abandonActivation(");
        assertTrue(wanted.contains("CameraDaemon.isCameraStartEpochCurrent(cameraStartEpoch)"));
        assertTrue(wanted.contains("&& accIsOn"));
        assertTrue(wanted.contains("&& currentMode == mode"));
        assertTrue(wanted.contains("startsDriveRecording(currentGear)"));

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
        int before = branch.indexOf("activationStillWanted(mode, cameraStartEpoch)");
        int start = branch.indexOf("pipeline.start(false, cameraStartEpoch);");
        int after = branch.indexOf("activationStillWanted(mode, cameraStartEpoch)", start);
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

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
