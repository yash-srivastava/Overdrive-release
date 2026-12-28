package com.overdrive.app.daemon;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** How a nearly empty 12 V battery ends a park: the daemons are Android-bound, so their steps are checked in the source. */
public class NearlyEmpty12vStopContractTest {
    private static final String SRC = "app/src/main/java/com/overdrive/app/";

    @Test
    public void theDriverIsToldBeforeTheParkIsLatched() throws Exception {
        String end = body(read("daemon/AccSentryDaemon.java"), "private static boolean endParkForNearlyEmpty12v(String why) {");
        ordered(end, "if (!latestSentryTransition.keepAwakeEnabled()) return true;",
                "SocCutoffMonitor.isOff()",
                "boolean told = com.overdrive.app.power.PowerNotice.send(",
                "KIND_LOW_12V_STOP, why)",
                "if (!com.overdrive.app.ui.model.ParkedShutdown.isSocCutoffLatched()) {",
                "if (told) android.os.SystemClock.sleep(LOW_12V_NOTICE_MS);",
                // Switched on while the notice went out: a latch now would follow the car into the drive.
                "if (!latestSentryTransition.keepAwakeEnabled()) return true;",
                "if (!com.overdrive.app.power.SocCutoffMonitor.latchForThisPark()) return false;",
                "TimelineJournal.note(\"power\", \"stopped\", \"lv_low\", null)",
                // Untold, it is asked again: a camera daemon that is running has to hear of it.
                "return told;");
        // It never kills or puts to sleep anything itself: the camera daemon first closes what it is writing.
        for (String forbidden : new String[] {"exit(", "pkill", "goToSleep", "execShell"}) assertFalse(forbidden, end.contains(forbidden));
        assertTrue(read("daemon/AccSentryDaemon.java").contains("AccSentryDaemon::endParkForNearlyEmpty12v"));
    }

    @Test
    public void onlyALatchedParkIsEndedByTheNotice() throws Exception {
        String ipc = read("server/SurveillanceIpcServer.java");
        String notice = ipc.substring(ipc.indexOf("case \"POWER_NOTICE\": {"), ipc.indexOf("case \"STATUS\": {"));
        ordered(notice, ".publish(", "if (com.overdrive.app.power.PowerNotice.KIND_LOW_12V_STOP.equals(kind)) {",
                "CameraDaemon.endParkOnceLatched();", "response.put(\"success\", true);");
        assertEquals(1, notice.split("endParkOnceLatched", -1).length - 1);
        // The older low-battery stop sends the same notice but latches nothing: it only pauses Sentry.
        ordered(body(read("daemon/CameraDaemon.java"), "public static void endParkOnceLatched() {"),
                "< until) {", "if (!com.overdrive.app.ui.model.ParkedShutdown.isSocCutoffLatched()) continue;",
                "reconcileOperatingModeForCurrentAccState();", "return;", "end.start();");
    }

    private static void ordered(String text, String... parts) {
        int at = -1;
        for (String part : parts) {
            int next = text.indexOf(part, at + 1);
            assertTrue("missing or out of order: " + part, next > at);
            at = next;
        }
    }

    private static String read(String file) throws Exception {
        for (Path p = Paths.get("").toAbsolutePath(); p != null; p = p.getParent()) {
            Path f = p.resolve(SRC + file);
            if (Files.isRegularFile(f)) return withoutComments(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        }
        throw new AssertionError(file);
    }
}
