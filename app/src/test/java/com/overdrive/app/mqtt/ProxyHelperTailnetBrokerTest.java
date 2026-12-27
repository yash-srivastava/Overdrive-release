package com.overdrive.app.mqtt;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** #2722: a broker in the Tailscale network while Tailscale runs without its proxy. */
public class ProxyHelperTailnetBrokerTest {
    private static final int TAILSCALED = 8532;
    private static final int TAILSCALE_PROXY = 8539;
    private static final int WIREGUARD_PROXY = 8541;

    private static boolean needs(String host, boolean proxyOn, Integer... open) {
        List<Integer> listening = Arrays.asList(open);
        return ProxyHelper.needsTailscaleProxy(host, proxyOn, listening::contains);
    }

    @Test
    public void namesTheMissingProxyForATailnetBroker() {
        assertTrue(needs("broker.example.ts.net", false, TAILSCALED));
        assertTrue(needs("100.101.102.103", false, TAILSCALED));
        assertTrue("WireGuard's proxy is no way in", needs("100.101.102.103", false, TAILSCALED, WIREGUARD_PROXY));
    }

    @Test
    public void staysQuietWhenTheProxyIsOnOrTailscaleIsNotInUse() {
        assertFalse("on, still starting", needs("100.101.102.103", true, TAILSCALED));
        assertFalse(needs("100.101.102.103", false, TAILSCALED, TAILSCALE_PROXY));
        assertFalse("Tailscale isn't running", needs("100.101.102.103", false, WIREGUARD_PROXY));
    }

    @Test
    public void otherBrokersAreNotAffected() {
        assertFalse(needs("192.168.1.10", false, TAILSCALED));
        assertFalse(needs("broker.example.com", false, TAILSCALED));
        assertFalse(needs(null, false, TAILSCALED));
    }
}
