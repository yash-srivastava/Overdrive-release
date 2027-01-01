package com.overdrive.app.daemon;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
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
                "if (!withinWindow) startLogged = false;",
                "withinWindow && !currentlyActive && !safeZoneSuppressed",
                "if (!startLogged) {", "log(\"SCHEDULE: Time window started", "startLogged = true;",
                "heldUnlocked = armInsideScheduleWindow(", "wasHeldUnlocked);");
        ordered(body(daemon, "private static boolean armInsideScheduleWindow(long transitionGeneration, boolean wasHeldUnlocked) {"),
                "boolean lockMode = !\"power\".equals(",
                "if (lockMode && doorLockGateGeneration != transitionGeneration) {",
                "registerDoorLockListenerAndArmOnLock(transitionGeneration);", "return false;",
                "if (lockMode && Boolean.FALSE.equals(lastLockReading)) {", "if (!wasHeldUnlocked) log(", "return true;",
                "doorLockListenerArmed = enableSurveillanceForAccGeneration(",
                "&& isAccTransitionCurrent(transitionGeneration, true)", "&& isSentryRunning();",
                "startAccOnDisarmWatchdog(transitionGeneration);");
        ordered(body(daemon, "private static void registerDoorLockListenerAndArmOnLock(long transitionGeneration) {"),
                "lastLockReading = null;", "doorLockGateGeneration = transitionGeneration;");
        ordered(body(daemon, "private static void cleanupDoorLockGate() {"),
                "lastLockReading = null;", "doorLockGateGeneration = 0L;");
    }

    @Test
    public void sentryTurnedOnByRequestOutsideTheHoursIsNotStopped() throws Exception {
        String daemon = daemon();
        ordered(body(daemon, "public static void enableSurveillanceOnRequest() {"),
                "isOutsideSentryHours()) requestedOutsideHoursGeneration = generation;", "enableSurveillance();");
        ordered(body(daemon, "private static void startScheduleChecker(long transitionGeneration) {"),
                "if (!withinWindow && currentlyActive",
                "&& requestedOutsideHoursGeneration != transitionGeneration) {", "disableSurveillance();",
                "withinWindow && !currentlyActive && !safeZoneSuppressed",
                "requestedOutsideHoursGeneration = 0L;", "armInsideScheduleWindow(");
        ordered(body(daemon, "public static void disableSurveillance() {"), "requestedOutsideHoursGeneration = 0L;");
        // Every way to turn it on by request: app and automations, Telegram, TCP.
        ordered(body(source("server/SurveillanceApiHandler.java"), "public static boolean turnOnSentry() {"),
                "CameraDaemon.enableSurveillanceOnRequest();");
        assertEquals(1, count(source("server/SurveillanceIpcServer.java"), "CameraDaemon.enableSurveillanceOnRequest();"));
        assertEquals(1, count(source("server/TcpCommandServer.java"), "CameraDaemon.enableSurveillanceOnRequest();"));
    }

    @Test
    public void lockingTheCarOutsideTheHoursArmsNothing() throws Exception {
        String daemon = daemon();
        int apply = daemon.indexOf("private static void applyLockEvent(");
        ordered(daemon.substring(apply, daemon.indexOf("private static void attachCloudLockSource(", apply)),
                "lastLockReading = locked;", "if (doorLockListenerArmed) return;",
                "if (isOutsideSentryHours()) {", "doorLockListenerArmed = requestedOutsideHoursGeneration == transitionGeneration",
                "&& isAccTransitionCurrent(transitionGeneration, true)", "&& isSentryRunning();", "return;",
                "if (lockEdge) {", "ParkingHooks.onLockWhileParked();", "}",
                "boolean enabled = enableSurveillanceForAccGeneration(", "doorLockListenerArmed = enabled",
                "&& isAccTransitionCurrent(transitionGeneration, true)", "&& isSentryRunning();",
                "boolean watchingLockedCar = Boolean.TRUE.equals(previousReading) && isSentryRunning();",
                "if (!doorLockListenerArmed && !watchingLockedCar) return;", "if (\"power\".equals(", "disableSurveillance();");
        assertTrue(body(daemon, "private static boolean isOutsideSentryHours() {")
                .contains("return schedule != null && schedule.isEnabled() && !schedule.isActiveNow();"));
    }

    @Test
    public void aLockThatIsNoLongerReadableDoesNotHoldTheCheckerBack() throws Exception {
        ordered(body(daemon(), "private static void armDiLink5UnreadableLockFallback(long transitionGeneration) {"),
                "if (Boolean.FALSE.equals(lastLockReading)) lastLockReading = null;", "!schedule.isActiveNow()", "return;");
    }

    @Test
    public void armedMeansRunningAndARefusedStartIsTriedAgain() throws Exception {
        String daemon = daemon();
        ordered(body(daemon, "private static boolean isSentryRunning() {"),
                "!safeZoneSuppressed", "pipeline.isRunning()", "pipeline.isSurveillanceMode()");
        ordered(body(daemon, "private static void startScheduleChecker(long transitionGeneration) {"),
                "if (schedule == null || !schedule.isEnabled()) {", "selfHealSentry(transitionGeneration);", "continue;");
        ordered(body(daemon, "private static void selfHealSentry(long transitionGeneration) {"),
                "synchronized (CameraDaemon.class) {",
                "(doorLockListenerArmed || Boolean.TRUE.equals(lastLockReading))", "&& !safeZoneSuppressed;",
                "if (!intendWatching || isSentryRunning()", "return;",
                "enableSurveillanceForAccGeneration(", "&& isSentryRunning()", "doorLockListenerArmed = true;");
        ordered(body(daemon, "private static boolean enableSurveillanceForAccGeneration("),
                "pipeline.enableSurveillance();", "if (!pipeline.isSurveillanceMode()) return true;",
                "TimelineJournal.surveillanceOn();");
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
        return source("daemon/CameraDaemon.java");
    }

    private static String source(String file) throws Exception {
        Path path = Paths.get("src/main/java/com/overdrive/app", file);
        if (!Files.isRegularFile(path)) path = Paths.get("app").resolve(path);
        return withoutComments(new String(Files.readAllBytes(path), StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }
}
