package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The head unit's side of a phone link: which profiles mean "a phone is connected", and which phone. */
public class PhoneLinkTest {
    private static final String A = "AA:BB:CC:DD:EE:01";
    private static final String B = "AA:BB:CC:DD:EE:02";

    @Test
    public void onlyTheHeadUnitsClientProfilesAreRead() {
        // BluetoothProfile's hidden client ids; never the phone-side HEADSET (1) or A2DP source (2).
        assertEquals(Arrays.asList(16, 11, 12, 17, 18), ids(PhoneLink.PROFILES));
        assertEquals("HFP client", PhoneLink.label(PhoneLink.HEADSET_CLIENT));
        assertEquals("A2DP sink", PhoneLink.label(PhoneLink.A2DP_SINK));
        assertEquals("AVRCP controller", PhoneLink.label(PhoneLink.AVRCP_CONTROLLER));
        assertEquals("PBAP client", PhoneLink.label(PhoneLink.PBAP_CLIENT));
        assertEquals("MAP client", PhoneLink.label(PhoneLink.MAP_CLIENT));
        List<String> actions = Arrays.asList(PhoneLink.CONNECTION_ACTIONS);
        assertEquals(PhoneLink.PROFILES.length, actions.size());
        assertTrue(actions.contains("android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"));
        assertTrue(actions.contains("android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"));
        assertFalse(actions.contains("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED"));
        assertFalse(actions.contains("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"));
    }

    @Test
    public void eachClientProfileOnItsOwnMeansAPhoneIsConnected() {
        for (int profile : PhoneLink.PROFILES) {
            PhoneLink.Inputs in = radioOn(0);
            in.states.put(profile, PhoneLink.CONNECTED);
            PhoneLink.Snapshot s = PhoneLink.resolve(in);
            assertTrue(s.known);
            assertTrue(s.connected);
            assertEquals(PhoneLink.label(profile), s.via);
            assertEquals("on", s.stateWord());
        }
    }

    @Test
    public void connectingAndDisconnectingAreNotConnected() {
        for (int state : new int[] {0, 1, 3}) {
            PhoneLink.Inputs in = radioOn(state);
            PhoneLink.Snapshot s = PhoneLink.resolve(in);
            assertTrue(s.known);
            assertFalse(s.connected);
            assertEquals("off", s.stateWord());
            assertEquals("", s.publishedName());
        }
    }

    @Test
    public void radioOffIsADefiniteNoAndAnUnreadRadioIsUnknown() {
        PhoneLink.Inputs off = new PhoneLink.Inputs();
        off.radio = PhoneLink.RADIO_OFF;
        PhoneLink.Snapshot s = PhoneLink.resolve(off);
        assertTrue(s.known);
        assertFalse(s.connected);
        assertEquals("radio off, no phone connected", s.describe());

        assertFalse(PhoneLink.resolve(new PhoneLink.Inputs()).known);
    }

    @Test
    public void aProxyNamesTheDeviceAndTheCallLinkComesFirst() {
        PhoneLink.Inputs in = radioOn(0);
        in.proxies.put(PhoneLink.A2DP_SINK, list(new PhoneLink.Device(B, "Tablet")));
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(A, "Pixel 8")));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertTrue(s.connected);
        assertEquals("HFP client", s.via);
        assertEquals(A, s.address());
        assertEquals("Pixel 8", s.publishedName());

        in.proxies.put(PhoneLink.HEADSET_CLIENT, Collections.emptyList());
        s = PhoneLink.resolve(in);
        assertEquals("A2DP sink", s.via);
        assertEquals("Tablet", s.publishedName());
    }

    @Test
    public void anEmptyProxyListDoesNotHideTheAdapterLevelState() {
        // A proxy that lost its service answers an empty list, not an error.
        PhoneLink.Inputs in = radioOn(0);
        in.proxies.put(PhoneLink.HEADSET_CLIENT, Collections.emptyList());
        in.states.put(PhoneLink.HEADSET_CLIENT, PhoneLink.CONNECTED);
        in.byd = list(new PhoneLink.Device(A, "Pixel 8"));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertTrue(s.connected);
        assertEquals("HFP client", s.via);
        assertEquals("Pixel 8", s.publishedName());
    }

    @Test
    public void bydsOwnListCountsAndNamesTheDevice() {
        PhoneLink.Inputs in = radioOn(0);
        in.byd = list(new PhoneLink.Device(A, "Pixel 8"));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertTrue(s.connected);
        assertEquals("BYD connected list", s.via);
        assertEquals("Pixel 8", s.publishedName());

        in.byd = Collections.emptyList();
        s = PhoneLink.resolve(in);
        assertTrue(s.known);
        assertFalse(s.connected);
    }

    @Test
    public void aPhoneTheParkedCarHoldsWithoutCallsIsConnectedButCarriesNoAudio() {
        PhoneLink.Inputs in = radioOn(0);
        in.byd = Collections.emptyList();
        in.parked = list(new PhoneLink.Device(A, "Pixel 8"));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertTrue(s.known);
        assertEquals("on", s.stateWord());
        assertEquals("parked link", s.via);
        assertEquals("Pixel 8", s.publishedName());
        assertFalse(s.carriesAudio());

        // A profile of any phone still comes first, and that one can carry audio.
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(B, "Galaxy")));
        s = PhoneLink.resolve(in);
        assertEquals("Galaxy", s.publishedName());
        assertTrue(s.carriesAudio());

        in.proxies.clear();
        in.parked = Collections.emptyList();
        s = PhoneLink.resolve(in);
        assertEquals("off", s.stateWord());
        assertFalse(s.carriesAudio());
    }

    @Test
    public void aStateWithoutAProxyTakesItsDeviceFromBydsListThenFromALivePairedLink() {
        PhoneLink.Inputs in = radioOn(0);
        in.states.put(PhoneLink.HEADSET_CLIENT, PhoneLink.CONNECTED);
        assertNull("connected, but nothing names it", PhoneLink.resolve(in).device);
        assertEquals("", PhoneLink.resolve(in).publishedName());

        in.linked = list(new PhoneLink.Device(B, "Pixel 8"));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertEquals("HFP client", s.via);
        assertEquals(B, s.address());

        in.byd = list(new PhoneLink.Device(A, "Galaxy"));
        assertEquals(A, PhoneLink.resolve(in).address());
    }

    @Test
    public void aNamelessDeviceBorrowsTheNameOfTheSameAddressInAnyCase() {
        PhoneLink.Inputs in = radioOn(0);
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(A.toLowerCase(), null)));
        in.byd = list(new PhoneLink.Device(B, "Other"), new PhoneLink.Device(A, "Pixel 8"));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertEquals(A.toLowerCase(), s.address());
        assertEquals("Pixel 8", s.publishedName());
    }

    @Test
    public void aDeviceWithoutANameYetPublishesItsAddress() {
        PhoneLink.Inputs in = radioOn(0);
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(A, "  ")));
        PhoneLink.Snapshot s = PhoneLink.resolve(in);
        assertTrue(s.connected);
        assertEquals(A, s.publishedName());
        assertEquals("phone connected (no name yet) via HFP client (xx:xx:xx:xx:EE:01)", s.describe());
    }

    @Test
    public void bydsUnorderedListPicksTheSameDeviceInEveryProcess() {
        PhoneLink.Inputs in = radioOn(0);
        in.byd = list(new PhoneLink.Device(B, "Second"), new PhoneLink.Device(A, "First"));
        assertEquals(A, PhoneLink.resolve(in).address());
        in.byd = list(new PhoneLink.Device(A, "First"), new PhoneLink.Device(B, "Second"));
        assertEquals(A, PhoneLink.resolve(in).address());
    }

    @Test
    public void aLivePairedLinkCountsOnlyWhenNothingElseCanBeRead() {
        PhoneLink.Inputs readable = radioOn(0);
        readable.linked = list(new PhoneLink.Device(A, "Watch"));
        assertFalse("profiles say no phone: a bare link is not one", PhoneLink.resolve(readable).connected);

        PhoneLink.Inputs unread = new PhoneLink.Inputs();
        unread.radio = PhoneLink.RADIO_ON;
        assertFalse(PhoneLink.resolve(unread).known);
        unread.linked = list(new PhoneLink.Device(A, "Pixel 8"));
        PhoneLink.Snapshot s = PhoneLink.resolve(unread);
        assertTrue(s.connected);
        assertEquals("paired link", s.via);
        unread.linked = Collections.emptyList();
        assertTrue(PhoneLink.resolve(unread).known);
        assertFalse(PhoneLink.resolve(unread).connected);
    }

    @Test
    public void partlyUnreadProfilesAreNotADefiniteNo() {
        PhoneLink.Inputs in = radioOn(0);
        in.states.remove(PhoneLink.A2DP_SINK);
        assertFalse(PhoneLink.resolve(in).known);
        in.byd = Collections.emptyList();
        assertTrue("BYD's own list answered", PhoneLink.resolve(in).known);
    }

    @Test
    public void theDaemonNeedsAPairedDeviceBeforeItTrustsANo() {
        // Android 12+ answers an unpermitted caller with "disconnected" and empty lists.
        PhoneLink.Inputs in = radioOn(0);
        in.requirePaired = true;
        assertFalse(PhoneLink.resolve(in).known);
        in.paired = 0;
        assertFalse(PhoneLink.resolve(in).known);
        in.paired = 2;
        assertTrue(PhoneLink.resolve(in).known);
        assertFalse(PhoneLink.resolve(in).connected);
        in.paired = 0;
        in.states.put(PhoneLink.HEADSET_CLIENT, PhoneLink.CONNECTED);
        assertTrue("a connection is never a silent failure", PhoneLink.resolve(in).connected);
    }

    @Test
    public void sameLinkComparesStateAndAddressButNotTheName() {
        PhoneLink.Inputs in = radioOn(0);
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(A, null)));
        PhoneLink.Snapshot nameless = PhoneLink.resolve(in);
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(A.toLowerCase(), "Pixel 8")));
        PhoneLink.Snapshot named = PhoneLink.resolve(in);
        assertTrue(nameless.sameLink(named));
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(B, "Pixel 8")));
        assertFalse(named.sameLink(PhoneLink.resolve(in)));
        assertFalse(named.sameLink(PhoneLink.resolve(radioOn(0))));
    }

    @Test
    public void namesAreTrimmedAndCappedLikeTheRelay() {
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 80; i++) longName.append('n');
        PhoneLink.Inputs in = radioOn(0);
        in.proxies.put(PhoneLink.HEADSET_CLIENT, list(new PhoneLink.Device(A, "  " + longName + "  ")));
        assertEquals(PhoneLink.MAX_NAME, PhoneLink.resolve(in).publishedName().length());
        assertEquals("xx:xx:xx:xx:EE:01", PhoneLink.mask(A));
    }

    private static PhoneLink.Inputs radioOn(int everyProfile) {
        PhoneLink.Inputs in = new PhoneLink.Inputs();
        in.radio = PhoneLink.RADIO_ON;
        for (int p : PhoneLink.PROFILES) in.states.put(p, everyProfile);
        return in;
    }

    private static List<PhoneLink.Device> list(PhoneLink.Device... devices) {
        return Arrays.asList(devices);
    }

    private static List<Integer> ids(int[] profiles) {
        Integer[] boxed = new Integer[profiles.length];
        for (int i = 0; i < profiles.length; i++) boxed[i] = profiles[i];
        return Arrays.asList(boxed);
    }
}
