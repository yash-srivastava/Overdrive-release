package com.overdrive.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Nothing comes back: a sign-out or switch-off whose write failed, a token of an older secret when that secret
 * returns (a restored backup), or an expired token when the clock is set back.
 */
public class McpStoreNoRevivalTest {

    private static final long T0 = 1_800_000_000L;
    private static final long DAY = 24L * 60L * 60L;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File file;
    private String tag;
    private final AtomicLong now = new AtomicLong(T0);
    private final AtomicBoolean diskFull = new AtomicBoolean(false);
    /** Only the main file's writes fail (its sidecar of deleted ids still lands). */
    private final AtomicBoolean mainFails = new AtomicBoolean(false);

    @Before
    public void setUp() {
        file = new File(tmp.getRoot(), "mcp.json");
        tag = randomTag();
        McpStore.useForTest(file.getPath(), tag);
        McpStore.clock = now::get;
        McpStore.chmod = path -> {
            if (diskFull.get()) throw new IllegalStateException("disk full");
            if (mainFails.get() && !path.startsWith(file.getPath() + ".revoked")) {
                throw new IllegalStateException("main file not writable");
            }
        };
    }

    @After
    public void tearDown() {
        McpStore.useForTest(null, null);
    }

    private static String randomTag() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return McpStore.hex(b);
    }

    private JSONObject onDisk() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    private int rowsOnDisk() throws Exception {
        return onDisk().getJSONArray("tokens").length();
    }

    /** A daemon restart: memory is forgotten, the file stays. */
    private static void restart() {
        McpStore.resetForTest();
    }

    private McpStore.Created token(String label, long expiresSec) {
        McpStore.Created c = McpStore.create(label, McpScope.READ, expiresSec);
        assertNotNull(c);
        return c;
    }

    // ---- a change whose write failed -------------------------------------------------------------------------

    @Test
    public void anUnsavedSignOutIsRetriedNotForgotten() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token("phone", 0L);
        diskFull.set(true);
        assertFalse(McpStore.revoke(c.info.id));
        assertTrue(McpStore.hasUnsavedChanges());
        assertNull("out at once", McpStore.authenticate(c.token, "zrok", T0));
        assertEquals("still in the file", 1, rowsOnDisk());

        diskFull.set(false);
        assertTrue("its retry saves it, though the token is already gone", McpStore.revoke(c.info.id));
        assertFalse(McpStore.hasUnsavedChanges());
        assertEquals(0, rowsOnDisk());
        restart();
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        assertFalse("now it is simply not listed", McpStore.revoke(c.info.id));
    }

    @Test
    public void anUnsavedRevokeAllIsRetried() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created a = token("a", 0L);
        token("b", 0L);
        diskFull.set(true);
        assertEquals(-1, McpStore.revokeAll());
        diskFull.set(false);
        assertEquals("the retry saves", 0, McpStore.revokeAll());
        assertEquals(0, rowsOnDisk());
        restart();
        assertNull(McpStore.authenticate(a.token, "zrok", T0));
    }

    @Test
    public void anUnsavedSwitchOffIsRetried() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        assertTrue(McpStore.setControlAllowed(true));
        diskFull.set(true);
        assertFalse(McpStore.setEnabled(false));
        assertFalse(McpStore.setControlAllowed(false));
        assertFalse(McpStore.isEnabled());
        assertFalse(McpStore.isControlAllowed());
        assertTrue("still on in the file", onDisk().getBoolean("enabled"));

        diskFull.set(false);
        assertTrue("off again is the retry, not a no-op", McpStore.setEnabled(false));
        assertFalse(onDisk().getBoolean("enabled"));
        assertFalse("the whole state is written", onDisk().getBoolean("control"));
        restart();
        assertFalse(McpStore.isEnabled());
        assertFalse(McpStore.isControlAllowed());
    }

    @Test
    public void everyCheckRetriesTheWrite() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token("phone", 0L);
        diskFull.set(true);
        assertFalse(McpStore.revoke(c.info.id));
        diskFull.set(false);
        assertTrue(McpStore.isEnabled());
        assertFalse(McpStore.hasUnsavedChanges());
        assertEquals(0, rowsOnDisk());
    }

    @Test
    public void theFileIsNeverReadOverAnUnsavedChange() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token("phone", 0L);
        diskFull.set(true);
        assertFalse(McpStore.revoke(c.info.id));
        // The file, which still holds the token, looks changed: memory wins.
        assertTrue(file.setLastModified(file.lastModified() - 10_000L));
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        assertTrue(McpStore.list(T0).isEmpty());
        diskFull.set(false);
        assertTrue(McpStore.list(T0).isEmpty());
        assertEquals(0, rowsOnDisk());
    }

    @Test
    public void aSignOutOverAnUnreadableFileIsKeptUntilItIsWritten() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created gone = token("gone", 0L);
        McpStore.Created kept = token("kept", 0L);
        byte[] good = Files.readAllBytes(file.toPath());
        // The file can't be read for a while (here: a directory in its place).
        assertTrue(file.delete());
        assertTrue(file.mkdir());
        assertFalse(McpStore.revoke(gone.info.id));
        assertTrue("storage unavailable, not \"already revoked\"", McpStore.isUnreadable());
        assertTrue(McpStore.hasUnsavedChanges());
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
        // It reads again, still holding the token: the kept sign-out drops it and is written.
        assertTrue(file.delete());
        Files.write(file.toPath(), good);
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
        assertNotNull(McpStore.authenticate(kept.token, "zrok", T0));
        assertFalse(McpStore.isUnreadable());
        assertFalse(McpStore.hasUnsavedChanges());
        assertEquals(1, rowsOnDisk());
        restart();
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
    }

    @Test
    public void aKeptSignOutWaitsForAWriteThatLands() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created gone = token("gone", 0L);
        byte[] good = Files.readAllBytes(file.toPath());
        assertTrue(file.delete());
        assertTrue(file.mkdir());
        assertFalse(McpStore.revoke(gone.info.id));
        assertTrue(file.delete());
        Files.write(file.toPath(), good);
        diskFull.set(true);
        assertNull("dropped from what was read", McpStore.authenticate(gone.token, "zrok", T0));
        assertTrue("its write hasn't landed", McpStore.hasUnsavedChanges());
        assertEquals(1, rowsOnDisk());
        diskFull.set(false);
        McpStore.isEnabled();
        assertFalse(McpStore.hasUnsavedChanges());
        assertEquals(0, rowsOnDisk());
    }

    @Test
    public void everyWriteUsesItsOwnTempFile() throws Exception {
        final java.util.List<String> temps = new java.util.ArrayList<>();
        McpStore.chmod = temps::add;
        assertTrue(McpStore.setEnabled(true));
        token("a", 0L);
        assertEquals(2, temps.size());
        for (String t : temps) {
            assertTrue(t, t.startsWith(file.getPath() + ".") && t.endsWith(".tmp"));
            assertFalse(t.equals(file.getPath() + ".tmp"));
        }
        assertFalse(temps.get(0).equals(temps.get(1)));
        String[] left = tmp.getRoot().list((dir, name) -> name.endsWith(".tmp"));
        assertEquals(0, left == null ? 0 : left.length);
    }

    @Test
    public void aFailedPurgeWriteLeavesNothingToReplay() throws Exception {
        // As another daemon would: its copy of the file is old by the time it purges again.
        assertTrue(McpStore.setEnabled(true));
        assertTrue(McpStore.setControlAllowed(true));
        token("old secret", 0L);
        final String newer = randomTag();
        diskFull.set(true);
        McpStore.purgeStaleKeyTags(newer);
        assertEquals("its write failed", 1, rowsOnDisk());
        diskFull.set(false);
        // The serving daemon has since turned everything off and written the file.
        JSONObject live = onDisk().put("enabled", false).put("control", false)
                .put("tokens", new JSONArray()).put("seen", T0 + 77);
        Files.write(file.toPath(), live.toString().getBytes(StandardCharsets.UTF_8));
        long touched = file.lastModified();
        McpStore.purgeStaleKeyTags(newer);
        JSONObject after = onDisk();
        assertFalse("its old copy wasn't written back", after.getBoolean("enabled"));
        assertFalse(after.getBoolean("control"));
        assertEquals(T0 + 77, after.getLong("seen"));
        assertEquals("nothing to cut: not written", touched, file.lastModified());
    }

    @Test
    public void aPurgeCutsWhatIsOnDiskNow() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created old = token("old secret", 0L);
        final String newer = randomTag();
        // Another daemon turned access off in the meantime; the purge writes that, minus the old secret's row.
        Files.write(file.toPath(), onDisk().put("enabled", false).toString().getBytes(StandardCharsets.UTF_8));
        McpStore.purgeStaleKeyTags(newer);
        assertEquals(0, rowsOnDisk());
        assertFalse(onDisk().getBoolean("enabled"));
        McpStore.keyTags = () -> newer;
        assertNull(McpStore.authenticate(old.token, "zrok", T0));
    }

    @Test
    public void aPurgeKeepsThisDaemonsUnsavedChanges() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created gone = token("gone", 0L);
        diskFull.set(true);
        assertFalse(McpStore.revoke(gone.info.id));
        // The file still holds the token: the purge must not read it back over the unsaved sign-out.
        McpStore.purgeStaleKeyTags(tag);
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
        diskFull.set(false);
        McpStore.purgeStaleKeyTags(tag);
        assertFalse(McpStore.hasUnsavedChanges());
        assertEquals(0, rowsOnDisk());
    }

    @Test
    public void aCutWhoseWriteFailedStaysCutWhenTheOlderSecretReturns() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created old = token("old secret", 0L);
        final String newer = randomTag();
        // A new access code; its cut can't be written.
        McpStore.keyTags = () -> newer;
        diskFull.set(true);
        McpStore.purgeStaleKeyTags(newer);
        assertEquals(1, rowsOnDisk());
        // A restored backup brings the older secret back before anything was written.
        McpStore.keyTags = () -> tag;
        McpStore.purgeStaleKeyTags(tag);
        assertNull(McpStore.authenticate(old.token, "zrok", T0));
        diskFull.set(false);
        assertNull(McpStore.authenticate(old.token, "zrok", T0));
        assertEquals("every check retried the write", 0, rowsOnDisk());
        assertFalse(McpStore.hasUnsavedChanges());
    }

    @Test
    public void deletedTokensStayDeletedAcrossARestartBeforeTheirWriteLands() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created gone = token("gone", 0L);
        McpStore.Created kept = token("kept", 0L);
        final String newer = randomTag();
        McpStore.Created cut = token("cut", 0L);
        mainFails.set(true);
        assertFalse(McpStore.revoke(gone.info.id));
        McpStore.keyTags = () -> newer;
        McpStore.purgeStaleKeyTags(newer);
        McpStore.keyTags = () -> tag;
        assertEquals("none of it reached the file", 3, rowsOnDisk());
        assertTrue(new File(file.getPath() + ".revoked").isFile());
        restart();
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
        assertNull(McpStore.authenticate(cut.token, "zrok", T0));
        assertNull("cut with the rest of that secret's tokens", McpStore.authenticate(kept.token, "zrok", T0));
        mainFails.set(false);
        McpStore.isEnabled();
        assertEquals(0, rowsOnDisk());
        assertFalse("the sidecar goes once the file is written", new File(file.getPath() + ".revoked").exists());
        restart();
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
    }

    @Test
    public void aSignOutOverAnUnreadableFileSurvivesARestart() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created gone = token("gone", 0L);
        byte[] good = Files.readAllBytes(file.toPath());
        assertTrue(file.delete());
        assertTrue(file.mkdir());
        assertFalse(McpStore.revoke(gone.info.id));
        restart();
        assertTrue(file.delete());
        Files.write(file.toPath(), good);
        assertNull(McpStore.authenticate(gone.token, "zrok", T0));
        assertEquals(0, rowsOnDisk());
    }

    @Test
    public void aSidecarThisDaemonHasntMergedIsNeverDeleted() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        final McpStore.Created a = token("a", 0L);
        final McpStore.Created b = token("b", 0L);
        final File side = new File(file.getPath() + ".revoked");
        final AtomicBoolean meddle = new AtomicBoolean(true);
        McpStore.chmod = path -> {
            // While this daemon writes its main file, another one adds an id to the sidecar.
            if (!path.startsWith(side.getPath()) && meddle.getAndSet(false)) {
                Files.write(side.toPath(), new JSONObject().put("v", 1)
                        .put("ids", new JSONArray().put(a.info.id).put(b.info.id)).toString()
                        .getBytes(StandardCharsets.UTF_8));
            }
        };
        assertTrue(McpStore.revoke(a.info.id));
        assertTrue("not merged here yet, so kept", side.isFile());
        // The next check merges it and writes again; only then does it go.
        McpStore.isEnabled();
        assertNull(McpStore.authenticate(b.token, "zrok", T0));
        assertEquals(0, rowsOnDisk());
        assertFalse(side.exists());
    }

    @Test
    public void aDamagedSidecarStaysUntilTheNextSidecarWrite() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created a = token("a", 0L);
        File side = new File(file.getPath() + ".revoked");
        Files.write(side.toPath(), "{".getBytes(StandardCharsets.UTF_8));
        assertTrue(McpStore.isEnabled());
        assertNotNull(McpStore.authenticate(a.token, "zrok", T0));
        assertTrue(McpStore.setControlAllowed(true));
        assertTrue("never merged, so not deleted", side.isFile());
        assertTrue(McpStore.revoke(a.info.id));
        assertFalse("replaced by this daemon's own, then removed", side.exists());
    }

    @Test
    public void oldTempFilesAreRemovedAtTheFirstWrite() throws Exception {
        File stale = new File(file.getPath() + ".p-dead.tmp");
        File staleSide = new File(file.getPath() + ".revoked.p-dead.tmp");
        File fresh = new File(file.getPath() + ".p-busy.tmp");
        File other = new File(tmp.getRoot(), "unrelated.tmp");
        for (File f : new File[] {stale, staleSide, fresh, other}) {
            Files.write(f.toPath(), new byte[] {1});
        }
        long old = System.currentTimeMillis() - 5 * 60_000L;
        assertTrue(stale.setLastModified(old));
        assertTrue(staleSide.setLastModified(old));
        assertTrue(other.setLastModified(old));
        assertTrue(McpStore.setEnabled(true));
        assertFalse(stale.exists());
        assertFalse(staleSide.exists());
        assertTrue("another write may still be using it", fresh.exists());
        assertTrue("not the store's", other.exists());
    }

    @Test
    public void aFailedTurnOnOrCreateLeavesNothingPending() {
        diskFull.set(true);
        assertFalse(McpStore.setEnabled(true));
        assertFalse(McpStore.isEnabled());
        assertNull(McpStore.create("x", McpScope.READ, 0L));
        assertFalse(McpStore.hasUnsavedChanges());
        assertFalse("nothing to retry: not listed", McpStore.revoke("0123456789ab"));
    }

    // ---- an older secret coming back ---------------------------------------------------------------------

    @Test
    public void tokensOfAnOlderSecretDontComeBackWithIt() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token("phone", 0L);
        // A new access code: AuthManager calls the hook with the new secret's tag.
        String newer = randomTag();
        McpStore.keyTags = () -> newer;
        McpStore.purgeStaleKeyTags(newer);
        assertEquals(0, rowsOnDisk());
        // A restored backup brings the older secret back.
        McpStore.keyTags = () -> tag;
        McpStore.purgeStaleKeyTags(tag);
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        restart();
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
    }

    @Test
    public void staleRowsGoWheneverTheyAreSeen() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created a = token("a", 0L);
        token("b", 0L);
        final String newer = randomTag();
        McpStore.keyTags = () -> newer;
        assertTrue("the list sees them", McpStore.list(T0).isEmpty());
        assertEquals(0, rowsOnDisk());
        McpStore.keyTags = () -> tag;
        assertNull(McpStore.authenticate(a.token, "zrok", T0));

        McpStore.Created c = token("c", 0L);
        McpStore.keyTags = () -> newer;
        assertNull("a token check sees it", McpStore.authenticate(c.token, "zrok", T0));
        assertEquals(0, rowsOnDisk());

        McpStore.keyTags = () -> tag;
        token("d", 0L);
        McpStore.keyTags = () -> newer;
        McpStore.isEnabled();
        assertEquals("the per-request check sees it", 0, rowsOnDisk());
    }

    @Test
    public void theHookOnlyCutsBySecret() throws Exception {
        // It also runs in daemons that don't serve agents: no clock, no time mark, no write without a cut.
        assertTrue(McpStore.setEnabled(true));
        token("short", T0 + 100);
        JSONObject before = onDisk();
        now.set(T0 + 500);
        assertTrue(file.setLastModified(file.lastModified() - 5_000L));
        long touched = file.lastModified();
        McpStore.purgeStaleKeyTags(tag);
        assertEquals("not judged by the clock here", 1, rowsOnDisk());
        assertEquals(before.getLong("seen"), onDisk().getLong("seen"));
        assertEquals("nothing to cut: not written", touched, file.lastModified());
    }

    @Test
    public void noSecretKnownDropsNothing() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token("phone", 0L);
        McpStore.keyTags = () -> null;
        McpStore.isEnabled();
        assertTrue(McpStore.list(T0).isEmpty());
        McpStore.purgeStaleKeyTags(null);
        McpStore.purgeStaleKeyTags("");
        assertEquals(1, rowsOnDisk());
        McpStore.keyTags = () -> tag;
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0));
    }

    @Test
    public void authManagerCutsBothStoresWhenTheSecretChanges() throws Exception {
        String auth = read("app/src/main/java/com/overdrive/app/auth/AuthManager.java");
        String hook = body(auth, "private static void noteSecret(String secret) {");
        assertTrue(hook.contains("!daemonSide()"));
        assertTrue(hook.contains("ShortcutTokens.dropOtherSecrets(secret);"));
        assertTrue(hook.contains("McpStore.purgeStaleKeyTags(tag);"));
        assertTrue(body(auth, "public static synchronized String regenerateToken() {")
                .contains("noteSecret(fresh.deviceSecret);"));
        assertTrue(body(auth, "private static String regenerateViaConfig() {").contains("noteSecret(candidate);"));
        String adopt = body(auth, "public static synchronized boolean adoptSecret(String secret) {");
        assertEquals("both ways a backup's secret is taken", 2, count(adopt, "noteSecret(secret);"));
        assertTrue(body(auth, "private static AuthState initializeDaemon() {").contains("noteSecret(state.deviceSecret);"));
        assertTrue(body(auth, "public static AuthState getState() {").contains("noteSecret(fresh.deviceSecret);"));
        // Never from a read of the shared config, which any app on the head unit can write.
        assertFalse(body(auth, "private static AuthState getStateFromConfig() {").contains("noteSecret("));
        assertFalse(body(auth, "private static AuthState initializeFromConfig() {").contains("noteSecret("));
        assertEquals("own-file reads, regenerate and adopt only", 6, count(auth, "noteSecret(") - 1);
    }

    // ---- the clock set back ----------------------------------------------------------------------------------

    @Test
    public void anExpiredTokenStaysExpiredWithTheClockSetBack() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token("day", T0 + 100);
        assertNull(McpStore.authenticate(c.token, "zrok", T0 + 150));
        assertEquals("deleted as soon as seen expired", 0, rowsOnDisk());
        assertNull(McpStore.authenticate(c.token, "zrok", T0 + 50));
        restart();
        assertNull(McpStore.authenticate(c.token, "zrok", T0 + 50));
    }

    @Test
    public void expiryIsJudgedAgainstTheLatestTimeSeenAfterARestart() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created keep = token("keep", T0 + 10_000);
        assertNotNull(McpStore.authenticate(keep.token, "zrok", T0 + 1_000));
        assertEquals("the latest time seen is kept", T0 + 1_000, onDisk().getLong("seen"));
        // A row that expired at T0 + 500 is back in the file (as if its deletion had been lost).
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String lost = McpStore.TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byte[] id = new byte[6];
        RANDOM.nextBytes(id);
        JSONObject disk = onDisk();
        disk.getJSONArray("tokens").put(new JSONObject().put("id", McpStore.hex(id))
                .put("h", McpStore.hex(McpStore.sha256(lost))).put("l", "lost").put("p", "read")
                .put("c", T0).put("e", T0 + 500).put("k", tag).put("u", 0));
        Files.write(file.toPath(), disk.toString().getBytes(StandardCharsets.UTF_8));
        restart();
        assertNull("the clock reads T0 + 100, but T0 + 1000 was seen", McpStore.authenticate(lost, "zrok", T0 + 100));
        assertNotNull(McpStore.authenticate(keep.token, "zrok", T0 + 100));
        assertEquals(1, rowsOnDisk());
    }

    @Test
    public void aClockBehindTheLatestTimeSeenCantMakeAShortToken() {
        assertTrue(McpStore.setEnabled(true));
        token("long", T0 + 400 * DAY);
        assertEquals(1, McpStore.list(T0 + 30 * DAY).size());
        // The clock now reads 30 days earlier.
        assertNull(McpStore.create("week", McpScope.READ, T0 + 7 * DAY));
        assertTrue(T0 + 7 * DAY <= McpStore.latestSeenSec());
        assertNotNull("one that never expires still can", McpStore.create("never", McpScope.READ, 0L));
        assertNotNull(McpStore.create("later", McpScope.READ, T0 + 60 * DAY));
    }

    @Test
    public void withNothingExpiringTheMarkFollowsTheClock() {
        assertTrue(McpStore.setEnabled(true));
        token("never", 0L);
        // A clock far ahead, once, must not stop tokens that expire later on.
        assertEquals(1, McpStore.list(T0 + 3650 * DAY).size());
        assertNotNull(McpStore.create("week", McpScope.READ, T0 + 7 * DAY));
        assertEquals(T0, McpStore.latestSeenSec());
    }

    @Test
    public void theMarkIsWrittenEveryTenMinutesWhileATokenExpires() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        token("ten days", T0 + 10 * DAY);
        assertEquals(T0, onDisk().getLong("seen"));
        assertEquals(1, McpStore.list(T0 + 60).size());
        assertEquals("not yet", T0, onDisk().getLong("seen"));
        assertEquals(1, McpStore.list(T0 + McpStore.LAST_USED_PERSIST_SEC + 1).size());
        assertEquals(T0 + McpStore.LAST_USED_PERSIST_SEC + 1, onDisk().getLong("seen"));
    }

    // ---- source helpers --------------------------------------------------------------------------------------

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

    private static int count(String s, String part) {
        int n = 0;
        for (int at = s.indexOf(part); at >= 0; at = s.indexOf(part, at + part.length())) n++;
        return n;
    }
}
