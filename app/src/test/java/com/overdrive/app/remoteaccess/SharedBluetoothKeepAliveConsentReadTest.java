package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** The parked tick reads consent through the cache and forces a fresh read only before acting. */
public class SharedBluetoothKeepAliveConsentReadTest {

    @Test
    public void reconcileForcesAFreshReadOnlyBeforeAnAction() throws Exception {
        String src = source();
        String reconcile = between(src, "long safeZoneDirectiveAtElapsedMs) {", "/** An explicit app-process control");
        int cached = reconcile.indexOf("Consent consent = forceDisable ? freshConsent() : cachedConsent();");
        int firstDecide = reconcile.indexOf("ParkedBluetoothKeepAlivePolicy.decide(");
        int gate = reconcile.indexOf("if (action != ParkedBluetoothKeepAlivePolicy.Action.NONE) {");
        int fresh = reconcile.indexOf("consent = freshConsent();", gate);
        int redecide = reconcile.indexOf("ParkedBluetoothKeepAlivePolicy.decide(", fresh);
        int act = reconcile.indexOf("if (action == ParkedBluetoothKeepAlivePolicy.Action.RELEASE_OWNERSHIP)");
        assertTrue(cached >= 0 && cached < firstDecide);
        assertTrue(firstDecide < gate && gate < fresh && fresh < redecide && redecide < act);
        // Explicit apply, the gate and the ENABLE re-check; the reply reuses the decided consent.
        assertEquals(3, count(reconcile, "freshConsent()"));
        assertTrue(reconcile.contains("return runtime(context, consent);"));
    }

    @Test
    public void everyOtherConsentReadStaysForced() throws Exception {
        String src = source();
        assertTrue(between(src, "public static synchronized void resume(", "public static synchronized JSONObject reconcile(")
                .contains("Consent consent = freshConsent();"));
        assertEquals(2, count(between(src, "public static synchronized boolean applySavedIntent(",
                "/** Read-only snapshot"), "freshConsent()"));
        assertTrue(between(src, "public static synchronized JSONObject runtime(Context context) {",
                "private static JSONObject runtime(Context context, Consent known)")
                .contains("return runtime(context, null);"));
        assertTrue(src.contains("Consent consent = known != null ? known : freshConsent();"));
        assertTrue(between(src, "private static Consent freshConsent() {", "private static Consent cachedConsent()")
                .contains("UnifiedConfigManager.forceReload();"));
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String between(String text, String start, String end) {
        int a = text.indexOf(start);
        int b = text.indexOf(end, a);
        assertTrue("missing " + start, a >= 0);
        assertTrue("missing " + end, b > a);
        return text.substring(a, b);
    }

    private static String source() throws Exception {
        String rel = "src/main/java/com/overdrive/app/remoteaccess/SharedBluetoothKeepAliveController.java";
        for (Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath(); dir != null; dir = dir.getParent()) {
            for (Path p : new Path[] {dir.resolve(rel), dir.resolve("app").resolve(rel)}) {
                if (Files.isRegularFile(p)) return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("source not found");
    }
}
