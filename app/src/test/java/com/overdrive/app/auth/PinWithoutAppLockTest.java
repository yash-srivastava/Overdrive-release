package com.overdrive.app.auth;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * A feature that confirms with the owner's PIN can set it without switching the app lock on: verify and the backoff
 * work for it, the app lock (isEnabled) stays as it was, and disabling the app lock or the adb recovery clear it as
 * they clear the app lock's PIN. And Service Mode asks a feature that can't run beside it before it changes anything.
 */
public class PinWithoutAppLockTest {

    @Test
    public void aPinSetWithoutTheAppLockIsCheckedButNeverLocksTheApp() throws Exception {
        String pin = read("src/main/java/com/overdrive/app/auth/PinManager.java");
        // setPin keeps its meaning (the app lock on); the feature's setter keeps the app lock as it is.
        assertTrue(pin.contains("return writePin(newPin, true);"));
        assertTrue(pin.contains("return writePin(newPin, isEnabled());"));
        assertTrue(pin.contains("section.put(KEY_ENABLED, appLock);"));
        assertTrue(pin.contains("section.put(KEY_PIN_ONLY, !appLock);"));
        // The app lock is still only "enabled": a PIN set without it never gates the app.
        String isEnabled = body(pin, "public static synchronized boolean isEnabled() {");
        assertTrue(isEnabled.contains("section.optBoolean(KEY_ENABLED, false)"));
        assertFalse(isEnabled.contains("KEY_PIN_ONLY"));
        // verify and hasPin take either; the backoff is the same code path.
        assertTrue(body(pin, "public static synchronized VerifyResult verify(String candidate) {")
                .contains("if (section == null || !pinUsable(section)) {"));
        assertTrue(body(pin, "public static synchronized boolean hasPin() {").contains("return hasPinIn(loadSection());"));
        // (The rule itself, which the Service Mode page also asks with no side effect.)
        assertTrue(body(pin, "public static boolean hasPinIn(JSONObject section) {").contains("pinUsable(section)"));
        // Turning the app lock off and the adb recovery clear the PIN either way.
        assertTrue(body(pin, "public static synchronized boolean disable() {")
                .contains("delta.put(KEY_PIN_ONLY, false);"));
        assertTrue(body(pin, "private static void maybeApplyRecoveryFlag() {")
                .contains("cleared.put(KEY_PIN_ONLY, false);"));
    }

    @Test
    public void serviceModeAsksItsGuardBeforeItChangesAnything() throws Exception {
        String src = read("src/main/java/com/overdrive/app/server/ServiceModeManager.java");
        String start = body(src, "public static JSONObject startServiceMode(");
        int guard = start.indexOf("String refusal = ServiceModeParticipants.firstRefusal();");
        int refused = start.indexOf("return failure(\"service_mode.blocked\", refusal);");
        assertTrue(guard > 0 && refused > guard);
        // Before the end date is read, any package is looked at, the recovery copy is made or anything is saved.
        assertTrue(refused < start.indexOf("parseEndDate(endDate)"));
        assertTrue(refused < start.indexOf("ensureRecoveryGuard(state)"));
        assertTrue(refused < start.indexOf("persist(state);"));
        // A guard that fails lets Service Mode start, as before: the registry skips a throwing participant.
        String participants = read("src/main/java/com/overdrive/app/server/ServiceModeParticipants.java");
        String first = body(participants, "public static String firstRefusal() {");
        assertTrue(first.contains("} catch (Throwable error) {"));
        assertTrue(first.contains("warn(\"refusal of \""));
    }

    private static String body(String src, String declaration) {
        int from = src.indexOf(declaration);
        assertTrue("not found: " + declaration, from >= 0);
        int next = src.indexOf("\n    }\n", from);
        return src.substring(from, next < 0 ? src.length() : next);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath), current.resolve("app").resolve(relativePath)}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
