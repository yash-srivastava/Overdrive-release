package com.overdrive.app.daemon;

import static com.overdrive.app.config.SourceTextForTest.body;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** A car parked before its Sentry hours must arm when they begin: CameraDaemon is Android-bound, so its steps are checked in the source. */
public class ScheduleWindowArmContractTest {

    @Test
    public void parkingOutsideTheHoursStartsTheChecker() throws Exception {
        String daemon = daemon();
        int suppressed = daemon.indexOf("log(\"SCHEDULE: Surveillance suppressed on ACC OFF");
        assertTrue(suppressed > 0);
        ordered(daemon.substring(suppressed, daemon.indexOf("Runnable startSentryPipeline = () -> {", suppressed)),
                "\"schedule suppression commit\")", "return;",
                "startScheduleChecker(transitionGeneration);", "return;");
    }

    @Test
    public void theOpeningWindowHonoursTheArmMode() throws Exception {
        String daemon = daemon();
        ordered(body(daemon, "private static void startScheduleChecker(long transitionGeneration) {"),
                "withinWindow && !currentlyActive && !safeZoneSuppressed",
                "armInsideScheduleWindow(transitionGeneration);");
        ordered(body(daemon, "private static void armInsideScheduleWindow(long transitionGeneration) {"),
                "boolean lockMode = !\"power\".equals(",
                "if (lockMode && doorLockGateGeneration != transitionGeneration) {",
                "registerDoorLockListenerAndArmOnLock(transitionGeneration);", "return;",
                "if (lockMode && Boolean.FALSE.equals(lastLockReading)) {", "return;",
                "enableSurveillanceForAccGeneration(",
                "doorLockListenerArmed = true;",
                "startAccOnDisarmWatchdog(transitionGeneration);");
        ordered(body(daemon, "private static void registerDoorLockListenerAndArmOnLock(long transitionGeneration) {"),
                "lastLockReading = null;", "doorLockGateGeneration = transitionGeneration;");
        ordered(body(daemon, "private static void cleanupDoorLockGate() {"),
                "lastLockReading = null;", "doorLockGateGeneration = 0L;");
    }

    @Test
    public void lockingTheCarOutsideTheHoursArmsNothing() throws Exception {
        String daemon = daemon();
        int apply = daemon.indexOf("private static void applyLockEvent(");
        ordered(daemon.substring(apply, daemon.indexOf("private static void attachCloudLockSource(", apply)),
                "lastLockReading = locked;", "if (doorLockListenerArmed) return;",
                "if (isOutsideSentryHours()) {", "return;", "enableSurveillanceForAccGeneration(",
                "if (!doorLockListenerArmed) return;", "if (\"power\".equals(", "disableSurveillance();");
        assertTrue(body(daemon, "private static boolean isOutsideSentryHours() {")
                .contains("return schedule != null && schedule.isEnabled() && !schedule.isActiveNow();"));
    }

    @Test
    public void aLockThatIsNoLongerReadableDoesNotHoldTheCheckerBack() throws Exception {
        ordered(body(daemon(), "private static void armDiLink5UnreadableLockFallback(long transitionGeneration) {"),
                "lastLockReading = null;", "!schedule.isActiveNow()", "return;");
    }

    private static void ordered(String text, String... parts) {
        int at = -1;
        for (String part : parts) {
            int next = text.indexOf(part, at + 1);
            assertTrue("missing or out of order: " + part, next > at);
            at = next;
        }
    }

    private static String daemon() throws Exception {
        Path path = Paths.get("src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        if (!Files.isRegularFile(path)) path = Paths.get("app").resolve(path);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
