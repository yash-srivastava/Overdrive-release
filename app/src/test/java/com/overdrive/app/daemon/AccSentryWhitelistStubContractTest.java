package com.overdrive.app.daemon;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AccSentryWhitelistStubContractTest {
    @Test public void whitelistCallsTheFrameworkStubByNameOnly() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String source = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        int start = source.indexOf("private static boolean whitelistAccPackage(String pkg)");
        int end = source.indexOf("DATA-CACHE WHITELIST", start);
        assertTrue(start >= 0 && end > start);
        String method = source.substring(start, end);
        assertTrue(method.contains("String descriptor = binder.getInterfaceDescriptor();"));
        assertTrue(method.contains("!\"android.os.IAccModeManager\".equals(descriptor)"));
        assertTrue(method.contains("descriptor + \"$Stub\", false, IBinder.class.getClassLoader()"));
        assertFalse(method.contains("Class.forName(\"android.os.IAccModeManager$Stub\")"));
        // A call number taken from another firmware can remove the app from the list.
        assertFalse(method.contains(".transact("));
        int appWhitelistStart = source.indexOf(
                "private static boolean whitelistAppPackageOld()");
        int appWhitelistEnd = source.indexOf(
                "private static boolean whitelistAppPackageViaProperty", appWhitelistStart);
        assertTrue(appWhitelistStart >= 0 && appWhitelistEnd > appWhitelistStart);
        String appWhitelist = source.substring(appWhitelistStart, appWhitelistEnd);
        assertTrue(appWhitelist.contains("!isDilink5CameraMode()"));
        assertTrue(appWhitelist.contains("whitelistAppPackageViaProperty(appPackage)"));
        int propertyStart = appWhitelistEnd;
        int propertyEnd = source.indexOf(
                "private static boolean whitelistAccPackage(String pkg)", propertyStart);
        assertTrue(propertyEnd > propertyStart);
        String propertyFallback = source.substring(propertyStart, propertyEnd);
        assertTrue(propertyFallback.contains("setprop persist.sys.acc.whitelist"));
        assertTrue(propertyFallback.contains("getprop persist.sys.acc.whitelist"));
        assertTrue(propertyFallback.contains("if (result.success)"));
        String launcherRel = "app/src/main/java/com/overdrive/app/launcher/ServiceLauncher.kt";
        File launcher = new File(launcherRel).exists() ? new File(launcherRel) : new File("..", launcherRel);
        assertFalse(new String(Files.readAllBytes(launcher.toPath()), StandardCharsets.UTF_8)
                .contains("service call accmodemanager"));
    }
}
