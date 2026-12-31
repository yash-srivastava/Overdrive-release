package com.overdrive.app.byd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** Guards how camp mode is wired to the car: when it runs, and what the V2L switch tells it. */
public class CampModeWiringTest {

    private static final String ENGINE = "app/src/main/java/com/overdrive/app/byd/CampMode.java";
    private static final String V2L = "app/src/main/java/com/overdrive/app/server/V2lApiHandler.java";

    @Test
    public void theV2lSwitchTellsCampModeOnlyAfterTheCommandRan() throws Exception {
        String handler = read(V2L);

        int routed = handler.indexOf("execute(new V2lCommand(start))");
        int told = handler.indexOf("CampMode.onV2lCommand(start,");
        assertTrue(routed > 0);
        assertTrue("camp mode hears of a stop only once it has run", told > routed);
        assertFalse(handler.contains("CampMode.noteUserStop"));
    }

    @Test
    public void aV2lCommandDoesNothingToCampModeWhileItIsOff() throws Exception {
        String method = method(read(ENGINE), "public static void onV2lCommand(",
                "private static boolean needed()");

        assertTrue(method.contains("CampModePolicy.ownerStopped(enabled, start, accepted)"));
        assertTrue(method.contains("if (enabled) wake("));
    }

    @Test
    public void noLoopRunsUntilCampModeIsSwitchedOnOrHasSomethingToPutBack() throws Exception {
        String engine = read(ENGINE);
        String start = method(engine, "public static synchronized void start(",
                "public static void onAccEdge(");
        String wake = method(engine, "private static void wake(",
                "private static synchronized ScheduledExecutorService loop()");

        assertTrue(start.contains("if (!carryOn && !settings().enabled) return;"));
        assertTrue("something still switched off is put right at once",
                start.contains("schedule(carryOn ? 0L : FIRST_PASS_MS);"));
        assertTrue(wake.contains("if (!needed()) return;"));
        // each pass books the next as the rules ask; nothing ticks on a fixed timer
        assertFalse(engine.contains("scheduleWithFixedDelay(CampMode::pass"));
        assertTrue(engine.contains("afterPass(next);"));
    }

    @Test
    public void theParkWatchRestsWithTheCarOffAndFailsOpen() throws Exception {
        String watch = method(read(ENGINE), "static void watchPark()",
                "static CampModePolicy policy()");

        assertTrue(watch.contains("DrivingSafetyGuard.isAccConfirmedOff()) return;"));
        int caught = watch.indexOf("catch (Throwable t)");
        assertTrue(caught > 0);
        assertTrue("a Park check that throws still runs the pass",
                watch.lastIndexOf("pass();") > caught);
    }

    @Test
    public void theParkWatchBacksOffWhileParkStaysUnconfirmed() throws Exception {
        String engine = read(ENGINE);
        String watch = method(engine, "static void watchPark()", "static CampModePolicy policy()");
        String after = method(engine, "private static synchronized void afterPass(",
                "public static void noteUserStop()");

        int parked = watch.indexOf("if (reason == null) {");
        assertTrue(parked > 0);
        assertTrue("Park confirmed again starts over",
                watch.indexOf("watchPasses = 0;", parked) > parked);
        int waits = watch.indexOf("CampModePolicy.parkWatchWaitMs(watchPasses, PARK_WATCH_MS)");
        assertTrue(waits > 0);
        assertTrue("the wait is looked at before the pass", watch.lastIndexOf("pass();") > waits);
        assertTrue("a watch that starts again starts over",
                after.indexOf("watchPasses = 0;") < after.indexOf("scheduleWithFixedDelay("));
        assertTrue(after.contains("watchPasses = 0;"));
    }

    @Test
    public void theSocketBatteryAlertReadsAFreshCharge() throws Exception {
        String soc = method(read(ENGINE), "public Double socPercent()",
                "public Double auxVolts()");

        assertTrue(soc.contains("socFrom(carStatus())"));
        assertFalse("a reading kept forever never shows the battery falling",
                soc.contains("cachedCar"));
    }

    @Test
    public void aHiddenServiceVisitIsReadEachPassAndWakesTheLoopWhenItStartsAndEnds() throws Exception {
        String engine = read(ENGINE);
        String start = method(engine, "public static synchronized void start(",
                "public static void onAccEdge(");

        int listens = start.indexOf("ServiceVisit.addListener(");
        assertTrue(listens > 0);
        assertTrue("also while camp mode is off, as it can be switched on later",
                listens < start.indexOf("if (!carryOn && !settings().enabled) return;"));
        assertTrue(engine.contains("return com.overdrive.app.config.ServiceVisit.isHidden();"));
    }

    private static String method(String source, String from, String to) {
        int start = source.indexOf(from);
        int end = source.indexOf(to, start);
        assertTrue(from, start > 0);
        assertTrue(to, end > start);
        return source.substring(start, end);
    }

    private static String read(String path) throws IOException {
        Path file = Paths.get(path);
        if (!Files.exists(file)) file = Paths.get("..").resolve(path);
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
