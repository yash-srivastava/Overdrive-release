package com.overdrive.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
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
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Agent tokens: hashed at rest, bound to the secret, revocable, expiring, capped, and fail closed. */
public class McpStoreTest {

    private static final long T0 = 1_800_000_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File file;
    private String tag;
    private final AtomicLong now = new AtomicLong(T0);

    @Before
    public void setUp() {
        file = new File(tmp.getRoot(), "mcp.json");
        tag = randomTag();
        McpStore.useForTest(file.getPath(), tag);
        McpStore.clock = now::get;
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

    private int tempFiles() {
        String[] left = tmp.getRoot().list((dir, name) -> name.endsWith(".tmp"));
        return left == null ? 0 : left.length;
    }

    private JSONObject onDisk() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    /** The same token with one character changed. */
    private static String tampered(String token) {
        char last = token.charAt(token.length() - 1);
        return token.substring(0, token.length() - 1) + (last == 'A' ? 'B' : 'A');
    }

    @Test
    public void createAuthenticateRevoke() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = McpStore.create("My phone", McpScope.CONTROL, 0L);
        assertNotNull(c);
        assertTrue(c.token.startsWith("odm_"));
        assertEquals(47, c.token.length());
        assertTrue(McpStore.looksLikeToken(c.token));
        assertTrue(c.info.id.matches("[0-9a-f]{12}"));
        assertEquals("My phone", c.info.label);
        assertEquals(McpScope.CONTROL, c.info.scope);
        assertEquals(T0, c.info.createdSec);
        assertEquals(0L, c.info.expiresSec);
        assertEquals(0L, c.info.lastUsedSec);

        McpStore.TokenInfo info = McpStore.authenticate(c.token, McpCallContext.LINK_ZROK, T0 + 5);
        assertNotNull(info);
        assertEquals(c.info.id, info.id);
        assertEquals(McpScope.CONTROL, info.scope);
        assertEquals(T0 + 5, info.lastUsedSec);
        assertEquals("zrok", info.lastUsedLink);
        assertNotNull("Bearer prefix", McpStore.authenticate("Bearer " + c.token, "cloudflared", T0 + 6));
        assertNotNull("any case, padded", McpStore.authenticate("  bearer " + c.token + " ", "local", T0 + 7));

        List<McpStore.TokenInfo> list = McpStore.list(T0 + 8);
        assertEquals(1, list.size());
        assertEquals("local", list.get(0).lastUsedLink);
        JSONObject json = list.get(0).toJson();
        assertEquals(c.info.id, json.getString("id"));
        assertEquals("control", json.getString("scope"));
        assertEquals(T0 + 7, json.getLong("lastUsedSec"));
        assertFalse(json.toString().contains(c.token));

        assertTrue(McpStore.revoke(c.info.id));
        assertNull(McpStore.authenticate(c.token, "zrok", T0 + 9));
        assertTrue(McpStore.list(T0 + 9).isEmpty());
        assertFalse("already gone", McpStore.revoke(c.info.id));
        assertFalse("not an id", McpStore.revoke("../../etc"));
    }

    @Test
    public void refusedWhileSwitchedOffAndForMalformedTokens() {
        McpStore.Created c = McpStore.create("", McpScope.READ, 0L);
        assertNotNull("tokens can be made before the switch is on", c);
        assertFalse(McpStore.isEnabled());
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        assertTrue(McpStore.setEnabled(true));
        assertTrue(McpStore.isEnabled());
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0));

        assertNull(McpStore.authenticate(null, "zrok", T0));
        assertNull(McpStore.authenticate("", "zrok", T0));
        assertNull(McpStore.authenticate("Bearer ", "zrok", T0));
        assertNull(McpStore.authenticate(tampered(c.token), "zrok", T0));
        assertNull(McpStore.authenticate(c.token + "x", "zrok", T0));
        assertNull(McpStore.authenticate(c.token.substring(4), "zrok", T0));
        assertNull(McpStore.authenticate(c.token.replace("odm_", "odx_"), "zrok", T0));

        assertTrue(McpStore.setEnabled(false));
        assertNull("kill switch", McpStore.authenticate(c.token, "zrok", T0));
        assertEquals("still listed", 1, McpStore.list(T0).size());
    }

    @Test
    public void switchesPersistAndStayIndependent() throws Exception {
        assertFalse(McpStore.isControlAllowed());
        assertTrue(McpStore.setControlAllowed(true));
        assertFalse("master stays off", McpStore.isEnabled());
        assertTrue(McpStore.isControlAllowed());
        McpStore.resetForTest();
        assertTrue("re-read from the file", McpStore.isControlAllowed());
        assertFalse(McpStore.isEnabled());
        JSONObject disk = onDisk();
        assertTrue(disk.getBoolean("control"));
        assertFalse(disk.getBoolean("enabled"));
    }

    @Test
    public void tokensExpire() {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = McpStore.create("week", McpScope.READ, T0 + 100);
        assertNotNull(c);
        assertEquals(1, McpStore.list(T0 + 99).size());
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0 + 99));
        assertNull(McpStore.authenticate(c.token, "zrok", T0 + 100));
        assertTrue(McpStore.list(T0 + 100).isEmpty());
        assertTrue("once seen expired, an earlier clock doesn't bring it back", McpStore.list(T0 + 99).isEmpty());
        assertNull("already expired", McpStore.create("x", McpScope.READ, T0));
        assertNull("negative", McpStore.create("x", McpScope.READ, -1L));
        assertNull("no scope", McpStore.create("x", null, 0L));
    }

    @Test
    public void aNewAccessCodeSignsAgentsOut() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = McpStore.create("old", McpScope.READ, 0L);
        assertNotNull(c);
        String otherTag = randomTag();
        McpStore.keyTags = () -> otherTag;
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        assertTrue(McpStore.list(T0).isEmpty());
        McpStore.Created fresh = McpStore.create("new", McpScope.READ, 0L);
        assertNotNull(fresh);
        assertNotNull(McpStore.authenticate(fresh.token, "zrok", T0));
        assertEquals("the dead token was dropped", 1, onDisk().getJSONArray("tokens").length());

        McpStore.keyTags = () -> null;
        assertNull("no secret yet", McpStore.authenticate(fresh.token, "zrok", T0));
        assertNull(McpStore.create("x", McpScope.READ, 0L));
        assertTrue(McpStore.list(T0).isEmpty());
    }

    @Test
    public void atMostTenLiveTokens() {
        McpStore.Created first = null;
        for (int i = 0; i < McpStore.MAX_TOKENS; i++) {
            McpStore.Created c = McpStore.create("t" + i, McpScope.READ, 0L);
            assertNotNull(c);
            if (first == null) first = c;
        }
        assertNull("full", McpStore.create("one more", McpScope.READ, 0L));
        assertTrue(McpStore.revoke(first.info.id));
        McpStore.Created last = McpStore.create("after revoke", McpScope.READ, T0 + 50);
        assertNotNull(last);
        assertNull("full again", McpStore.create("x", McpScope.READ, 0L));
        now.set(T0 + 50);
        assertNotNull("an expired one doesn't count", McpStore.create("y", McpScope.READ, 0L));
        assertEquals(McpStore.MAX_TOKENS, McpStore.list(T0 + 50).size());
    }

    @Test
    public void revokeAllCountsLiveTokens() {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created a = McpStore.create("a", McpScope.READ, 0L);
        assertNotNull(McpStore.create("b", McpScope.CONTROL, 0L));
        assertNotNull(McpStore.create("c", McpScope.READ, T0 + 10));
        now.set(T0 + 20);
        assertEquals("the expired one isn't counted", 2, McpStore.revokeAll());
        assertNull(McpStore.authenticate(a.token, "zrok", T0 + 21));
        assertTrue(McpStore.list(T0 + 21).isEmpty());
        assertEquals(0, McpStore.revokeAll());
    }

    @Test
    public void noTokenOnDisk() throws Exception {
        McpStore.Created c = McpStore.create("disk", McpScope.CONTROL, 0L);
        assertNotNull(c);
        String disk = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        assertFalse(disk.contains(c.token));
        assertFalse(disk.contains(c.token.substring(4)));
        assertFalse(disk.contains(c.token.substring(4, 24)));
        JSONObject row = onDisk().getJSONArray("tokens").getJSONObject(0);
        assertEquals(McpStore.hex(McpStore.sha256(c.token)), row.getString("h"));
        assertEquals(tag, row.getString("k"));
        assertFalse(c.toString().contains(c.token));
        assertEquals("no temp file left", 0, tempFiles());
    }

    @Test
    public void lastUsedIsWrittenAtMostEveryTenMinutes() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = McpStore.create("busy", McpScope.READ, 0L);
        assertNotNull(c);
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0 + 1));
        assertEquals("the first use is written", T0 + 1, usedOnDisk());
        assertNotNull(McpStore.authenticate(c.token, "tailscale", T0 + 60));
        assertEquals("not yet", T0 + 1, usedOnDisk());
        assertEquals("kept in memory", T0 + 60, McpStore.list(T0 + 61).get(0).lastUsedSec);
        assertEquals("tailscale", McpStore.list(T0 + 61).get(0).lastUsedLink);
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0 + 1 + McpStore.LAST_USED_PERSIST_SEC));
        assertEquals(T0 + 1 + McpStore.LAST_USED_PERSIST_SEC, usedOnDisk());
        // A newer use in memory survives a re-read of an older file.
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0 + 700));
        assertTrue(file.setLastModified(file.lastModified() - 5_000L));
        assertEquals(T0 + 700, McpStore.list(T0 + 701).get(0).lastUsedSec);
    }

    private long usedOnDisk() throws Exception {
        return onDisk().getJSONArray("tokens").getJSONObject(0).getLong("u");
    }

    @Test
    public void aDamagedFileFailsClosedUntilTheNextChange() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        assertTrue(McpStore.setControlAllowed(true));
        McpStore.Created c = McpStore.create("x", McpScope.CONTROL, 0L);
        assertNotNull(c);
        Files.write(file.toPath(), "{\"enabled\":tru".getBytes(StandardCharsets.UTF_8));
        McpStore.resetForTest();
        assertFalse(McpStore.isEnabled());
        assertFalse(McpStore.isControlAllowed());
        assertTrue(McpStore.list(T0).isEmpty());
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        // The next change replaces it with a valid file.
        assertTrue(McpStore.setEnabled(true));
        assertTrue(onDisk().getBoolean("enabled"));
        assertNull("its tokens are gone", McpStore.authenticate(c.token, "zrok", T0));

        Files.write(file.toPath(), "{\"enabled\":\"yes\",\"tokens\":[]}".getBytes(StandardCharsets.UTF_8));
        McpStore.resetForTest();
        assertFalse("a wrong type is damage too", McpStore.isEnabled());
        Files.write(file.toPath(), "[]".getBytes(StandardCharsets.UTF_8));
        McpStore.resetForTest();
        assertFalse(McpStore.isEnabled());
    }

    @Test
    public void badRowsAreSkippedNotFatal() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = McpStore.create("good", McpScope.READ, 0L);
        assertNotNull(c);
        JSONObject disk = onDisk();
        JSONArray rows = disk.getJSONArray("tokens");
        rows.put(new JSONObject().put("id", "nothex").put("h", "00").put("p", "read"));
        rows.put(new JSONObject().put("id", "0123456789ab").put("h", McpStore.hex(new byte[32]))
                .put("p", "admin").put("c", 1).put("e", 0).put("k", tag));
        rows.put("not an object");
        Files.write(file.toPath(), disk.toString().getBytes(StandardCharsets.UTF_8));
        McpStore.resetForTest();
        assertTrue(McpStore.isEnabled());
        assertEquals(1, McpStore.list(T0).size());
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0));
    }

    @Test
    public void anUnreadableFileFailsClosedAndNeverThrows() throws Exception {
        assertTrue(file.mkdir());
        assertFalse(McpStore.isEnabled());
        assertTrue(McpStore.list(T0).isEmpty());
        assertFalse("can't be written over a directory", McpStore.setEnabled(true));
        assertFalse(McpStore.isEnabled());
        assertNull(McpStore.create("x", McpScope.READ, 0L));
        assertEquals("can't be saved", -1, McpStore.revokeAll());
        assertFalse(McpStore.revoke("0123456789ab"));
    }

    @Test
    public void nothingIsSavedWhenTheFileCantBeMadeOwnerOnly() {
        McpStore.chmod = path -> {
            throw new IllegalStateException("cannot chmod");
        };
        assertNull(McpStore.create("x", McpScope.READ, 0L));
        assertFalse(McpStore.setEnabled(true));
        assertFalse(McpStore.isEnabled());
        assertFalse(file.exists());
        assertEquals("no temp file left", 0, tempFiles());
    }

    @Test
    public void turningOffTakesEffectEvenWhenItCantBeSaved() {
        assertTrue(McpStore.setEnabled(true));
        assertTrue(McpStore.setControlAllowed(true));
        McpStore.Created c = McpStore.create("x", McpScope.CONTROL, 0L);
        assertNotNull(c);
        McpStore.chmod = path -> {
            throw new IllegalStateException("disk gone");
        };
        assertFalse(McpStore.setControlAllowed(false));
        assertFalse(McpStore.isControlAllowed());
        assertFalse(McpStore.setEnabled(false));
        assertFalse(McpStore.isEnabled());
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        assertFalse(McpStore.revoke(c.info.id));
        assertTrue("revoked in memory", McpStore.list(T0).isEmpty());
    }

    @Test
    public void anOutsideChangeIsReadBack() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        JSONObject disk = onDisk().put("enabled", false).put("pad", "changed by hand");
        Files.write(file.toPath(), disk.toString().getBytes(StandardCharsets.UTF_8));
        assertFalse(McpStore.isEnabled());
        assertTrue(McpStore.setEnabled(true));
        assertTrue(McpStore.isEnabled());
        assertTrue(file.delete());
        assertFalse("a deleted file is the defaults", McpStore.isEnabled());
    }

    @Test
    public void labelsAreCleaned() {
        StringBuilder longer = new StringBuilder();
        for (int i = 0; i < 60; i++) longer.append('a');
        assertEquals(McpStore.MAX_LABEL, McpStore.cleanLabel(longer.toString()).length());
        assertEquals("Phone", McpStore.cleanLabel("\u202EPho\u0000ne\n"));
        assertEquals("", McpStore.cleanLabel(null));
        assertEquals("Auto \uD83D\uDE97", McpStore.cleanLabel("  Auto \uD83D\uDE97  "));
        McpStore.Created c = McpStore.create("line\u2028break\u0007", McpScope.READ, 0L);
        assertNotNull(c);
        assertEquals("linebreak", c.info.label);
        assertNull(McpStore.cleanLink("ZROK!"));
        assertEquals("zrok", McpStore.cleanLink(" ZROK "));
    }

    @Test
    public void concurrentUseIsSafe() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        final McpStore.Created c = McpStore.create("shared", McpScope.READ, 0L);
        assertNotNull(c);
        final java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Thread[] threads = new Thread[9];
        for (int i = 0; i < threads.length; i++) {
            final int n = i;
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                    for (int j = 0; j < 200; j++) {
                        if (n == 0) {
                            // Others come and go while the shared token is in use.
                            McpStore.Created other = McpStore.create("o" + j, McpScope.CONTROL, 0L);
                            if (other != null) McpStore.revoke(other.info.id);
                            McpStore.list(T0 + j);
                        } else if (McpStore.authenticate(c.token, "zrok", T0 + j * 10L) == null) {
                            refused.incrementAndGet();
                        }
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            threads[i].start();
        }
        start.countDown();
        for (Thread t : threads) t.join(30_000L);
        assertTrue(errors.toString(), errors.isEmpty());
        assertEquals(0, refused.get());
        assertEquals(1, McpStore.list(T0).size());
        McpStore.resetForTest();
        assertNotNull("the file is whole", McpStore.authenticate(c.token, "zrok", T0));
    }

    @Test
    public void tokensAndIdsAreRandom() {
        McpStore.Created a = McpStore.create("a", McpScope.READ, 0L);
        McpStore.Created b = McpStore.create("b", McpScope.READ, 0L);
        assertNotNull(a);
        assertNotNull(b);
        assertNotEquals(a.token, b.token);
        assertNotEquals(a.info.id, b.info.id);
    }
}
