package com.overdrive.app.keygrab;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class KeyGrabBridgeHelloTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef"; // gitleaks:allow (test token)

    @Test
    public void acceptsOnlyTheSessionToken() {
        assertTrue(KeyGrabBridge.helloMatches("H " + TOKEN, TOKEN));
        assertFalse(KeyGrabBridge.helloMatches("H " + TOKEN.replace('f', 'e'), TOKEN));
        assertFalse(KeyGrabBridge.helloMatches("H", TOKEN));
        assertFalse(KeyGrabBridge.helloMatches("H ", TOKEN));
        assertFalse(KeyGrabBridge.helloMatches("K 87 1 0", TOKEN));
        assertFalse(KeyGrabBridge.helloMatches(null, TOKEN));
    }

    @Test
    public void refusesWithoutATokenFromTheDaemon() {
        // No grab session (or the token fetch failed): nothing listening on the port is trusted.
        assertFalse(KeyGrabBridge.helloMatches("H " + TOKEN, null));
        assertFalse(KeyGrabBridge.helloMatches("H ", ""));
    }

    @Test
    public void readsLinesUpToTheCap() throws Exception {
        java.io.InputStream in = new java.io.ByteArrayInputStream("H abc\r\nK 87 1 0\n".getBytes("US-ASCII"));
        org.junit.Assert.assertEquals("H abc", KeyGrabBridge.readLine(in, 128));
        org.junit.Assert.assertEquals("K 87 1 0", KeyGrabBridge.readLine(in, 64));
        org.junit.Assert.assertNull(KeyGrabBridge.readLine(in, 64));
    }

    @Test(expected = java.io.IOException.class)
    public void aLineOverTheCapEndsTheConnection() throws Exception {
        byte[] big = new byte[10_000];
        java.util.Arrays.fill(big, (byte) 'x');
        KeyGrabBridge.readLine(new java.io.ByteArrayInputStream(big), KeyGrabBridge.MAX_HELLO_BYTES);
    }
}
