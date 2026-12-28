package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** The cluster keyboard's wiring: the display it reads, how its service is turned on, and the Settings fallback. */
public class ClusterKeyboardContractTest {

    private static final String HANDLER =
            "app/src/main/java/com/overdrive/app/server/ClusterAppToolsApiHandler.java";
    private static final String ACTIVITY =
            "app/src/main/java/com/overdrive/app/ui/ClusterTextInputActivity.kt";
    private static final String SERVICE =
            "app/src/main/java/com/overdrive/app/services/ClusterTextInputService.java";

    /** A missing service is turned on by core: the keyboard listens for it, then asks, and stops on destroy. */
    @Test
    public void theKeyboardTurnsItsServiceOnThroughCore() throws IOException {
        String activity = read(ACTIVITY);
        String missing = block(block(activity, "private fun prepare(expectedTarget: Long) {"),
                "if (service == null) {");
        assertTrue(missing.contains("turnOn(expectedTarget, request)"));
        assertFalse(missing.contains("cluster_text_enable_hint"));
        String turnOn = block(activity, "private fun turnOn(");
        int listens = turnOn.indexOf("ClusterTextInputService.addConnectionListener(");
        int asks = turnOn.indexOf("ClusterTextInputAccess.requestListing()");
        assertTrue("it listens for the connection before it asks", listens >= 0 && asks > listens);
        assertTrue(block(activity, "override fun onDestroy() {").contains("stopWaiting()"));
        assertTrue(block(read(SERVICE), "@Override protected void onServiceConnected() {")
                .contains("for (Runnable listener : CONNECTED) listener.run();"));
    }

    /** BYD's switch-off drops the service from the enabled list; the app lists it again when it starts. */
    @Test
    public void theAppListsTheServiceAgainWhenItStarts() throws IOException {
        String app = read("app/src/main/java/com/overdrive/app/OverdriveApplication.kt");
        String mainProcess = block(app, "if (packageName == android.app.Application.getProcessName()) {\n"
                + "            com.overdrive.app.launcher.adb.AdbRecoveryManager.start(this)");
        assertTrue(mainProcess.contains("ClusterTextInputAccess.relistAfterStart(this)"));
    }

    /** AAOS head units have no Accessibility settings: the screen is offered only where it resolves. */
    @Test
    public void settingsIsOnlyAFallbackWhereItResolves() throws IOException {
        String activity = read(ACTIVITY);
        assertFalse(activity.contains("startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))"));
        // Resolved off the main thread, with the request to core.
        assertTrue(block(activity, "private fun turnOn(")
                .contains("settingsIntent().resolveActivity(packageManager) != null"));
        String failed = block(activity, "private fun turnOnFailed() {");
        assertTrue(failed.contains("settings.visibility = if (settingsResolves) View.VISIBLE else View.GONE"));
        assertTrue(block(activity, "private fun openSettings() {").contains("ActivityNotFoundException"));
        String button = block(activity, "settings = Button(this).apply {");
        assertTrue(button.contains("visibility = View.GONE"));
        assertTrue(button.contains("openSettings()"));
    }

    /** A hosted cast (every Sealion 7 app cast) runs on its content display, not on the panel that shows it. */
    @Test
    public void theKeyboardSessionNamesTheDisplayHoldingTheAppsWindows() throws IOException {
        String snapshot = block(read(HANDLER), "public static JSONObject sessionSnapshot()");
        assertTrue(snapshot.contains("DiLink5ClusterCast.currentContentDisplayId()"));
        assertFalse(snapshot.contains("currentTargetDisplayId()"));
    }

    /** From {@code start} through the brace that closes the first one it opens. */
    static String block(String source, String start) {
        int at = source.indexOf(start);
        assertTrue("missing " + start, at >= 0);
        int open = source.indexOf('{', at);
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(at, i + 1);
        }
        throw new AssertionError("unclosed " + start);
    }

    static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
