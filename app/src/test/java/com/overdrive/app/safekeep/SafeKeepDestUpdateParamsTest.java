package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

/**
 * dest/update keeps a destination's stored credentials, so it must not move the destination:
 * a new url/host would send the saved password or keys to that server. The web page only ever
 * re-pins the server's certificate or SSH host key through it; moving a destination is
 * remove + add, which asks for the credentials again.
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
}
