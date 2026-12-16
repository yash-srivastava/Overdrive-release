package com.overdrive.app.notifications;

import static com.overdrive.app.surveillance.Actor.Severity.ALERT;
import static com.overdrive.app.surveillance.Actor.Severity.CRITICAL;
import static com.overdrive.app.surveillance.Actor.Severity.NOTICE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * The final-notification severity floor raises NOTICE to ALERT only for unresolved
 * motion or a confirmed person on the trigger camera, or a trusted-HIGH close trigger,
 * never over a classified vehicle whose own severity is NOTICE.
 */
public class MotionEvidenceFloorTest {

    private static final String ENGINE =
            "app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java";

    // args: (severity, triggerCamActors, triggerCamPerson, strongThreat, trustedHighClose)

    @Test
    public void unresolvedMotionWithStrongTriggerIsFlooredToAlert() {
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 0, false, true, false));
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 0, false, true, true));
    }

    @Test
    public void classifiedVehicleOnTriggerCameraIsNotPromotedByProximityTrigger() {
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 1, false, true, false));
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 3, false, true, false));
    }

    @Test
    public void confirmedPersonOnTriggerCameraKeepsTheFloor() {
        // Person walking straight at the car and stopping at MID: the actor reads
        // STABLE (NOTICE) while the trigger read approaching.
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 1, true, true, false));
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 2, true, true, false));
    }

    @Test
    public void personWithoutStrongTriggerIsNotFloored() {
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 1, true, false, false));
    }

    @Test
    public void trustedHighCloseTriggerStillFloorsOverClassifiedNoticeActor() {
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 2, false, true, true));
    }

    @Test
    public void noStrongTriggerNeverFloors() {
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 0, false, false, false));
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 1, false, false, false));
    }

    @Test
    public void floorNeverLowersASeverity() {
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(ALERT, 0, false, false, false));
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(ALERT, 1, true, true, true));
        assertEquals(CRITICAL, NotificationGate.applyMotionEvidenceFloor(CRITICAL, 0, false, true, true));
        assertEquals(CRITICAL, NotificationGate.applyMotionEvidenceFloor(CRITICAL, 2, true, false, false));
    }

    @Test
    public void onlyActorsSeenOnTheTriggerCameraCount() {
        final int front = 1, right = 2, rear = 4;
        // Trigger on the front camera: a pedestrian on the rear camera does not count.
        assertFalse(NotificationGate.seenOnTriggerCamera(rear, front));
        assertTrue(NotificationGate.seenOnTriggerCamera(front | rear, front));
        // Triggers latched on two cameras: an actor on either one counts.
        assertTrue(NotificationGate.seenOnTriggerCamera(right, front | right));
        // Nothing latched: nothing counts, so unresolved motion floors.
        assertFalse(NotificationGate.seenOnTriggerCamera(front, 0));
    }

    @Test
    public void pushAndTelegramPathsShareTheHelper() throws IOException {
        String src = readEngine();
        assertFalse("inline floor must not return",
                src.contains("peakSev == Actor.Severity.NOTICE && eventTriggerWasStrongThreat"));
        assertTrue(src.contains("applyMotionEvidenceFloor(\"publishMotionFinal\", peakSev, sceneryIds)"));
        assertTrue(src.contains("applyMotionEvidenceFloor(\"sendFinalTelegramNotification\", peakSev, sceneryIds)"));
        // trigger camera is latched with the flags and reset per event
        assertTrue(src.contains("if (bestQ >= 0) eventTriggerQuadMask |= 1 << bestQ;"));
        assertTrue(src.contains("eventTriggerQuadMask = 0;"));
        // floor evidence is latched while actors are observed, reset per event, and read once per path
        assertTrue(src.contains("triggerCameraEvidence.observe(a);"));
        assertTrue(src.contains("triggerCameraEvidence.clear();"));
        assertEquals(1, src.split("triggerCameraEvidence\\.actors\\(eventTriggerQuadMask, sceneryIds\\)", -1).length - 1);
        assertFalse("the counters must not read the live snapshot any more",
                src.contains("seenOnTriggerCamera(a.cameraMask, eventTriggerQuadMask)"));
    }

    private static String readEngine() throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(ENGINE);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(ENGINE.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new IOException("SurveillanceEngineGpu.java not found from " + System.getProperty("user.dir"));
    }
}
