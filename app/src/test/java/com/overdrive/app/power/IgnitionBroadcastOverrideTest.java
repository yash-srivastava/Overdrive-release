package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** #1831: after BYD's ignition broadcast, a power level stuck on OFF reads as ON, and only then. */
public class IgnitionBroadcastOverrideTest {

    @Before
    @After
    public void clean() {
        IgnitionBroadcastOverride.reset();
    }

    @Test
    public void withoutABroadcastEveryReadingPassesThrough() {
        for (int level : new int[] {0, 1, 2, 3, 4, 255, -1}) {
            assertEquals(level, IgnitionBroadcastOverride.correct(level));
        }
    }

    @Test
    public void theReportedNight_stuckOffReadsOnAfterAccOnUntilAccOff() {
        assertTrue(IgnitionBroadcastOverride.onBroadcast(IgnitionBroadcastOverride.ACTION_ACC_ON));
        assertEquals(2, IgnitionBroadcastOverride.correct(0));
        assertEquals(2, IgnitionBroadcastOverride.correct(0));
        assertEquals(2, IgnitionBroadcastOverride.correct(1));
        // Sentinels never become ON.
        assertEquals(255, IgnitionBroadcastOverride.correct(255));
        assertEquals(4, IgnitionBroadcastOverride.correct(4));
        assertFalse(IgnitionBroadcastOverride.onBroadcast(IgnitionBroadcastOverride.ACTION_ACC_OFF));
        assertEquals(0, IgnitionBroadcastOverride.correct(0));
        assertTrue(IgnitionBroadcastOverride.onBroadcast(IgnitionBroadcastOverride.ACTION_IGN_ON));
        assertEquals(2, IgnitionBroadcastOverride.correct(0));
    }

    @Test
    public void aLiveReadingOrAListenerEventEndsIt() {
        IgnitionBroadcastOverride.onBroadcast(IgnitionBroadcastOverride.ACTION_ACC_ON);
        // A healthy car: the getter reads ON, so it is trusted again, including a later real OFF.
        assertEquals(2, IgnitionBroadcastOverride.correct(2));
        assertFalse(IgnitionBroadcastOverride.isActive());
        assertEquals(0, IgnitionBroadcastOverride.correct(0));

        IgnitionBroadcastOverride.onBroadcast(IgnitionBroadcastOverride.ACTION_ACC_ON);
        IgnitionBroadcastOverride.onListenerPowerEvent();
        assertEquals(0, IgnitionBroadcastOverride.correct(0));
    }

    @Test
    public void theCameraDaemonNeverRunsAheadOfAccSentry() {
        IgnitionBroadcastOverride.setAccSentrySaysOff(true);
        IgnitionBroadcastOverride.onBroadcast(IgnitionBroadcastOverride.ACTION_ACC_ON);
        // AccSentry still says OFF: the camera daemon's probes see the raw reading.
        assertEquals(0, IgnitionBroadcastOverride.correct(0));
        // AccSentry admitted ON: a stuck OFF no longer parks the camera daemon.
        IgnitionBroadcastOverride.setAccSentrySaysOff(false);
        assertEquals(2, IgnitionBroadcastOverride.correct(0));
        // AccSentry went back OFF (e.g. its listener delivered OFF): raw again.
        IgnitionBroadcastOverride.setAccSentrySaysOff(true);
        assertEquals(0, IgnitionBroadcastOverride.correct(0));
    }

    @Test
    public void unrelatedActionsAreNotOn() {
        assertFalse(IgnitionBroadcastOverride.onBroadcast("com.byd.accmode.ACC_MODE_CHANGED"));
        assertEquals(0, IgnitionBroadcastOverride.correct(0));
    }

    @Test
    public void wiredIntoEveryLegacyPowerLevelReader() throws Exception {
        String sentry = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        // Legacy only: registered next to the bodywork listener, not on the DiLink 5 path.
        String legacy = between(sentry, "startBodyworkListenerRegistrationSupervisor(context);",
                "if (isDilink4CameraMode()) {");
        assertTrue(legacy.contains("registerIgnitionBroadcastReceiver(context);"));
        // ON admits directly; ACC_OFF only re-asks the power level.
        String handler = between(sentry, "private static void onIgnitionBroadcast(String action, boolean on) {",
                "private static boolean registerBodyworkListener(");
        assertTrue(handler.contains("applyObservedPowerLevelLocked(POWER_LEVEL_ON, name + \" broadcast\", sequence);"));
        assertTrue(handler.contains("applyValidatedPowerEvent(POWER_LEVEL_OFF, name + \" broadcast\");"));
        assertTrue(sentry.contains("IgnitionBroadcastOverride.onListenerPowerEvent();\n"
                + "            applyValidatedPowerEvent(level, \"bodywork listener\");"));
        assertTrue(sentry.contains("return com.overdrive.app.power.IgnitionBroadcastOverride.correct(\n"
                + "                    (Integer) getPowerLevel.invoke(device));"));

        String camera = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        assertTrue(camera.contains("IgnitionBroadcastOverride.register(sharedAppContext,"));
        assertTrue(camera.contains(".correct(((Number) value).intValue()))"));
        assertTrue(camera.contains("IgnitionBroadcastOverride.setAccSentrySaysOff(accIsOff);"));
        assertTrue(read("app/src/main/java/com/overdrive/app/recording/RecordingModeManager.java")
                .contains("IgnitionBroadcastOverride.correct(\n"
                        + "                (Integer) bodyworkGetPowerLevelMethod.invoke(device));"));
        assertTrue(read("app/src/main/java/com/overdrive/app/monitor/AccMonitor.java")
                .contains("IgnitionBroadcastOverride.correct(\n"
                        + "                (Integer) bodyworkGetPowerLevelCache.invoke(device));"));
        // DiLink 5 has its own judge.
        assertTrue(read("app/src/main/java/com/overdrive/app/power/IgnitionBroadcastOverride.java")
                .contains("if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) return;"));
    }

    private static String between(String s, String start, String end) {
        int a = s.indexOf(start);
        assertTrue("missing " + start, a >= 0);
        int b = s.indexOf(end, a + start.length());
        assertTrue("missing " + end, b > a);
        return s.substring(a, b);
    }

    private static String read(String path) throws Exception {
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) p = java.nio.file.Paths.get("..").resolve(path);
        return new String(java.nio.file.Files.readAllBytes(p), "UTF-8");
    }
}
