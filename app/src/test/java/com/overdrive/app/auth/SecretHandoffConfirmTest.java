package com.overdrive.app.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/**
 * The app asks again for the handoff of the secret it holds while the shared config still offers it (the daemon
 * never took it, e.g. a lost POST after a regenerate), so the access code doesn't stay there. Everything else about
 * the offer is as before.
 */
public class SecretHandoffConfirmTest {

    @Before
    public void setUp() {
        AuthManager.resetReconfirmForTest();
    }

    @After
    public void tearDown() {
        AuthManager.resetReconfirmForTest();
    }

    @Test
    public void whatTheAppDoesAboutTheOffer() {
        String mine = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        assertEquals("nothing on offer", AuthManager.OFFER_NONE, AuthManager.offerAction(mine, null, null));
        assertEquals(AuthManager.OFFER_NONE, AuthManager.offerAction(mine, "", null));
        assertEquals("no copy yet: check it", AuthManager.OFFER_CHECK, AuthManager.offerAction(null, other, null));
        assertEquals("another secret: check it", AuthManager.OFFER_CHECK, AuthManager.offerAction(mine, other, null));
        assertEquals("the one it holds: confirm", AuthManager.OFFER_CONFIRM, AuthManager.offerAction(mine, mine, null));
        assertEquals("refused before: left alone", AuthManager.OFFER_NONE, AuthManager.offerAction(mine, other, other));
        assertEquals(AuthManager.OFFER_NONE, AuthManager.offerAction(mine, mine, mine));
        assertEquals(AuthManager.OFFER_NONE, AuthManager.offerAction(null, other, other));
    }

    @Test
    public void theConfirmIsAskedAtMostEveryFiveMinutes() {
        long t = 123_456_789_000L;
        assertTrue("at once, the first time", AuthManager.reconfirmDue(t));
        assertFalse(AuthManager.reconfirmDue(t + 1_000_000_000L));
        assertFalse(AuthManager.reconfirmDue(t + AuthManager.HANDOFF_RECONFIRM_NANOS - 1));
        assertTrue(AuthManager.reconfirmDue(t + AuthManager.HANDOFF_RECONFIRM_NANOS));
        assertFalse(AuthManager.reconfirmDue(t + AuthManager.HANDOFF_RECONFIRM_NANOS + 1));
        assertEquals(5L * 60L * 1_000_000_000L, AuthManager.HANDOFF_RECONFIRM_NANOS);
    }

    @Test
    public void theConfirmOnlyConfirms() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String app = body(auth, "private static AuthState getStateApp() {");
        int check = app.indexOf("if (action == OFFER_CHECK) {");
        int confirm = app.indexOf("} else if (action == OFFER_CONFIRM && reconfirmDue(System.nanoTime())) {");
        assertTrue(check > 0 && confirm > check);
        // Another secret on offer: as before (checked; with no copy yet, used meanwhile).
        String checked = app.substring(check, confirm);
        assertTrue(checked.contains("checkHandoff(offered);"));
        assertTrue(checked.contains("if (mine == null) return publishApp(offered, false);"));
        String confirmed = app.substring(confirm, app.indexOf("if (mine == null) {", confirm));
        assertTrue("signed with the app's own copy", confirmed.contains("confirmHandoff(mine);"));
        assertFalse(confirmed.contains("checkHandoff("));
        String c = body(auth, "private static void confirmHandoff(AuthState mine) {");
        assertTrue(c.contains("AuthState s = mine.copy();"));
        assertTrue(c.contains("postLocal(\"/api/auth/handoff\", jwtFor(s), null)"));
        // Nothing is taken from the answer, so it can't overwrite a secret a regenerate just wrote.
        assertFalse(c.contains("writeAppCopy("));
        assertFalse(c.contains("publishApp("));
        assertFalse("the app's own secret is never marked refused", c.contains("refusedHandoff"));
        assertTrue("a refusal recovers the app's copy instead", c.contains("recoverFromDaemon(0);"));
        // The other-secret check answers as before: 200 takes it, 401/403 refuse it, the rest is asked again.
        String handoff = body(auth, "private static void checkHandoff(AuthState offered) {");
        assertTrue(handoff.contains("if (code == 200) {"));
        assertTrue(handoff.contains("} else if (code == 401 || code == 403) {"));
        assertTrue(handoff.contains("refusedHandoff = s.deviceSecret;"));
        assertTrue(handoff.contains("now - handoffCheckAt < HANDOFF_RETRY_MS"));
    }

    @Test
    public void noConfirmIsQueuedAroundARegenerate() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String regenerate = body(auth, "private static String regenerateApp() {");
        int hold = regenerate.indexOf("holdReconfirm(System.nanoTime());");
        assertTrue("held before the regenerate's own read of the state", hold > 0
                && hold < regenerate.indexOf("getStateApp()"));
        long t = 987_654_321_000L;
        AuthManager.holdReconfirm(t);
        assertFalse(AuthManager.reconfirmDue(t + 1));
        assertFalse(AuthManager.reconfirmDue(t + AuthManager.HANDOFF_RECONFIRM_NANOS - 1));
        assertTrue("then asked again, in case the regenerate's own POST was lost",
                AuthManager.reconfirmDue(t + AuthManager.HANDOFF_RECONFIRM_NANOS));
    }

    @Test
    public void onlyARegeneratesWriteDropsAnOlderAnswer() {
        assertTrue("no regenerate wrote since: it lands", AuthManager.mayLand(0L, 0L));
        assertFalse("a regenerate wrote its secret since", AuthManager.mayLand(0L, 1L));
        assertFalse(AuthManager.mayLand(3L, 5L));
        assertTrue("queued after that write", AuthManager.mayLand(1L, 1L));
        // A regenerate that fails, or is still waiting for its reply, has written nothing: nothing is dropped.
        assertTrue(AuthManager.mayLand(7L, 7L));
    }

    @Test
    public void handoffAnswersAndRecoveriesDontOverwriteARegenerate() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String regenerate = body(auth, "private static String regenerateApp() {");
        int bump = regenerate.indexOf("regenerations.incrementAndGet();");
        int write = regenerate.indexOf("writeAppCopy(s)");
        int lock = regenerate.indexOf("synchronized (APP_COPY_LOCK) {");
        assertTrue("moved only at its own write, under the lock", lock > 0 && lock < bump && bump < write);
        assertEquals("once", bump, regenerate.lastIndexOf("regenerations.incrementAndGet();"));
        assertTrue("after the daemon's reply, so a failed regenerate drops nothing",
                bump > regenerate.indexOf("postLocal(\"/api/auth/regenerate\""));
        assertFalse(regenerate.contains("} finally {"));
        assertTrue("its own handoff not taken: the hold goes", regenerate.contains(
                "if (postLocal(\"/api/auth/handoff\", jwtFor(s), null) != 200) handoffReconfirmedAt.set(Long.MIN_VALUE);"));

        String check = body(auth, "private static void checkHandoff(AuthState offered) {");
        assertTrue("captured when queued", check.indexOf("long queuedAt = regenerations.get();")
                < check.indexOf("AUX.execute("));
        assertGuarded(check);
        String recover = body(auth, "public static void recoverFromDaemon(long waitMs) {");
        assertTrue(recover.indexOf("long queuedAt = regenerations.get();") < recover.indexOf("AUX.execute("));
        assertTrue(recover.contains("takeDaemonSecret(queuedAt);"));
        assertGuarded(body(auth, "private static void takeDaemonSecret(long queuedAt) throws Exception {"));
    }

    private static void assertGuarded(String method) {
        int lock = method.indexOf("synchronized (APP_COPY_LOCK) {");
        int guard = method.indexOf("if (!noRegenerateSince(queuedAt)) {");
        int write = method.indexOf("writeAppCopy(s)");
        assertTrue(method, lock > 0 && lock < guard && guard < write);
    }

    @Test
    public void theDaemonSideIsUnchanged() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        assertEquals(""
                + "    public static synchronized boolean handoffDone() {\n"
                + "        if (!daemonSide() || ownFileUnavailable) return false;\n"
                + "        AuthState cur = getState();\n"
                + "        if (cur == null || ownFileUnavailable) return false;\n"
                + "        if (!cur.handedOff) {\n"
                + "            AuthState s = cur.copy();\n"
                + "            s.handedOff = true;\n"
                + "            if (!writeOwn(s)) return false;\n"
                + "            cachedState = s;\n"
                + "            cachedOwnMtime = new File(DAEMON_SECRET_FILE).lastModified();\n"
                + "        }\n"
                + "        syncConfig(cachedState);\n"
                + "        return true;",
                body(auth, "    public static synchronized boolean handoffDone() {"));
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
