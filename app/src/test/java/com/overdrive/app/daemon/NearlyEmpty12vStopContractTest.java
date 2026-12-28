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
    public void theParkIsLatchedBeforeAnyoneIsTold() throws Exception {
        String end = body(read("daemon/AccSentryDaemon.java"), "private static boolean endParkForNearlyEmpty12v(String why) {");
        ordered(end, "if (!latestSentryTransition.keepAwakeEnabled()) return true;",
                "SocCutoffMonitor.isOff()",
                "if (!com.overdrive.app.ui.model.ParkedShutdown.isSocCutoffLatched()) {",
                "if (!com.overdrive.app.power.SocCutoffMonitor.latchForThisPark()) return false;",
                "TimelineJournal.note(\"power\", \"stopped\", \"lv_low\", null)",
                "return com.overdrive.app.power.PowerNotice.send(",
                "KIND_LOW_12V_STOP, why)");
        // It never kills or puts to sleep anything itself: the camera daemon first closes what it is writing.
        for (String forbidden : new String[] {"exit(", "pkill", "goToSleep", "execShell"}) assertFalse(forbidden, end.contains(forbidden));
        assertTrue(read("daemon/AccSentryDaemon.java").contains("AccSentryDaemon::endParkForNearlyEmpty12v"));
    }

    @Test
    public void onlyALatchedParkIsEndedByTheNotice() throws Exception {
        String ipc = read("server/SurveillanceIpcServer.java");
        String notice = ipc.substring(ipc.indexOf("case \"POWER_NOTICE\": {"), ipc.indexOf("case \"STATUS\": {"));
        ordered(notice, ".publish(", "KIND_LOW_12V_STOP.equals(kind)", "&& com.overdrive.app.ui.model.ParkedShutdown.isSocCutoffLatched()) {",
                "CameraDaemon.endLatchedPark();", "response.put(\"success\", true);");
        assertEquals("the older low-battery stop only pauses Sentry", 1, notice.split("endLatchedPark", -1).length - 1);
        ordered(body(read("daemon/CameraDaemon.java"), "public static void endLatchedPark() {"),
                "Thread.sleep(LATCHED_PARK_NOTICE_MS);", "reconcileOperatingModeForCurrentAccState();", "end.start();");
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
