package com.overdrive.app.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** A new device secret deletes the Shortcut tokens of every other one, so an older secret can't revive them. */
public class ShortcutTokensDropTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private String savedFile;
    private ShortcutTokens.Chmod savedChmod;

    @Before
    public void setUp() {
        savedFile = ShortcutTokens.file;
        savedChmod = ShortcutTokens.chmod;
        ShortcutTokens.file = new File(tmp.getRoot(), "tokens.json").getPath();
        ShortcutTokens.chmod = path -> { };
        ShortcutTokens.resetForTest();
    }

    @After
    public void tearDown() {
        ShortcutTokens.file = savedFile;
        ShortcutTokens.chmod = savedChmod;
        ShortcutTokens.resetForTest();
    }

    private static String secret() {
        return UUID.randomUUID().toString();
    }

    private static String fileText() throws Exception {
        return new String(Files.readAllBytes(new File(ShortcutTokens.file).toPath()), StandardCharsets.UTF_8);
    }

    private static void diskFull(boolean full) {
        ShortcutTokens.chmod = full ? path -> {
            throw new IllegalStateException("disk full");
        } : path -> { };
    }

    @Test
    public void aFailedCutIsRetriedOnTheNextUse() throws Exception {
        String older = secret();
        String newer = secret();
        String id = ShortcutTokens.register("phone", "climate", 100, 10_000, older);
        assertNotNull(id);
        diskFull(true);
        assertTrue(ShortcutTokens.dropOtherSecrets(newer));
        assertTrue("its write failed", fileText().contains(id));
        diskFull(false);
        assertEquals(0, ShortcutTokens.list(newer, 200).length());
        assertFalse("the next use wrote it", fileText().contains(id));
        ShortcutTokens.resetForTest();
        assertFalse(ShortcutTokens.isActive(id, "climate", older, 200));
    }

    @Test
    public void theRetryCutsWhatIsOnDiskNow() throws Exception {
        String older = secret();
        String newer = secret();
        String oldId = ShortcutTokens.register("old", "climate", 100, 10_000, older);
        assertNotNull(oldId);
        diskFull(true);
        assertTrue(ShortcutTokens.dropOtherSecrets(newer));
        diskFull(false);
        // Meanwhile another daemon wrote the file, adding a token of the current secret.
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        String newId = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        JSONObject root = new JSONObject(fileText());
        root.getJSONArray("tokens").put(new JSONObject().put("id", newId).put("l", "new").put("p", "climate")
                .put("c", 100).put("e", 10_000).put("k", ShortcutTokens.keyTag(newer)).put("u", 0));
        File f = new File(ShortcutTokens.file);
        Files.write(f.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(f.setLastModified(f.lastModified() + 2_000L));
        assertTrue(ShortcutTokens.isActive(newId, "climate", newer, 200));
        String after = fileText();
        assertTrue("the other daemon's write is kept", after.contains(newId));
        assertFalse(after.contains(oldId));
    }

    /** Only the main file's writes fail (its sidecar of dropped ids still lands). */
    private static void mainFails(boolean fail) {
        ShortcutTokens.chmod = fail ? path -> {
            if (!path.startsWith(ShortcutTokens.file + ".revoked")) throw new IllegalStateException("main file");
        } : path -> { };
    }

    @Test
    public void aFailedCutStaysCutWhenAnOlderSecretReturns() throws Exception {
        String older = secret();
        String newer = secret();
        String id = ShortcutTokens.register("phone", "climate", 100, 10_000, older);
        assertNotNull(id);
        mainFails(true);
        assertTrue("the new access code's cut can't be written", ShortcutTokens.dropOtherSecrets(newer));
        assertFalse("a restored backup brings the older secret back", ShortcutTokens.dropOtherSecrets(older));
        assertFalse(ShortcutTokens.isActive(id, "climate", older, 200));
        ShortcutTokens.resetForTest();
        assertFalse("after a restart too", ShortcutTokens.isActive(id, "climate", older, 200));
        mainFails(false);
        assertEquals(0, ShortcutTokens.list(older, 200).length());
        assertFalse(fileText().contains(id));
        assertFalse("the sidecar goes once the file is written", new File(ShortcutTokens.file + ".revoked").exists());
    }

    @Test
    public void aSidecarThisDaemonHasntMergedIsNeverDeleted() throws Exception {
        String older = secret();
        String newer = secret();
        String a = ShortcutTokens.register("a", "climate", 100, 10_000, older);
        assertNotNull(a);
        // Another daemon's token under the new secret, already in the file.
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        final String b = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        JSONObject root = new JSONObject(fileText());
        root.getJSONArray("tokens").put(new JSONObject().put("id", b).put("l", "b").put("p", "climate")
                .put("c", 100).put("e", 10_000).put("k", ShortcutTokens.keyTag(newer)).put("u", 0));
        File f = new File(ShortcutTokens.file);
        Files.write(f.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(f.setLastModified(f.lastModified() + 2_000L));
        final File side = new File(ShortcutTokens.file + ".revoked");
        final java.util.concurrent.atomic.AtomicBoolean meddle = new java.util.concurrent.atomic.AtomicBoolean(true);
        final String gone = a;
        ShortcutTokens.chmod = path -> {
            // While this daemon writes its main file, the other one drops its own token in the sidecar.
            if (!path.startsWith(side.getPath()) && meddle.getAndSet(false)) {
                Files.write(side.toPath(), new JSONObject().put("v", 1)
                        .put("ids", new org.json.JSONArray().put(gone).put(b)).toString()
                        .getBytes(StandardCharsets.UTF_8));
            }
        };
        assertTrue(ShortcutTokens.dropOtherSecrets(newer));
        assertTrue("not merged here yet, so kept", side.isFile());
        assertEquals("the next use merges it", 0, ShortcutTokens.list(newer, 200).length());
        assertFalse(fileText().contains(b));
        assertFalse(side.exists());
    }

    @Test
    public void oldTempFilesAreRemovedAtTheFirstWrite() throws Exception {
        File stale = new File(ShortcutTokens.file + ".p-dead.tmp");
        File fresh = new File(ShortcutTokens.file + ".p-busy.tmp");
        Files.write(stale.toPath(), new byte[] {1});
        Files.write(fresh.toPath(), new byte[] {1});
        assertTrue(stale.setLastModified(System.currentTimeMillis() - 5 * 60_000L));
        assertNotNull(ShortcutTokens.register("a", "climate", 100, 10_000, secret()));
        assertFalse(stale.exists());
        assertTrue("another write may still be using it", fresh.exists());
    }

    @Test
    public void everyWriteUsesItsOwnTempFile() {
        final List<String> temps = new ArrayList<>();
        ShortcutTokens.chmod = temps::add;
        assertNotNull(ShortcutTokens.register("a", "climate", 100, 10_000, secret()));
        assertNotNull(ShortcutTokens.register("b", "climate", 100, 10_000, secret()));
        assertEquals(2, temps.size());
        for (String t : temps) {
            assertTrue(t, t.startsWith(ShortcutTokens.file + ".") && t.endsWith(".tmp"));
            assertFalse(t.equals(ShortcutTokens.file + ".tmp"));
        }
        assertFalse(temps.get(0).equals(temps.get(1)));
    }

    @Test
    public void anOlderSecretComingBackDoesntReviveItsTokens() {
        String older = secret();
        String newer = secret();
        String id = ShortcutTokens.register("phone", "climate", 100, 10_000, older);
        assertNotNull(id);
        assertTrue("a new access code", ShortcutTokens.dropOtherSecrets(newer));
        assertFalse("a restored backup brings the older secret back", ShortcutTokens.isActive(id, "climate", older, 200));
        assertEquals(0, ShortcutTokens.list(older, 200).length());
        ShortcutTokens.resetForTest();
        assertFalse("after a restart too", ShortcutTokens.isActive(id, "climate", older, 200));
    }

    @Test
    public void theCurrentSecretsTokensStay() {
        String current = secret();
        String id = ShortcutTokens.register("phone", "climate", 100, 10_000, current);
        assertNotNull(id);
        assertFalse(ShortcutTokens.dropOtherSecrets(current));
        assertFalse(ShortcutTokens.dropOtherSecrets(""));
        assertFalse(ShortcutTokens.dropOtherSecrets(null));
        assertTrue(ShortcutTokens.isActive(id, "climate", current, 200));
        assertEquals(1, ShortcutTokens.list(current, 200).length());
    }
}
