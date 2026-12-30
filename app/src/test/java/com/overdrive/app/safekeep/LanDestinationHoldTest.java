package com.overdrive.app.safekeep;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.safekeep.net.HttpFactory;
import com.overdrive.app.safekeep.util.LanHold;
import com.overdrive.app.safekeep.util.NetRoute;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** #1748: a LAN-only SafeKeep destination is held while the car can only reach it over mobile data. */
public class LanDestinationHoldTest {

    private static NetRoute.Snapshot route(NetRoute.Transport t, String iface) throws Exception {
        Constructor<NetRoute.Snapshot> c = NetRoute.Snapshot.class.getDeclaredConstructor(
                NetRoute.Transport.class, String.class, String.class, boolean.class);
        c.setAccessible(true);
        return c.newInstance(t, iface, "10.0.0.2", false);
    }

    @Test
    public void lanAddressesAndLocalNamesAreLanOnly() {
        for (String h : new String[] {"10.0.0.5", "172.16.0.1", "172.31.255.254", "192.168.1.20",
                "169.254.3.4", "fd12:3456::1", "[fe80::1]", "nas.local", "box.lan", "router.home.arpa"}) {
            assertTrue(h, HttpFactory.isLanHost(h));
        }
        for (String h : new String[] {"172.15.0.1", "172.32.0.1", "100.64.0.1", "100.100.1.1",
                "8.8.8.8", "2606:4700::1111", "nas.example.com", "my-nas.ts.net", ""}) {
            assertFalse(h, HttpFactory.isLanHost(h));
        }
    }

    @Test
    public void holdsOnlyWithoutALocalOrTunnelRoute() throws Exception {
        NetRoute.Snapshot cellular = route(NetRoute.Transport.OTHER, "vlan3");
        NetRoute.Snapshot rmnet = route(NetRoute.Transport.CELLULAR, "rmnet_data0");
        NetRoute.Snapshot wifi = route(NetRoute.Transport.WIFI, "wlan0");
        NetRoute.Snapshot eth = route(NetRoute.Transport.ETHERNET, "eth0");
        NetRoute.Snapshot wg = route(NetRoute.Transport.OTHER, "wg0");
        NetRoute.Snapshot none = route(NetRoute.Transport.NONE, "");

        assertTrue(LanHold.shouldHold(true, false, cellular, false));
        assertTrue(LanHold.shouldHold(true, false, rmnet, false));
        assertTrue(LanHold.shouldHold(true, false, none, false));
        assertTrue(LanHold.shouldHold(true, false, null, false));

        assertFalse("Wi-Fi: try as before", LanHold.shouldHold(true, false, wifi, false));
        assertFalse(LanHold.shouldHold(true, false, eth, false));
        assertFalse("route to it goes through a tunnel", LanHold.shouldHold(true, false, wg, false));
        assertFalse("a VPN is up", LanHold.shouldHold(true, false, cellular, true));
        assertFalse("reachable now", LanHold.shouldHold(true, true, cellular, false));
        assertFalse("not a LAN destination", LanHold.shouldHold(false, false, cellular, false));
    }

    @Test
    public void tunnelNamesAndAddressOnlyProbe() {
        for (String n : new String[] {"tun0", "wg0", "tailscale0", "utun3", "ipsec0", "xfrm1"}) {
            assertTrue(n, LanHold.isTunnel(n));
        }
        for (String n : new String[] {"wlan0", "rmnet_data0", "vlan3", "eth0", "", null}) {
            assertFalse(String.valueOf(n), LanHold.isTunnel(n));
        }
        // Hostnames are never resolved here.
        assertNull(NetRoute.probeTo("nas.local"));
        assertNull(NetRoute.probeTo(null));
    }

    @Test
    public void waitingForNetworkKeepsRouteWatchAliveWithoutActiveTransfers() {
        for (String reason : new String[]{"waiting_lan", "waiting_wifi", "waiting_home_wifi",
                "waiting_mobile", "hotspot_is_mobile", "offline", "backoff", "NETWORK", "connection_refused"}) {
            assertTrue(reason, Engine.shouldWatchNetwork(false, reason));
        }
        for (String reason : new String[]{null, "paused_by_user", "waiting_parked", "too_hot",
                "event_recording", "dest_needs_auth"}) {
            assertFalse(String.valueOf(reason), Engine.shouldWatchNetwork(false, reason));
        }
        assertTrue(Engine.shouldWatchNetwork(true, null));
    }

    @Test
    public void routeWatchReplansAndDiscardsOldLanProbes() throws Exception {
        NetRoute.Snapshot cellular = route(NetRoute.Transport.CELLULAR, "rmnet_data1");
        NetRoute.Snapshot wifi = route(NetRoute.Transport.WIFI, "wlan0");
        assertFalse(wifi.sameRoute(cellular));
        assertTrue(wifi.sameRoute(route(NetRoute.Transport.WIFI, "wlan0")));

        String engine = read("app/src/main/java/com/overdrive/app/safekeep/Engine.java");
        assertTrue(engine.contains("ensureNetWatch(shouldWatchNetwork(!running.isEmpty(), reason) || hasNetworkBackoff(now), s.net)"));
        assertTrue(engine.contains("watchedRoute = plannedRoute;"));
        int changed = engine.indexOf("if (prev != null && !now.sameRoute(prev))");
        int invalidate = engine.indexOf("lanProbe = new ConcurrentHashMap<>();", changed);
        int cancel = engine.indexOf("onNetworkRouteChanged();", changed);
        int fresh = engine.indexOf("signals.captureFresh();", changed);
        int wake = engine.indexOf("wake();", changed);
        assertTrue(changed >= 0 && invalidate > changed && cancel > invalidate
                && fresh > cancel && wake > fresh);
        int handler = engine.indexOf("private synchronized void onNetworkRouteChanged()");
        int abort = engine.indexOf("t.cancelForRouteChange();", handler);
        int release = engine.indexOf("if (clearNetworkBackoff(d))", handler);
        int retry = engine.indexOf("ledger.undeferNetworkRetries(id, deadline)", handler);
        assertTrue(handler >= 0 && abort > handler && release > abort && retry > release);
        assertTrue(engine.contains("cache.put(hostPort, new long[]{ok ? 1 : 0, now});"));
        assertTrue(engine.contains("ensureNetWatch(false, null);"));
    }

    @Test
    public void engineHoldsBeforeAnyAttemptAndTheUiSaysWhy() throws Exception {
        String engine = read("app/src/main/java/com/overdrive/app/safekeep/Engine.java");
        int lan = engine.indexOf("boolean lan = lanReachable(d);");
        int hold = engine.indexOf("if (!lan && lanHold(d)) {", lan);
        int manual = engine.indexOf("for (Ledger.Item manual : ledger.eligible(", lan);
        assertTrue(lan > 0 && hold > lan && manual > hold);
        assertTrue(engine.contains("whyOut[0] = \"waiting_lan\";"));
        for (String js : new String[] {"safekeep-badges.js", "safekeep-common.js"}) {
            assertTrue(js, read("app/src/main/assets/web/shared/" + js).contains("waiting_lan: t('safekeep.r_waiting_lan'"));
        }
        assertTrue(read("app/src/main/assets/web/i18n/en.json").contains("\"r_waiting_lan\""));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
