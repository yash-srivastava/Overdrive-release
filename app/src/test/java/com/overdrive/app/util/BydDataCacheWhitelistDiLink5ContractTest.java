package com.overdrive.app.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

public class BydDataCacheWhitelistDiLink5ContractTest {

    @Test
    public void backgroundAccessWaitsForHealthRetriesAndRetainsFailure()
            throws Exception {
        String whitelist = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/util/"
                        + "BydDataCacheWhitelist.kt");
        String activity = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/ui/MainActivity.kt");
        String daemon = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");

        assertTrue(whitelist.contains(
                "fun applyAll(context: Context): Boolean"));
        assertTrue(whitelist.contains(
                "return com.overdrive.app.services.AutoStartReapply.applyOnDiLink5Launch(context)"));
        assertTrue(readRepositoryFile(
                "app/src/main/java/com/overdrive/app/services/AutoStartReapply.java").contains(
                "applied = BydDataCacheWhitelist.applyViaDaemonWhenReady();"));
        assertTrue(whitelist.contains(
                "if (isDaemonReady() && applyViaDaemon()) return true"));
        assertTrue(whitelist.contains(
                "DaemonHttpClient.open(\"/status\", \"GET\""));
        assertTrue(whitelist.contains(
                "@Volatile private var lastApplyFailure: String?"));
        assertTrue(whitelist.contains(
                "fun getLastApplyFailure(): String?"));
        assertTrue(daemon.contains(
                "appContext = CameraDaemon.getAppContext();"));
        assertTrue(daemon.contains(
                "result.put(\"error\", \"Daemon context is not ready\")"));
        assertTrue(daemon.contains(
                "result.put(\"startupProvider\", startupProvider)"));
        assertTrue(daemon.contains("cmd appops get "));
        assertTrue(daemon.contains("|| exit 1"));

        assertTrue(activity.contains(
                "val applied = BydDataCacheWhitelist.applyAll(this)"));
        assertTrue(activity.contains("if (!applied) {"));
        assertTrue(activity.contains(
                "BydDataCacheWhitelist.getLastApplyFailure()"));
    }

    @Test
    public void appBootGoesThroughTheSettingsBinderAndDiLink5NeverOpensDiLink3Screens()
            throws Exception {
        String whitelist = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/util/BydDataCacheWhitelist.kt");
        String setup = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/overlay/SetupGuideDialog.java");

        // The app-boot entry is set and read back over the settings service binder,
        // and its outcome reaches the uploadable daemon log once the daemon answered.
        assertTrue(whitelist.contains("DiLink5AppBootClient.enable("));
        assertFalse(whitelist.contains("BYDAutoStartupAppDevice"));
        int answered = whitelist.indexOf("Daemon background access result: HTTP");
        assertTrue(answered >= 0);
        assertTrue(whitelist.indexOf("reportStartupAppResult()", answered) > answered);
        assertTrue(whitelist.contains("\"/api/vehicle/di5-diag\""));

        // A DiLink 5 failure keeps the step on the car's wording and opens nothing.
        int di5 = setup.indexOf("if (DiLink5Platform.isSelected()) {\n            new Thread(");
        int a11y = setup.indexOf("KeepAliveAccessibilityService service =", di5);
        assertTrue(di5 >= 0);
        assertTrue(a11y > di5);
        String di5Branch = setup.substring(di5, a11y);
        assertTrue(di5Branch.contains("finishDiLink5Failure(context, step, failure)"));
        int failStart = setup.indexOf("private static void finishDiLink5Failure(");
        int failEnd = setup.indexOf("private static void bindAutoStartReapply(", failStart);
        assertTrue(failStart >= 0);
        assertTrue(failEnd > failStart);
        String failure = setup.substring(failStart, failEnd);
        assertFalse(failure.contains("openAutoStartSettings"));
        assertFalse(failure.contains("startActivity"));
        assertTrue(failure.contains("R.string.setup_autostart_failed_body_di5"));
    }

    private static String readRepositoryFile(String relativePath)
            throws Exception {
        Path current = Paths.get(System.getProperty("user.dir"))
                .toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(
                        Files.readAllBytes(candidate),
                        StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(
                    relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(
                        Files.readAllBytes(fromModule),
                        StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError(
                "Could not locate repository file: " + relativePath);
    }
}
