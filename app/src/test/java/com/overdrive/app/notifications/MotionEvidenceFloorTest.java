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
 * The final-notification severity floor raises NOTICE to ALERT only for genuinely
 * unresolved motion or a trusted-HIGH close trigger, never over a classified actor
 * whose own severity is NOTICE.
 */
public class MotionEvidenceFloorTest {

    private static final String ENGINE =
            "app/src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java";

    @Test
    public void unresolvedMotionWithStrongTriggerIsFlooredToAlert() {
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 0, true, false));
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 0, true, true));
    }

    @Test
    public void classifiedNoticeActorIsNotPromotedByProximityTrigger() {
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 1, true, false));
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 3, true, false));
    }

    @Test
    public void trustedHighCloseTriggerStillFloorsOverClassifiedNoticeActor() {
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(NOTICE, 2, true, true));
    }

    @Test
    public void noStrongTriggerNeverFloors() {
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 0, false, false));
        assertEquals(NOTICE, NotificationGate.applyMotionEvidenceFloor(NOTICE, 1, false, false));
    }

    @Test
    public void floorNeverLowersASeverity() {
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(ALERT, 0, false, false));
        assertEquals(ALERT, NotificationGate.applyMotionEvidenceFloor(ALERT, 1, true, true));
        assertEquals(CRITICAL, NotificationGate.applyMotionEvidenceFloor(CRITICAL, 0, true, true));
        assertEquals(CRITICAL, NotificationGate.applyMotionEvidenceFloor(CRITICAL, 2, false, false));
    }

    @Test
    public void pushAndTelegramPathsShareTheHelper() throws IOException {
        String src = readEngine();
        assertFalse("inline floor must not return",
                src.contains("peakSev == Actor.Severity.NOTICE && eventTriggerWasStrongThreat"));
        assertTrue(src.contains("applyMotionEvidenceFloor(\"publishMotionFinal\""));
        assertTrue(src.contains("applyMotionEvidenceFloor(\"sendFinalTelegramNotification\""));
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
