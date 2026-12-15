package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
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

import org.json.JSONArray;
import org.json.JSONObject;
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
    public void engineHoldsBeforeAnyAttemptAndTheUiSaysWhy() throws Exception {
        String engine = read("app/src/main/java/com/overdrive/app/safekeep/Engine.java");
        int planner = engine.indexOf("private Candidate findBest(");
        int manual = engine.indexOf("for (Ledger.Item manual : ledger.eligible(", planner);
        int automatic = engine.indexOf("ledger.nextEligible(", manual);
        int due = engine.indexOf("if (forDest == null) continue;", automatic);
        int hold = engine.indexOf("String lanWait = lanHoldReason(c, d, s);", due);
        int select = engine.indexOf("if (forDest.beats(best)) best = forDest;", hold);
        assertTrue(planner > 0 && manual > planner && automatic > manual && due > automatic
                && hold > due && select > hold);
        int gate = engine.indexOf("String gateChunk(");
        assertTrue(engine.indexOf("String lanWait = lanHoldReason(c, t.dcfg, s);", gate) > gate);
        int admission = engine.indexOf("String lanHoldReason(");
        int home = engine.indexOf("!Policy.namedHomeWifi(c, s)", admission);
        int socket = engine.indexOf("sock.connect(", admission);
        assertTrue(admission > 0 && home > admission && socket > home);
        assertTrue(engine.contains("return probe.reachable ? null : \"waiting_lan\";"));
        String transfer = read("app/src/main/java/com/overdrive/app/safekeep/Transfer.java");
        assertTrue(transfer.contains("engine.invalidateLanProbe(dcfg);"));
        for (String js : new String[] {"safekeep-badges.js", "safekeep.js"}) {
            assertTrue(js, read("app/src/main/assets/web/shared/" + js).contains("waiting_lan: t('safekeep.r_waiting_lan'"));
        }
        assertTrue(read("app/src/main/assets/web/i18n/en.json").contains("\"r_waiting_lan\""));
    }

    @Test
    public void namedHomeRequiresReadableMatchingWifi() throws Exception {
        JSONObject limits = new JSONObject().put("homeSsids", new JSONArray().put("Home"));
        SafeKeepConfig cfg = SafeKeepConfig.from(new JSONObject()
                .put(SafeKeepConfig.SECTION, new JSONObject().put("limits", limits)));
        UploadSignals.Snap s = new UploadSignals.Snap();
        s.net = route(NetRoute.Transport.WIFI, "wlan0");
        s.ssid = "\"Home\"";
        assertTrue(Policy.namedHomeWifi(cfg, s));
        for (String ssid : new String[] {"", "WiFi", "<unknown ssid>", "Guest"}) {
            s.ssid = ssid;
            assertFalse(ssid, Policy.namedHomeWifi(cfg, s));
        }
        s.ssid = "Home";
        s.phoneHotspot = true;
        assertFalse(Policy.namedHomeWifi(cfg, s));
        s.phoneHotspot = false;
        for (NetRoute.Transport t : new NetRoute.Transport[] {NetRoute.Transport.CELLULAR,
                NetRoute.Transport.ETHERNET, NetRoute.Transport.NONE}) {
            s.net = route(t, "other");
            assertFalse(Policy.namedHomeWifi(cfg, s));
        }
    }

    @Test
    public void probeCacheExpiresAndDoesNotCrossNetworks() throws Exception {
        UploadSignals.Snap s = new UploadSignals.Snap();
        s.net = route(NetRoute.Transport.WIFI, "wlan0");
        s.ssid = "Home";
        for (boolean reachable : new boolean[] {true, false}) {
            Engine.LanProbe cached = new Engine.LanProbe(s, reachable, 1000);
            assertEquals(reachable, cached.reachable);
            assertTrue(cached.matches(s, 60_999));
            assertFalse(cached.matches(s, 61_000));
            assertFalse(cached.matches(s, 999));
            s.ssid = "Guest";
            assertFalse(cached.matches(s, 2000));
            s.ssid = "\"Home\"";
            assertTrue(cached.matches(s, 2000));
            s.net = route(NetRoute.Transport.CELLULAR, "rmnet0");
            assertFalse(cached.matches(s, 2000));
            s.net = route(NetRoute.Transport.WIFI, "wlan0");
        }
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
