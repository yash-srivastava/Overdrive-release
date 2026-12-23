package com.overdrive.app.daemon;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

public class SentryDaemonLocationCheckTest {
    // ComponentName.flattenToShortString() of the sidecar, as ActivityManager lists it.
    private static final String SIDECAR = "com.overdrive.app/.services.LocationSidecarService";

    @Test public void onlyTheLocationServiceWithAProcessCountsAsRunning() {
        assertTrue(SentryDaemon.isLocationService(SIDECAR, 4930));
        assertFalse("Listed without a process", SentryDaemon.isLocationService(SIDECAR, 0));
        assertFalse(SentryDaemon.isLocationService("com.overdrive.app/.services.OtherService", 4930));
        assertFalse(SentryDaemon.isLocationService(
                "com.overdrive.app/com.overdrive.app.services.LocationSidecarService", 4930));
        assertFalse(SentryDaemon.isLocationService(null, 4930));
    }

    @Test public void aNegativeOrFailedBinderAnswerStillAsksDumpsysBeforeARestart() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/daemon/SentryDaemon.java";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);

        // The binder helper can only answer "running" through isLocationService; failures say "ask dumpsys".
        int start = src.indexOf("private static boolean isLocationServiceListedRunning() {");
        int end = src.indexOf("static boolean isLocationService(String component, int pid)", start);
        String helper = src.substring(start, end);
        assertFalse(helper.contains("return true"));
        assertTrue(helper.contains("catch (Throwable unavailable) {\n            return false;"));

        int state = src.indexOf("LocationServiceState state = getLocationServiceState();");
        int guard = src.indexOf("if (state == LocationServiceState.MISSING)", state);
        int restart = src.indexOf("restartLocationService();", guard);
        assertTrue("only confirmed absence starts recovery", state > 0 && guard > state && restart > guard);
        int check = src.indexOf("private static LocationServiceState getLocationServiceState()");
        int binder = src.indexOf("if (isLocationServiceListedRunning()) return LocationServiceState.RUNNING;", check);
        int dumpsys = src.indexOf("execShell(\"dumpsys activity services \" + LOCATION_SERVICE_NAME", check);
        assertTrue("binder check first, dumpsys only on a negative", binder > check && dumpsys > binder);
    }

    @Test public void distinguishesMissingFromUnavailableAndRequiresLiveProcess() {
        String record = "* ServiceRecord{123 u0 " + SIDECAR + "}\n";
        assertTrue(SentryDaemon.locationServiceStateFromDumpsys(record + "  app=ProcessRecord{123 456:app/u0a1}")
                == SentryDaemon.LocationServiceState.RUNNING);
        assertTrue(SentryDaemon.locationServiceStateFromDumpsys(record + "  app=null")
                == SentryDaemon.LocationServiceState.MISSING);
        assertTrue(SentryDaemon.locationServiceStateFromDumpsys("ACTIVITY MANAGER SERVICES\n  (nothing)")
                == SentryDaemon.LocationServiceState.MISSING);
        for (String output : new String[] {"", record, "Permission Denial", "Can't find service: activity",
                "ERROR: command timed out after 15000ms",
                "cmd: Failure calling service activity: Broken pipe (32)"}) {
            assertTrue(output, SentryDaemon.locationServiceStateFromDumpsys(output)
                    == SentryDaemon.LocationServiceState.UNKNOWN);
        }
        assertTrue(SentryDaemon.isActivityManagerUnavailable("cmd: Can't find service: activity"));
        assertTrue(SentryDaemon.isActivityManagerUnavailable("cmd: Failure calling service activity: Broken pipe (32)"));
        assertFalse(SentryDaemon.isActivityManagerUnavailable("Error: Activity not started"));
    }

    @Test public void silentStarterHandlesBothCreationAndRedeliveredIntents() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/ui/LocationStarterActivity.kt";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);

        int create = src.indexOf("override fun onCreate(");
        int redelivery = src.indexOf("override fun onNewIntent(", create);
        int start = src.indexOf("private fun startLocationServiceAndFinish()", redelivery);
        int pause = src.indexOf("override fun onPause()", start);
        assertTrue(create >= 0 && redelivery > create && start > redelivery && pause > start);
        assertTrue(src.substring(create, redelivery).contains("startLocationServiceAndFinish()"));
        assertTrue(src.substring(redelivery, start).contains("super.onNewIntent(intent)"));
        assertTrue(src.substring(redelivery, start).contains("startLocationServiceAndFinish()"));
        String helper = src.substring(start, pause);
        assertTrue(helper.contains("startForegroundService(serviceIntent)"));
        assertTrue(helper.contains("startService(serviceIntent)"));
        assertTrue(helper.contains("finish()"));
    }

    @Test public void controlSocketIsClaimedBeforePidAndDeviceSideEffects() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/daemon/SentryDaemon.java";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);

        int start = src.indexOf("private static boolean startControlSocket() {");
        int bind = src.indexOf("controlSocket = new java.net.ServerSocket", start);
        int thread = src.indexOf("new Thread(", start);
        assertTrue("control port is bound synchronously", bind > start && thread > bind);

        int startupGuard = src.indexOf("if (!startControlSocket())");
        int pidWrite = src.indexOf("writePidFile();", startupGuard);
        int wifiEnable = src.indexOf("enableWifi();", startupGuard);
        assertTrue("socket failure aborts startup", startupGuard > 0
                && src.substring(startupGuard, pidWrite).contains("System.exit(1);"));
        assertTrue("PID is written only after socket ownership", pidWrite > startupGuard);
        assertTrue("device side effects follow the PID write", wifiEnable > pidWrite);
    }

}
