package com.overdrive.app.network;

import org.junit.Test;

import static org.junit.Assert.*;

public class CloudWifiReconnectPolicyTest {
    private static final class FakePort implements CloudWifiReconnectPolicy.Port {
        String profile = CloudWifiReconnectPolicy.STOCK;
        boolean owns;
        boolean saveWorks = true;
        Boolean apn1 = true;
        Boolean online = false;
        boolean acceptProfile = true;
        int profileRequests;
        int wifiEvents;
        int lostEvents;

        @Override public boolean ownsProfile() { return owns; }
        @Override public boolean rememberProfile() { return owns = saveWorks; }
        @Override public void forgetProfile() { owns = false; }
        @Override public String profile() { return profile; }
        @Override public Boolean apn1Ready() { return apn1; }
        @Override public Boolean cloudOnline() { return online; }
        @Override public void selectProfile(String value) {
            assertTrue(owns);
            profileRequests++;
            if (acceptProfile) profile = value;
        }
        @Override public void notifyWifi() { wifiEvents++; }
        @Override public void notifyPathLost() { lostEvents++; }
    }

    @Test public void stableWifiSwitchesThenNotifiesAndLossRestores() {
        FakePort port = new FakePort();
        CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
        policy.tick(true, true, 0);
        policy.tick(true, true, 14_999);
        assertEquals(0, port.profileRequests);
        policy.tick(true, true, 15_000);
        assertEquals(CloudWifiReconnectPolicy.WIFI, port.profile);
        assertTrue(port.owns);
        assertEquals(0, port.wifiEvents);
        policy.tick(true, true, 30_000);
        assertEquals(1, port.wifiEvents);
        policy.tick(true, true, 35_000);
        assertEquals(1, port.wifiEvents);
        policy.tick(true, false, 40_000);
        policy.tick(true, false, 54_999);
        assertTrue(port.owns);
        policy.tick(true, false, 55_000);
        assertEquals(CloudWifiReconnectPolicy.STOCK, port.profile);
        assertTrue(port.owns);
        policy.tick(true, false, 70_000);
        policy.tick(true, false, 85_000);
        assertFalse(port.owns);
        assertEquals(1, port.lostEvents);
    }

    @Test public void disabledOrUnvalidatedWifiNeverStartsRecovery() {
        FakePort port = new FakePort();
        CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
        policy.tick(false, true, 0);
        policy.tick(false, true, 30_000);
        policy.tick(true, false, 60_000);
        policy.tick(true, false, 90_000);
        assertEquals(0, port.profileRequests);
        assertEquals(0, port.wifiEvents);
    }

    @Test public void onlineUnknownOrUnsupportedCloudIsNotDisturbed() {
        for (Boolean online : new Boolean[]{true, null}) {
            FakePort port = new FakePort();
            port.online = online;
            CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
            policy.tick(true, true, 0);
            policy.tick(true, true, 15_000);
            assertEquals(0, port.profileRequests);
            assertEquals(0, port.wifiEvents);
        }
        FakePort port = new FakePort();
        port.profile = "unknown";
        CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
        policy.tick(true, true, 0);
        policy.tick(true, true, 15_000);
        assertEquals(0, port.profileRequests);
        assertFalse(port.owns);
    }

    @Test public void apn1UnavailableAndMarkerFailureAreNoOps() {
        for (Boolean apn1 : new Boolean[]{true, null}) {
            FakePort port = new FakePort();
            port.apn1 = apn1;
            port.saveWorks = apn1 == null;
            CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
            policy.tick(true, true, 0);
            policy.tick(true, true, 15_000);
            assertEquals(0, port.profileRequests);
            assertFalse(port.owns);
        }
    }

    @Test public void preexistingDoubleProfileIsNeverRestoredToTriple() {
        FakePort port = new FakePort();
        port.profile = CloudWifiReconnectPolicy.WIFI;
        CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
        policy.tick(true, true, 0);
        policy.tick(true, true, 15_000);
        assertEquals(1, port.wifiEvents);
        policy.tick(false, true, 20_000);
        assertEquals(0, port.profileRequests);
        assertEquals(0, port.lostEvents);
        assertEquals(CloudWifiReconnectPolicy.WIFI, port.profile);
    }

    @Test public void restartWithOwnedProfileAndFailedRestoreKeepsMarker() {
        FakePort port = new FakePort();
        port.profile = CloudWifiReconnectPolicy.WIFI;
        port.owns = true;
        port.acceptProfile = false;
        CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
        policy.tick(false, false, 0);
        assertTrue(port.owns);
        port.acceptProfile = true;
        policy.tick(false, false, 15_000);
        policy.tick(false, false, 30_000);
        policy.tick(false, false, 45_000);
        assertFalse(port.owns);
        assertEquals(CloudWifiReconnectPolicy.STOCK, port.profile);
    }

    @Test public void unusableWifiProfileRollsBackWithoutNotifying() {
        FakePort port = new FakePort();
        port.apn1 = false;
        CloudWifiReconnectPolicy policy = new CloudWifiReconnectPolicy(port);
        policy.tick(true, true, 0);
        policy.tick(true, true, 15_000);
        policy.tick(true, true, 30_000);
        assertEquals(CloudWifiReconnectPolicy.STOCK, port.profile);
        assertEquals(0, port.wifiEvents);
    }

    @Test public void fallbackRequiresValidatedDefaultWifiNotJustAnyWifiAgent() {
        String wifi = "NetworkAgentInfo{network{101} nc{[ Transports: WIFI Capabilities: INTERNET&VALIDATED&NOT_VPN]}}";
        assertTrue(CloudWifiReconnectPolicy.validatedWifiFromDump("Active default network: 101\n" + wifi));
        assertFalse(CloudWifiReconnectPolicy.validatedWifiFromDump("Active default network: 102\n" + wifi));
        assertFalse(CloudWifiReconnectPolicy.validatedWifiFromDump("Active default network: 101\n" + wifi.replace("&VALIDATED", "")));
        assertFalse(CloudWifiReconnectPolicy.validatedWifiFromDump("Active default network: 101\n" + wifi.replace("WIFI", "WIFI|VPN")));
    }

    @Test public void statusParcelRequiresRecognisedSuccessfulReply() {
        assertEquals(Boolean.FALSE, CloudWifiReconnectPolicy.parseCloudOnline("Result: Parcel(00000000 00000000   '........')"));
        assertEquals(Boolean.TRUE, CloudWifiReconnectPolicy.parseCloudOnline("Result: Parcel(00000000 00000001   '........')"));
        assertNull(CloudWifiReconnectPolicy.parseCloudOnline("Result: Parcel(NULL)"));
        assertNull(CloudWifiReconnectPolicy.parseCloudOnline("Result: Parcel(ffffffff 00000000)"));
        assertNull(CloudWifiReconnectPolicy.parseCloudOnline("Service cloudmanager does not exist"));
    }
}
