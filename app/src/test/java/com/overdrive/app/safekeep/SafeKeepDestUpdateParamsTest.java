package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;

/**
 * dest/update keeps a destination's stored credentials, so it must not move the destination:
 * a new url/host would send the saved password or keys to that server. The web page only ever
 * re-pins the server's certificate or SSH host key through it; moving a destination is
 * a separate reconfigure operation with fresh credentials and a new ledger identity.
 */
public class SafeKeepDestUpdateParamsTest {

    @Test
    public void keepsTheCertificatePinThePageSends() throws Exception {
        JSONObject p = SafeKeepApi.pinParamsOnly(new JSONObject().put("certSha256", "ab12"));
        assertEquals(1, p.length());
        assertEquals("ab12", p.getString("certSha256"));
    }

    @Test
    public void keepsTheHostKeyPinThePageSends() throws Exception {
        JSONObject p = SafeKeepApi.pinParamsOnly(new JSONObject()
                .put("hostKeySha256", "cd34").put("hostKeyBlob", "AAAA"));
        assertEquals(2, p.length());
        assertEquals("cd34", p.getString("hostKeySha256"));
        assertEquals("AAAA", p.getString("hostKeyBlob"));
    }

    @Test
    public void dropsEveryKeyThatPicksTheServer() throws Exception {
        JSONObject p = SafeKeepApi.pinParamsOnly(new JSONObject()
                .put("url", "https://attacker.example/dav/")
                .put("endpoint", "https://attacker.example")
                .put("server", "https://attacker.example")
                .put("host", "attacker.example")
                .put("port", 2222)
                .put("bucket", "b")
                .put("region", "r")
                .put("certSha256", "ab12"));
        assertEquals(1, p.length());
        assertFalse(p.has("url"));
        assertFalse(p.has("host"));
    }

    @Test
    public void nothingLeftMeansNoParamsPatch() throws Exception {
        assertNull(SafeKeepApi.pinParamsOnly(new JSONObject().put("url", "https://attacker.example")));
        assertNull(SafeKeepApi.pinParamsOnly(null));
    }

    @Test
    public void reconfigureDropsOldPinsAndRejectsUnrelatedParams() throws Exception {
        JSONObject old = new JSONObject().put("hostKeySha256", "old");
        JSONObject p = SafeKeepApi.connectionParams("sftp", old, new JSONObject()
                .put("host", "nas.example").put("port", 2222).put("rootPath", "/backup")
                .put("hostKeySha256", "untrusted").put("password", "not-a-param"));
        assertEquals("nas.example", p.getString("host"));
        assertEquals(2222, p.getInt("port"));
        assertFalse(p.has("hostKeySha256"));
        assertFalse(p.has("password"));
    }

    @Test
    public void reconfigureKeepsPinsOnlyForSameEndpoint() throws Exception {
        JSONObject old = new JSONObject().put("host", "NAS.example").put("hostKeySha256", "old")
                .put("hostKeyBlob", "blob");
        JSONObject input = new JSONObject().put("host", "nas.example").put("port", 22);
        assertEquals("old", SafeKeepApi.connectionParams("sftp", old, input).getString("hostKeySha256"));
        assertFalse(SafeKeepApi.connectionParams("sftp", old, input.put("port", 2222)).has("hostKeySha256"));
        JSONObject dav = new JSONObject().put("url", "https://NAS.example/dav").put("certSha256", "old");
        JSONObject moved = new JSONObject().put("url", "https://nas.example:443/new");
        assertEquals("old", SafeKeepApi.connectionParams("webdav", dav, moved).getString("certSha256"));
        assertFalse(SafeKeepApi.connectionParams("webdav", dav, moved.put("url", "https://nas.example:444/new")).has("certSha256"));
    }

    @Test
    public void replacementMovesQueueAndClearsRemoteStateOnlyAfterSave() throws Exception {
        Ledger ledger = new Ledger("jdbc:h2:mem:reconfigure");
        assertTrue(ledger.open());
        try {
            Ledger.Item item = new Ledger.Item();
            item.destId = "old";
            item.lane = "archive";
            item.kind = "DVR_CLIP";
            item.logicalKey = "f/dvr_clip.mp4";
            item.localPath = "/clips/dvr_clip.mp4";
            item.remotePath = "old/OverDrive/Car/Dashcam/dvr_clip.mp4";
            item.manual = true;
            long pending = ledger.insertIfAbsent(item);
            assertTrue(pending > 0);
            ledger.markActive(pending);
            ledger.saveSession(pending, "{}", 12);
            ledger.saveCrypt(pending, "{}");
            item.logicalKey = "f/done.mp4";
            long done = ledger.insertIfAbsent(item);
            ledger.markDone(done, "remote", null, null, 1);
            assertFalse(ledger.replaceConnection("old", "new", "old", "new", () -> false));
            assertEquals("old", ledger.get(pending).destId);
            assertEquals("{}", ledger.get(pending).sessionJson);
            assertTrue(ledger.replaceConnection("old", "new", "old", "new", () -> true));
            Ledger.Item moved = ledger.get(pending);
            assertEquals("new", moved.destId);
            assertEquals(Ledger.PENDING, moved.state);
            assertEquals("new/OverDrive/Car/Dashcam/dvr_clip.mp4", moved.remotePath);
            assertEquals(item.localPath, moved.localPath);
            assertTrue(moved.manual);
            assertNull(moved.sessionJson);
            assertNull(moved.cryptJson);
            assertEquals(0, moved.bytesConfirmed);
            assertTrue(ledger.hasOpenRowForPath(item.localPath));
            assertNull(ledger.get(done));
        } finally {
            ledger.close();
        }
    }

    @Test
    public void oldSessionCleanupStopsStartingCallsWhenBudgetExpires() {
        Ledger.Item first = new Ledger.Item();
        Ledger.Item second = new Ledger.Item();
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1);
        java.util.List<Ledger.Item> attempted = new java.util.ArrayList<>();
        ConnectionCleanup.run(java.util.Arrays.asList(first, second), 3, clock::get, item -> {
            attempted.add(item);
            clock.set(3);
        });
        assertEquals(java.util.Collections.singletonList(first), attempted);
    }

    @Test
    public void connectionPathChangesPrefixWithoutChangingObjectName() {
        assertEquals("new/overdrive/v1/car/trips/123.json.age",
                Ledger.connectionPath("old/overdrive/v1/car/trips/123.json.age", "/old/", "/new/"));
        assertEquals("OverDrive/Car/Events/clip.mp4",
                Ledger.connectionPath("old/OverDrive/Car/Events/clip.mp4", "old", ""));
    }

    @Test(expected = IllegalStateException.class)
    public void reconfigureCannotRedirectNextcloudTokens() throws Exception {
        SafeKeepApi.connectionParams("webdav", new JSONObject().put("mode", "nextcloud"),
                new JSONObject().put("url", "https://nas.example/dav"));
    }

    @Test(expected = IllegalStateException.class)
    public void reconfigureRejectsInvalidPort() throws Exception {
        SafeKeepApi.connectionParams("sftp", new JSONObject(),
                new JSONObject().put("host", "nas.example").put("port", 70000));
    }

    @Test(expected = org.json.JSONException.class)
    public void reconfigureRequiresExplicitPasswordForWebdav() throws Exception {
        SafeKeepApi.connectionSecrets("webdav", new JSONObject().put("username", "backup"));
    }

    @Test
    public void reconfigureOnlyStoresNewProtocolCredentials() throws Exception {
        JSONObject s = SafeKeepApi.connectionSecrets("smb", new JSONObject()
                .put("username", "backup").put("domain", "LAN").put("password", "")
                .put("refreshToken", "not-an-smb-field"));
        assertEquals("backup", s.getString("username"));
        assertEquals("LAN", s.getString("domain"));
        assertTrue(s.has("password"));
        assertFalse(s.has("refreshToken"));
    }

    @Test
    public void reconfigureReplacesIdentityButPreservesSettingsAndAllRoutes() throws Exception {
        JSONObject retention = new JSONObject().put("eventsDays", 180);
        JSONObject encryption = new JSONObject().put("mode", "age");
        JSONObject d = new JSONObject().put("id", "old").put("type", "smb").put("name", "NAS")
                .put("enabled", false).put("layout", "human").put("retention", retention)
                .put("encryption", encryption).put("params", new JSONObject().put("host", "old.example"));
        JSONArray routes = new JSONArray()
                .put(new JSONObject().put("lane", "evidence").put("dest", new JSONArray().put("old").put("other")))
                .put(new JSONObject().put("lane", "settings").put("dest", new JSONArray().put("old")));
        JSONObject section = new JSONObject().put("destinations", new JSONArray().put(d)).put("routes", routes);
        SafeKeepAdmin.replaceConnection(section, "old", "new", "smb",
                new JSONObject().put("host", "new.example"), "direct");
        assertEquals(1, section.getJSONArray("destinations").length());
        assertEquals("new", d.getString("id"));
        assertEquals("NAS", d.getString("name"));
        assertFalse(d.getBoolean("enabled"));
        assertEquals("human", d.getString("layout"));
        assertEquals(retention, d.getJSONObject("retention"));
        assertEquals(encryption, d.getJSONObject("encryption"));
        assertEquals("new.example", d.getJSONObject("params").getString("host"));
        assertEquals("new", routes.getJSONObject(0).getJSONArray("dest").getString(0));
        assertEquals("other", routes.getJSONObject(0).getJSONArray("dest").getString(1));
        assertEquals("new", routes.getJSONObject(1).getJSONArray("dest").getString(0));
    }

    @Test
    public void reconfigureUpdatesGeneratedName() throws Exception {
        JSONObject old = new JSONObject().put("host", "old.example");
        JSONObject dest = new JSONObject().put("id", "old").put("type", "smb")
                .put("params", old).put("name", SafeKeepApi.defaultName("smb", old));
        JSONObject section = new JSONObject().put("destinations", new JSONArray().put(dest));
        SafeKeepAdmin.replaceConnection(section, "old", "new", "smb",
                new JSONObject().put("host", "new.example"), "direct");
        assertEquals("SMB · new.example", dest.getString("name"));
    }

    @Test(expected = IllegalStateException.class)
    public void reconfigureRejectsAStaleDestinationId() throws Exception {
        SafeKeepAdmin.replaceConnection(new JSONObject(), "old", "new", "smb", new JSONObject(), "direct");
    }
}
