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

        int binder = src.indexOf("boolean isRunning = isLocationServiceListedRunning();");
        int guard = src.indexOf("if (!isRunning) {", binder);
        int dumpsys = src.indexOf("execShell(\"dumpsys activity services \" + LOCATION_SERVICE_NAME", binder);
        int verdict = src.indexOf("isRunning = result.contains(\"ServiceRecord\")", binder);
        int restart = src.indexOf("restartLocationService();", binder);
        assertTrue("binder check first", binder > 0);
        assertTrue("dumpsys only on a negative", guard > binder && dumpsys > guard);
        assertTrue("dumpsys decides", verdict > dumpsys && restart > verdict);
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
