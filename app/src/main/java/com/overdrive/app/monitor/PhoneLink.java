package com.overdrive.app.monitor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Whether a phone is connected to the head unit over Bluetooth, and which one, from what Android
 * reports. Pure (no Android types): the app process and the daemon share these rules.
 *
 * <p>A head unit holds a phone the other way round from a phone: it is the hands-free client, the
 * audio sink, the remote-control controller and the phonebook and messages client. Those profile
 * ids are hidden in the SDK, so they are plain ints here. The phone-side roles (headset gateway,
 * A2DP source) are never a phone on a head unit; BYD's framework refuses even their proxies.
 *
 * <p>BYD's firmware also lists connected devices itself ({@code BluetoothAdapter.getConnectDevices()});
 * a device there counts as connected too. So does a trusted phone that a parked car holds without
 * calls or music, which no profile shows. Paired devices with a live link are the last resort,
 * read only when neither the profiles nor BYD's list can be read.
 */
public final class PhoneLink {
    public static final int A2DP_SINK = 11;
    public static final int AVRCP_CONTROLLER = 12;
    public static final int HEADSET_CLIENT = 16;
    public static final int PBAP_CLIENT = 17;
    public static final int MAP_CLIENT = 18;

    /** The client profiles, best first: calls, audio, remote control, phonebook, messages. */
    public static final int[] PROFILES = {HEADSET_CLIENT, A2DP_SINK, AVRCP_CONTROLLER, PBAP_CLIENT, MAP_CLIENT};

    /** Their connection broadcasts (BluetoothHeadsetClient.ACTION_CONNECTION_STATE_CHANGED and so on). */
    public static final String[] CONNECTION_ACTIONS = {
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED",
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED",
            "android.bluetooth.avrcp-controller.profile.action.CONNECTION_STATE_CHANGED",
            "android.bluetooth.pbapclient.profile.action.CONNECTION_STATE_CHANGED",
            "android.bluetooth.mapmce.profile.action.CONNECTION_STATE_CHANGED",
    };

    /** BluetoothProfile.STATE_CONNECTED; UNKNOWN marks a failed read. */
    public static final int UNKNOWN = -1, CONNECTED = 2;

    public static final int RADIO_UNKNOWN = -1, RADIO_OFF = 0, RADIO_ON = 1;

    /** The automation name's limit (Automations.publishExternalEvent caps relays the same way). */
    public static final int MAX_NAME = 64;

    static final String VIA_BYD = "BYD connected list";
    static final String VIA_PARKED = "parked link";
    static final String VIA_LINK = "paired link";

    private PhoneLink() {}

    public static String label(int profile) {
        switch (profile) {
            case HEADSET_CLIENT: return "HFP client";
            case A2DP_SINK: return "A2DP sink";
            case AVRCP_CONTROLLER: return "AVRCP controller";
            case PBAP_CLIENT: return "PBAP client";
            case MAP_CLIENT: return "MAP client";
            default: return "profile " + profile;
        }
    }

    /** One connected device: its address and its name (null while Android doesn't know it). */
    public static final class Device {
        public final String address;
        public final String name;

        public Device(String address, String name) {
            this.address = address == null ? "" : address.trim();
            String n = name == null ? "" : name.trim();
            this.name = n.isEmpty() ? null : n;
        }

        boolean sameAddress(Device other) {
            return other != null && !address.isEmpty() && address.equalsIgnoreCase(other.address);
        }
    }

    /** What one read saw. A null list (or a missing map entry) is a source that could not be read. */
    public static final class Inputs {
        public int radio = RADIO_UNKNOWN;
        /** Adapter-level state per profile (getProfileConnectionState). */
        public final Map<Integer, Integer> states = new HashMap<>();
        /** Each bound proxy's connected devices (app process only). */
        public final Map<Integer, List<Device>> proxies = new HashMap<>();
        /** BYD's own connected list. */
        public List<Device> byd;
        /** Trusted phones on a proven link that a parked car keeps free of calls and music. */
        public List<Device> parked;
        /** Paired devices with a live link. */
        public List<Device> linked;
        /** Paired device count, -1 when unread. */
        public int paired = -1;
        /**
         * The daemon's guard: "no phone" counts only while the paired list reads non-empty. Android 12
         * and later answer a caller without Bluetooth permission with empty lists and "disconnected"
         * instead of an error, which would otherwise read as a definite "no phone".
         */
        public boolean requirePaired;
    }

    /** One answer: known or not, connected or not, the device and how it was seen. */
    public static final class Snapshot {
        public final boolean known;
        public final boolean connected;
        /** Null when nothing is connected, or connected but no source names the device. */
        public final Device device;
        /** The profile or source that showed the phone, or why there is no answer. */
        public final String via;

        Snapshot(boolean known, boolean connected, Device device, String via) {
            this.known = known;
            this.connected = connected;
            this.device = device;
            this.via = via;
        }

        /** Calls or music can use this link. */
        public boolean carriesAudio() {
            return connected && !VIA_PARKED.equals(via);
        }

        /** btState's value. */
        public String stateWord() {
            return connected ? "on" : "off";
        }

        /** btDeviceName's value: the name, else the address while the name is unknown, else "". */
        public String publishedName() {
            if (!connected || device == null) return "";
            String n = device.name != null ? device.name : device.address;
            return n.length() > MAX_NAME ? n.substring(0, MAX_NAME) : n;
        }

        public String address() {
            return connected && device != null ? device.address : "";
        }

        /** Same answer for automations: state and device address (a name arriving later is not a new link). */
        public boolean sameLink(Snapshot other) {
            return other != null && known == other.known && connected == other.connected
                    && address().equalsIgnoreCase(other.address());
        }

        /** For the logs, after "Bluetooth: ". The address is masked to its last two bytes. */
        public String describe() {
            if (!known) return "phone link unknown (" + via + ")";
            if (!connected) return "radio off".equals(via) ? "radio off, no phone connected" : "no phone connected";
            String who = device == null ? "(unidentified)" : device.name != null ? device.name : "(no name yet)";
            String tail = device == null || device.address.isEmpty() ? "" : " (" + mask(device.address) + ")";
            return "phone connected " + who + " via " + via + tail;
        }
    }

    public static Snapshot unknown(String reason) {
        return new Snapshot(false, false, null, reason);
    }

    /** The answer from one read. */
    public static Snapshot resolve(Inputs in) {
        if (in.radio == RADIO_UNKNOWN) return unknown("radio state unreadable");
        if (in.radio != RADIO_ON) return new Snapshot(true, false, null, "radio off");
        Device pick = null;
        String via = null;
        boolean profilesRead = true;
        for (int p : PROFILES) {
            // A proxy names the device; the adapter-level state also counts, since a proxy that lost its
            // service answers an empty list rather than an error.
            List<Device> devices = in.proxies.get(p);
            Integer state = in.states.get(p);
            boolean stateRead = state != null && state != UNKNOWN;
            if (devices == null && !stateRead) profilesRead = false;
            if (via != null) continue;
            if (devices != null && !devices.isEmpty()) {
                pick = devices.get(0);
                via = label(p);
            } else if (stateRead && state == CONNECTED) {
                via = label(p);
            }
        }
        boolean bydShows = in.byd != null && !in.byd.isEmpty();
        if (pick == null && bydShows) pick = first(in.byd);
        if (via == null && bydShows) via = VIA_BYD;
        if (via == null && in.parked != null && !in.parked.isEmpty()) {
            pick = first(in.parked);
            via = VIA_PARKED;
        }
        if (via == null && !profilesRead && in.byd == null) {
            // Neither the profiles nor BYD's list answered: fall back to a live link to a paired device.
            if (in.linked == null) return unknown("no Bluetooth source readable");
            if (!in.linked.isEmpty()) {
                pick = first(in.linked);
                via = VIA_LINK;
            }
        }
        if (via == null) {
            if (in.requirePaired && in.paired <= 0) return unknown("no paired device readable");
            return new Snapshot(true, false, null, "none");
        }
        if (pick == null && in.linked != null && !in.linked.isEmpty()) pick = first(in.linked);
        return new Snapshot(true, true, named(pick, in), via);
    }

    /** The device, or its first namesake (same address) that has a name. */
    static Device named(Device pick, Inputs in) {
        if (pick == null || pick.name != null) return pick;
        List<Device> all = new ArrayList<>();
        for (int p : PROFILES) {
            List<Device> devices = in.proxies.get(p);
            if (devices != null) all.addAll(devices);
        }
        if (in.byd != null) all.addAll(in.byd);
        if (in.linked != null) all.addAll(in.linked);
        for (Device d : all) {
            if (d.name != null && d.sameAddress(pick)) return new Device(pick.address, d.name);
        }
        return pick;
    }

    /** The lowest address: BYD's list is a hash set, so its order means nothing; this is the same in both processes. */
    private static Device first(List<Device> devices) {
        List<Device> sorted = new ArrayList<>(devices);
        Collections.sort(sorted, (a, b) -> a.address.compareToIgnoreCase(b.address));
        return sorted.get(0);
    }

    /** "AA:BB:CC:DD:EE:FF" as "xx:xx:xx:xx:EE:FF". */
    public static String mask(String address) {
        if (address == null) return "";
        int cut = address.length() - 5;
        if (cut <= 0) return address;
        return address.substring(0, cut).replaceAll("[0-9A-Fa-f]", "x") + address.substring(cut);
    }
}
