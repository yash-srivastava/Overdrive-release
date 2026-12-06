package com.overdrive.app.auth;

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
import java.util.Base64;

/** #1483: Shortcut tokens are climate-only, revocable, bound to the secret, and never sessions. */
public class ShortcutTokenTest {

    private static final String DEVICE = "BYD-TEST";
    private static final String SECRET = "s3cr3t-device-key";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private String savedFile;
    private ShortcutTokens.Chmod savedChmod;

    @Before
    public void setUp() throws Exception {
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

    private static String mint(String jti, long iat, long exp) throws Exception {
        return ShortcutTokenCodec.mint(DEVICE, SECRET, jti, ShortcutTokenCodec.SCOPE_CLIMATE, iat, exp);
    }

    @Test
    public void codecVerifiesSignatureDeviceExpiryAndType() throws Exception {
        String token = mint("abcdefghijklmnopqrstuv", 100, 1000);
        assertEquals("SCT", ShortcutTokenCodec.typOf(token));
        ShortcutTokenCodec.Claims c = ShortcutTokenCodec.verify(token, DEVICE, SECRET, 500);
        assertNotNull(c);
        assertEquals("climate", c.scope);
        assertNull("expired", ShortcutTokenCodec.verify(token, DEVICE, SECRET, 1000));
        assertNull("wrong secret", ShortcutTokenCodec.verify(token, DEVICE, "other", 500));
        assertNull("wrong device", ShortcutTokenCodec.verify(token, "BYD-OTHER", SECRET, 500));
        String[] p = token.split("\\.");
        String forged = p[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                new JSONObject().put("sub", DEVICE).put("scope", "all").put("jti", "x")
                        .put("exp", 9999).toString().getBytes(StandardCharsets.UTF_8)) + "." + p[2];
        assertNull("tampered payload", ShortcutTokenCodec.verify(forged, DEVICE, SECRET, 500));
    }

    @Test
    public void onlySessionTypedTokensAreSessions() throws Exception {
        assertTrue(AuthManager.isSessionTokenType("JWT"));
        assertFalse(AuthManager.isSessionTokenType("SCT"));
        assertFalse(AuthManager.isSessionTokenType("THM"));
        assertFalse(AuthManager.isSessionTokenType(null));
        // validateJwt reads the type from the header of the token it was given.
        String thm = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"alg\":\"HS256\",\"typ\":\"THM\"}".getBytes(StandardCharsets.UTF_8)) + ".e30.sig";
        assertEquals("THM", ShortcutTokenCodec.typOf(thm));
        assertEquals("SCT", ShortcutTokenCodec.typOf("Bearer " + mint("abcdefghijklmnopqrstuv", 1, 2)));
    }

    @Test
    public void storeRegistersRevokesAndBindsToTheSecret() throws Exception {
        String id = ShortcutTokens.register("My iPhone", "climate", 100, 10_000, SECRET);
        assertNotNull(id);
        assertTrue(ShortcutTokens.isActive(id, "climate", SECRET, 200));
        assertFalse("other scope", ShortcutTokens.isActive(id, "doors", SECRET, 200));
        assertFalse("secret regenerated", ShortcutTokens.isActive(id, "climate", "new-secret", 200));
        assertFalse("expired", ShortcutTokens.isActive(id, "climate", SECRET, 10_000));
        JSONArray list = ShortcutTokens.list(SECRET, 200);
        assertEquals(1, list.length());
        assertFalse("never the token", list.getJSONObject(0).has("token"));
        assertEquals("My iPhone", list.getJSONObject(0).getString("label"));
        // Survives a restart (re-read from the file).
        ShortcutTokens.resetForTest();
        assertTrue(ShortcutTokens.isActive(id, "climate", SECRET, 300));
        assertTrue(ShortcutTokens.revoke(id));
        assertFalse(ShortcutTokens.isActive(id, "climate", SECRET, 300));
    }

    @Test
    public void storeFailsClosed() throws Exception {
        for (int i = 0; i < ShortcutTokens.MAX_TOKENS; i++) {
            assertNotNull(ShortcutTokens.register("t" + i, "climate", 100, 10_000, SECRET));
        }
        assertNull("full", ShortcutTokens.register("one more", "climate", 100, 10_000, SECRET));
        ShortcutTokens.resetForTest();
        ShortcutTokens.file = new File(tmp.getRoot(), "fresh.json").getPath();
        ShortcutTokens.chmod = path -> { throw new IllegalStateException("cannot chmod"); };
        assertNull("can't make it owner-only", ShortcutTokens.register("x", "climate", 100, 10_000, SECRET));
        assertFalse(new File(ShortcutTokens.file).exists());
        assertNull(ShortcutTokens.register("x", "climate", 100, 10_000, ""));
    }
}
