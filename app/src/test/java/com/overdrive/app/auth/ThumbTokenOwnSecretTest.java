package com.overdrive.app.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/**
 * Thumb tokens checked against this side's own copy of the secret only, never the shared config's. (The signature
 * check itself needs Android's Base64; it is the same code validateThumbToken runs.)
 */
public class ThumbTokenOwnSecretTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void writeCopy(File f, String secret) throws Exception {
        Files.write(f.toPath(), new JSONObject().put("deviceId", "BYD-TEST").put("deviceSecret", secret).toString()
                .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void readsTheOwnCopyAndFollowsItsChanges() throws Exception {
        File own = new File(tmp.getRoot(), "auth_secret.json");
        assertNull(AuthManager.ownSecret(own));
        String first = UUID.randomUUID().toString();
        writeCopy(own, first);
        assertEquals(first, AuthManager.ownSecret(own));
        String second = UUID.randomUUID().toString();
        writeCopy(own, second);
        assertTrue(own.setLastModified(own.lastModified() + 2_000L));
        assertEquals(second, AuthManager.ownSecret(own));
        Files.write(own.toPath(), "{".getBytes(StandardCharsets.UTF_8));
        assertTrue(own.setLastModified(own.lastModified() + 2_000L));
        assertNull("damaged", AuthManager.ownSecret(own));
        assertNull(AuthManager.ownSecret(null));
    }

    @Test
    public void aFailedReadIsNotRemembered() throws Exception {
        File own = new File(tmp.getRoot(), "auth_secret.json");
        String secret = UUID.randomUUID().toString();
        writeCopy(own, secret);
        assertTrue(own.setReadable(false, false));
        org.junit.Assume.assumeFalse("this account reads it anyway", own.canRead());
        assertNull(AuthManager.ownSecret(own));
        // Same file, same time and size: read again, not answered from a remembered failure.
        assertTrue(own.setReadable(true, false));
        assertEquals(secret, AuthManager.ownSecret(own));
    }

    @Test
    public void withoutAnOwnCopyEveryTokenIsRefused() throws Exception {
        assertFalse(AuthManager.validateThumbTokenWith(null, "nav", "a.b.c"));
        assertFalse(AuthManager.validateThumbTokenWith(new File(tmp.getRoot(), "missing.json"), "nav", "a.b.c"));
        File own = new File(tmp.getRoot(), "auth_secret.json");
        writeCopy(own, UUID.randomUUID().toString());
        assertFalse(AuthManager.validateThumbTokenWith(own, null, "a.b.c"));
        assertFalse(AuthManager.validateThumbTokenWith(own, "nav", ""));
        assertFalse(AuthManager.validateThumbTokenWith(own, "nav", "not-a-token"));
    }

    @Test
    public void theSharedConfigIsNeverConsulted() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String accessor = body(auth, "public static boolean validateThumbTokenOwnSecret(String subject, String token) {");
        assertTrue(accessor.contains("DAEMON_SECRET_FILE"));
        assertTrue(accessor.contains("appSecretFile"));
        assertTrue("a daemon without its own file has no own copy", accessor.contains("ownFileUnavailable ? null"));
        String[] parts = {accessor,
                body(auth, "static boolean validateThumbTokenWith(File own, String subject, String token) {"),
                body(auth, "static String ownSecret(File own) {")};
        for (String part : parts) {
            assertFalse(part.contains("getState("));
            assertFalse(part.contains("loadFromConfig("));
            assertFalse(part.contains("UnifiedConfigManager"));
        }
        // The existing check keeps its own way to the secret.
        assertTrue(body(auth, "public static boolean validateThumbToken(String filename, String token) {")
                .contains("AuthState state = getState();"));
    }

    @Test
    public void aDaemonWithoutItsOwnFileRefusesTheHandoff() throws Exception {
        // A yes there would let the app take the shared config's secret as its own copy; a later boot would then
        // never hand off again, and the access code would stay in the shared config.
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String handoff = body(auth, "public static synchronized boolean handoffDone() {");
        assertTrue(handoff.contains("if (!daemonSide() || ownFileUnavailable) return false;"));
        assertTrue(handoff.contains("if (cur == null || ownFileUnavailable) return false;"));
        assertFalse(handoff.contains("if (ownFileUnavailable) return true;"));
    }

    @Test
    public void ensuringAnOwnCopyDoesTheWorkGetStateDoes() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String ensure = body(auth, "public static boolean ensureOwnSecretCopy(long timeoutMs) {");
        assertTrue(ensure.contains("getStateApp();"));
        assertTrue("never waits on the main thread", ensure.contains("android.os.Looper.myLooper()"));
        assertTrue("a monotonic clock", ensure.contains("System.nanoTime()"));
        assertFalse(ensure.contains("currentTimeMillis"));
        assertTrue(ensure.contains("!ownFileUnavailable && new File(DAEMON_SECRET_FILE).isFile()"));
        String current = body(auth, "private static boolean appOwnCopyCurrent() {");
        assertTrue(current.contains("readStateFile(appSecretFile)"));
        assertTrue("a refused offer doesn't make the copy stale", current.contains("refusedHandoff"));
        assertFalse(current.contains("getState("));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }

    /** A method's body: from its declaration to its closing brace at four spaces. */
    private static String body(String src, String declaration) {
        int from = src.indexOf(declaration);
        if (from < 0) throw new AssertionError("not found: " + declaration);
        int end = src.indexOf("\n    }\n", from);
        if (end < 0) throw new AssertionError("no end: " + declaration);
        return src.substring(from, end);
    }
}
