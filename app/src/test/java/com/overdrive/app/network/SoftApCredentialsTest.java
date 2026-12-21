package com.overdrive.app.network;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** #2524: the hotspot name and passphrase from Android's SoftApConfiguration and the daemon's answer. */
public class SoftApCredentialsTest {

    /** The getters a SoftApConfiguration offers on Android 11-13. */
    public static class Config {
        private final String ssid;
        private final Object wifiSsid;
        private final String passphrase;

        Config(String ssid, Object wifiSsid, String passphrase) {
            this.ssid = ssid;
            this.wifiSsid = wifiSsid;
            this.passphrase = passphrase;
        }

        public String getSsid() { return ssid; }
        public Object getWifiSsid() { return wifiSsid; }
        public String getPassphrase() { return passphrase; }
    }

    /** A WifiSsid prints the name in quotes. */
    public static class QuotedName {
        private final String name;
        QuotedName(String name) { this.name = name; }
        @Override public String toString() { return "\"" + name + "\""; }
    }

    @Test
    public void readsTheNameAndPassphrase() {
        SoftApCredentials.Result r = SoftApCredentials.fromConfiguration(new Config("SEALION7_1234", null, "secret-pass"));
        assertEquals("SEALION7_1234", r.ssid);
        assertEquals("secret-pass", r.passphrase);
        assertNull(r.failure);
    }

    @Test
    public void fallsBackToTheWifiSsidWithoutItsQuotes() {
        SoftApCredentials.Result r = SoftApCredentials.fromConfiguration(new Config(null, new QuotedName("Car AP"), null));
        assertEquals("Car AP", r.ssid);
        assertEquals("", r.passphrase); // an open hotspot has no passphrase
    }

    @Test
    public void maskedOrUnknownValuesAreEmpty() {
        assertEquals("", SoftApCredentials.clean("*"));
        assertEquals("", SoftApCredentials.clean("<unknown ssid>"));
        assertEquals("", SoftApCredentials.clean(null));
        assertEquals("name", SoftApCredentials.clean("  \"name\" "));
    }

    @Test
    public void readsTheDaemonAnswer() {
        String body = "{\"success\":true,\"status\":{\"activeSsid\":\"SEALION7_1234\",\"activePassword\":\"secret-pass\",\"ssid\":\"x\"}}";
        SoftApCredentials.Result r = SoftApCredentials.fromHotspotStatus(body);
        assertEquals("SEALION7_1234", r.ssid);
        assertEquals("secret-pass", r.passphrase);
    }

    @Test
    public void anAnswerWithoutCredentialsIsNull() {
        assertNull(SoftApCredentials.fromHotspotStatus("{\"success\":true,\"status\":{\"activeSsid\":\"\",\"activePassword\":\"\"}}"));
        assertNull(SoftApCredentials.fromHotspotStatus("{\"success\":false,\"error\":\"x\"}"));
        assertNull(SoftApCredentials.fromHotspotStatus("not json"));
        assertNull(SoftApCredentials.fromHotspotStatus(""));
        assertNull(SoftApCredentials.fromHotspotStatus(null));
    }
}
