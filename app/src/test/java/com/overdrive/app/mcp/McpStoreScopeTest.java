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
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A token's scope changes in place, only for a live token. As for the switches, vehicle control is given only once
 * written; read-only holds at once and is kept like a sign-out while its write fails.
 */
public class McpStoreScopeTest {

    private static final long T0 = 1_800_000_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final McpStore.ScopeChange.Outcome OK = McpStore.ScopeChange.Outcome.OK;
    private static final McpStore.ScopeChange.Outcome PENDING = McpStore.ScopeChange.Outcome.PENDING;
    private static final McpStore.ScopeChange.Outcome NOT_SAVED = McpStore.ScopeChange.Outcome.NOT_SAVED;

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File file;
    private String tag;
    private final AtomicLong now = new AtomicLong(T0);
    /** Only the main file's writes fail (its sidecar still lands). */
    private final AtomicBoolean mainFails = new AtomicBoolean(false);
    /** Every write fails, the sidecar's too. */
    private final AtomicBoolean allFail = new AtomicBoolean(false);

    @Before
    public void setUp() {
        file = new File(tmp.getRoot(), "mcp.json");
        tag = randomTag();
        McpStore.useForTest(file.getPath(), tag);
        McpStore.clock = now::get;
        McpStore.chmod = path -> {
            if (allFail.get() || (mainFails.get() && !path.startsWith(sidecar().getPath()))) {
                throw new IllegalStateException("not writable");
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

    private String scopeOnDisk() throws Exception {
        JSONObject root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        return root.getJSONArray("tokens").getJSONObject(0).getString("p");
    }

    private File sidecar() {
        return new File(file.getPath() + ".revoked");
    }

    private JSONObject sidecarJson() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(sidecar().toPath()), StandardCharsets.UTF_8));
    }

    private McpStore.Created token(McpScope scope, long expiresSec) {
        McpStore.Created c = McpStore.create("phone", scope, expiresSec);
        assertNotNull(c);
        return c;
    }

    private static McpScope scopeOf(McpStore.Created c) {
        McpStore.TokenInfo info = McpStore.authenticate(c.token, "zrok", T0 + 1);
        assertNotNull(info);
        return info.scope;
    }

    @Test
    public void raisedAndLoweredInPlaceKeepingEverythingElse() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.READ, T0 + 1_000);
        assertNotNull(McpStore.authenticate(c.token, "zrok", T0 + 5));
        McpStore.ScopeChange up = McpStore.setScope(c.info.id, McpScope.CONTROL, T0 + 10);
        assertEquals(OK, up.outcome);
        assertEquals(McpScope.CONTROL, up.info.scope);
        assertEquals(c.info.id, up.info.id);
        assertEquals("phone", up.info.label);
        assertEquals(c.info.createdSec, up.info.createdSec);
        assertEquals(T0 + 1_000, up.info.expiresSec);
        assertEquals(T0 + 5, up.info.lastUsedSec);
        assertEquals("zrok", up.info.lastUsedLink);
        assertEquals("the same token, now with control", McpScope.CONTROL,
                McpStore.authenticate(c.token, "zrok", T0 + 20).scope);
        assertEquals("control", scopeOnDisk());

        McpStore.resetForTest();
        McpStore.TokenInfo back = McpStore.list(T0 + 30).get(0);
        assertEquals(McpScope.CONTROL, back.scope);
        assertEquals(T0 + 1_000, back.expiresSec);
        assertEquals("the last use the change wrote (later ones are written on a throttle)", T0 + 5,
                back.lastUsedSec);
        assertEquals("zrok", back.lastUsedLink);

        McpStore.ScopeChange down = McpStore.setScope(c.info.id, McpScope.READ, T0 + 40);
        assertEquals(OK, down.outcome);
        assertEquals(McpScope.READ, down.info.scope);
        McpStore.resetForTest();
        assertEquals(McpScope.READ, McpStore.authenticate(c.token, "zrok", T0 + 50).scope);
        assertEquals(T0 + 1_000, McpStore.list(T0 + 50).get(0).expiresSec);
        assertFalse(McpStore.hasUnsavedChanges());
        assertFalse(sidecar().exists());
    }

    @Test
    public void onlyALiveTokenChanges() {
        assertTrue(McpStore.setEnabled(true));
        byte[] raw = new byte[6];
        RANDOM.nextBytes(raw);
        McpStore.ScopeChange.Outcome notFound = McpStore.ScopeChange.Outcome.NOT_FOUND;
        assertEquals(notFound, McpStore.setScope(McpStore.hex(raw), McpScope.CONTROL, T0).outcome);
        assertEquals(notFound, McpStore.setScope("../etc", McpScope.CONTROL, T0).outcome);
        assertEquals(notFound, McpStore.setScope(null, McpScope.CONTROL, T0).outcome);
        assertNull(McpStore.setScope(null, McpScope.CONTROL, T0).info);

        McpStore.Created expired = token(McpScope.READ, T0 + 100);
        assertEquals("expired", notFound, McpStore.setScope(expired.info.id, McpScope.CONTROL, T0 + 100).outcome);

        McpStore.Created revoked = token(McpScope.READ, 0L);
        assertTrue(McpStore.revoke(revoked.info.id));
        assertEquals("signed out", notFound, McpStore.setScope(revoked.info.id, McpScope.CONTROL, T0).outcome);

        McpStore.Created old = token(McpScope.READ, 0L);
        final String newer = randomTag();
        McpStore.keyTags = () -> newer;
        assertEquals("another secret's", notFound, McpStore.setScope(old.info.id, McpScope.CONTROL, T0).outcome);
    }

    @Test
    public void nothingChangesWhileTheFileCantBeRead() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.READ, 0L);
        byte[] good = Files.readAllBytes(file.toPath());
        assertTrue(file.delete());
        assertTrue(file.mkdir());
        McpStore.ScopeChange change = McpStore.setScope(c.info.id, McpScope.CONTROL, T0);
        assertEquals(McpStore.ScopeChange.Outcome.UNAVAILABLE, change.outcome);
        assertNull(change.info);
        assertTrue(file.delete());
        Files.write(file.toPath(), good);
        assertEquals(McpScope.READ, scopeOf(c));

        McpStore.keyTags = () -> null;
        assertEquals("no device secret yet", McpStore.ScopeChange.Outcome.UNAVAILABLE,
                McpStore.setScope(c.info.id, McpScope.CONTROL, T0).outcome);
    }

    @Test
    public void controlIsGivenOnlyOnceWritten() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.READ, 0L);
        mainFails.set(true);
        McpStore.ScopeChange up = McpStore.setScope(c.info.id, McpScope.CONTROL, T0);
        assertEquals("reported", NOT_SAVED, up.outcome);
        assertEquals("still read-only", McpScope.READ, up.info.scope);
        assertFalse("nothing waits to be written", McpStore.hasUnsavedChanges());
        assertEquals("read", scopeOnDisk());
        assertFalse(sidecar().exists());
        assertEquals(McpScope.READ, McpStore.list(T0).get(0).scope);
        assertEquals(McpScope.READ, scopeOf(c));
        McpStore.resetForTest();
        assertEquals(McpScope.READ, scopeOf(c));

        mainFails.set(false);
        assertEquals(OK, McpStore.setScope(c.info.id, McpScope.CONTROL, T0).outcome);
        assertEquals("control", scopeOnDisk());
    }

    @Test
    public void aFailedLoweringHoldsIsRetriedAndKeptAcrossARestart() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.CONTROL, 0L);
        mainFails.set(true);
        McpStore.ScopeChange down = McpStore.setScope(c.info.id, McpScope.READ, T0);
        assertEquals("reported", PENDING, down.outcome);
        assertEquals(McpScope.READ, down.info.scope);
        assertEquals("in force at once", McpScope.READ, scopeOf(c));
        assertTrue(McpStore.hasUnsavedChanges());
        assertEquals("control", scopeOnDisk());
        assertEquals(c.info.id, sidecarJson().getJSONArray("readOnly").getString(0));
        assertEquals("asking again is the retry", PENDING,
                McpStore.setScope(c.info.id, McpScope.READ, T0).outcome);

        McpStore.resetForTest();
        assertEquals("a restart doesn't undo it", McpScope.READ, scopeOf(c));
        assertEquals(McpScope.READ, McpStore.list(T0).get(0).scope);

        mainFails.set(false);
        McpStore.isEnabled();
        assertEquals("every check wrote it again", "read", scopeOnDisk());
        assertFalse(McpStore.hasUnsavedChanges());
        assertFalse(sidecar().exists());
        McpStore.resetForTest();
        assertEquals(McpScope.READ, scopeOf(c));
        assertEquals(OK, McpStore.setScope(c.info.id, McpScope.READ, T0).outcome);
    }

    @Test
    public void aFailedRaiseKeepsAnEarlierLowering() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.CONTROL, 0L);
        mainFails.set(true);
        assertEquals(PENDING, McpStore.setScope(c.info.id, McpScope.READ, T0).outcome);
        McpStore.ScopeChange up = McpStore.setScope(c.info.id, McpScope.CONTROL, T0);
        assertEquals(NOT_SAVED, up.outcome);
        assertEquals(McpScope.READ, up.info.scope);
        assertEquals(McpScope.READ, scopeOf(c));
        assertTrue(McpStore.hasUnsavedChanges());
        assertEquals(c.info.id, sidecarJson().getJSONArray("readOnly").getString(0));

        McpStore.resetForTest();
        assertEquals("the file still says control, the kept lowering wins", McpScope.READ, scopeOf(c));
        mainFails.set(false);
        McpStore.isEnabled();
        assertEquals("read", scopeOnDisk());
    }

    @Test
    public void aLoweringOutlastsAnUnreadableFile() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.CONTROL, 0L);
        byte[] withControl = Files.readAllBytes(file.toPath());
        mainFails.set(true);
        assertEquals(PENDING, McpStore.setScope(c.info.id, McpScope.READ, T0).outcome);
        mainFails.set(false);

        // A restart while the file can't be read: no tokens at all, and the lowering is kept for later.
        assertTrue(file.delete());
        assertTrue(file.mkdir());
        McpStore.resetForTest();
        assertTrue(McpStore.list(T0).isEmpty());
        assertTrue(McpStore.isUnreadable());
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        McpStore.resetForTest();
        McpStore.list(T0);

        assertTrue(file.delete());
        Files.write(file.toPath(), withControl);
        assertEquals("read again: still read-only", McpScope.READ, scopeOf(c));
        assertEquals("read", scopeOnDisk());
        assertFalse(sidecar().exists());
    }

    @Test
    public void aKeptLoweringOnlyEverLowers() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.READ, 0L);
        // A sidecar left behind after its lowering was written (a crash before it was deleted).
        Files.write(sidecar().toPath(), new JSONObject().put("v", 1).put("ids", new JSONArray())
                .put("readOnly", new JSONArray().put(c.info.id)).toString().getBytes(StandardCharsets.UTF_8));
        McpStore.resetForTest();
        assertEquals(McpScope.READ, scopeOf(c));
        assertFalse("the first check wrote it and let it go", sidecar().exists());
        assertEquals(OK, McpStore.setScope(c.info.id, McpScope.CONTROL, T0).outcome);
        McpStore.resetForTest();
        assertEquals("the newer change stays", McpScope.CONTROL, scopeOf(c));
    }

    @Test
    public void withNothingWritableALoweringStillHoldsAndIsRetried() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.CONTROL, 0L);
        allFail.set(true);
        assertEquals(PENDING, McpStore.setScope(c.info.id, McpScope.READ, T0).outcome);
        assertEquals(McpScope.READ, scopeOf(c));
        assertFalse(sidecar().exists());
        allFail.set(false);
        McpStore.isEnabled();
        assertEquals("read", scopeOnDisk());
    }

    @Test
    public void aSignOutWinsOverAKeptLowering() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created c = token(McpScope.CONTROL, 0L);
        mainFails.set(true);
        assertEquals(PENDING, McpStore.setScope(c.info.id, McpScope.READ, T0).outcome);
        assertFalse(McpStore.revoke(c.info.id));
        assertEquals(0, sidecarJson().getJSONArray("readOnly").length());
        McpStore.resetForTest();
        assertNull(McpStore.authenticate(c.token, "zrok", T0));
        mainFails.set(false);
        McpStore.isEnabled();
        assertTrue(McpStore.list(T0).isEmpty());
        assertFalse(sidecar().exists());
    }

    @Test
    public void anUnchangedScopeWritesNothing() throws Exception {
        assertTrue(McpStore.setEnabled(true));
        McpStore.Created r = token(McpScope.READ, 0L);
        McpStore.Created w = token(McpScope.CONTROL, 0L);
        assertTrue(file.setLastModified(file.lastModified() - 5_000L));
        long touched = file.lastModified();
        McpStore.ScopeChange same = McpStore.setScope(r.info.id, McpScope.READ, T0);
        assertEquals(OK, same.outcome);
        assertEquals(McpScope.READ, same.info.scope);
        assertEquals(OK, McpStore.setScope(w.info.id, McpScope.CONTROL, T0).outcome);
        assertEquals(touched, file.lastModified());
    }
}
