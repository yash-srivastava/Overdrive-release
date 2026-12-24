package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The parked car's link to a trusted phone through a classic GATT client instead of hands-free (#2661). A phone
 * moves its calls to any hands-free device that connects, also during a call; this link carries neither calls nor
 * music, and signal strength reads from it the same way. A link lasts while its client is open, so it ends with the
 * process, and {@link AndroidParkedPhoneAudio#handBack} swaps it for hands-free when the car powers on.
 */
final class ParkedPlainLink {
    /** Refusals in a row before a phone gets hands-free again for the rest of the park. */
    static final int MAX_REFUSALS = 3;
    static final long CONNECT_TIMEOUT_MS = 20_000L;
    /** Bluetooth may already report no link while ours is only just up; past this it really is gone. */
    private static final long SETTLE_MS = 5_000L;
    /** HCI "remote user terminated connection": the phone closed the link itself. */
    private static final int CLOSED_BY_PHONE = 0x13;

    private static final Map<String, Link> LINKS = new HashMap<>();
    private static final Map<String, Integer> REFUSALS = new HashMap<>();
    private static final Map<String, Integer> LAST_STATUS = new HashMap<>();

    private ParkedPlainLink() {}

    private static final class Link extends BluetoothGattCallback {
        private final String address;
        private final long startedMs = SystemClock.elapsedRealtime();
        private BluetoothGatt client;
        private int state = BluetoothProfile.STATE_CONNECTING;
        private long connectedMs;
        private boolean handingBack;
        /** The phone answered the page: a failure from here on is a refusal, not an absent phone. */
        private boolean answered;

        Link(String address) { this.address = address; }

        @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            synchronized (LINKS) {
                if (LINKS.get(address) == this) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        state = newState;
                        connectedMs = SystemClock.elapsedRealtime();
                        return;
                    }
                    if (newState != BluetoothProfile.STATE_DISCONNECTED) return;
                    LAST_STATUS.put(address, status);
                    ended(this, state == BluetoothProfile.STATE_CONNECTED ? status == CLOSED_BY_PHONE : answered);
                }
            }
            gatt.close();
        }
    }

    /** Starts linking; false when Bluetooth refuses to start. The result shows in {@link #state}. */
    static boolean connect(Context context, BluetoothDevice device) {
        String address = key(device.getAddress());
        close(address);
        Link link = new Link(address);
        synchronized (LINKS) {
            LINKS.put(address, link);
            try {
                link.client = device.connectGatt(context, false, link, BluetoothDevice.TRANSPORT_BREDR);
            } finally {
                if (link.client == null) LINKS.remove(address);
            }
            return link.client != null;
        }
    }

    /** {@link BluetoothProfile} state of this phone's plain link; an attempt without an answer in time ends here. */
    static int state(String address) {
        Link late;
        synchronized (LINKS) {
            Link link = LINKS.get(key(address));
            if (link == null) return BluetoothProfile.STATE_DISCONNECTED;
            if (link.state != BluetoothProfile.STATE_CONNECTING
                    || SystemClock.elapsedRealtime() - link.startedMs < CONNECT_TIMEOUT_MS) return link.state;
            ended(link, link.answered);
            late = link;
        }
        end(late);
        return BluetoothProfile.STATE_DISCONNECTED;
    }

    /** Linked, and not on its way back to hands-free. */
    static boolean held(String address) {
        if (state(address) != BluetoothProfile.STATE_CONNECTED) return false;
        synchronized (LINKS) {
            Link link = LINKS.get(key(address));
            return link != null && !link.handingBack;
        }
    }

    /** True once per link: the caller now asks for hands-free and then closes this link. */
    static boolean takeForHandBack(String address) {
        if (!held(address)) return false;
        synchronized (LINKS) {
            Link link = LINKS.get(key(address));
            if (link == null || link.handingBack) return false;
            return link.handingBack = true;
        }
    }

    /** Anything to end or forget for this phone when the car powers on. */
    static boolean inUse(String address) {
        synchronized (LINKS) { return LINKS.containsKey(key(address)) || REFUSALS.containsKey(key(address)); }
    }

    /** Bluetooth reports no link to this phone: ours is gone too, even if its callback never came. */
    static void lost(String address) {
        Link link;
        synchronized (LINKS) {
            link = LINKS.get(key(address));
            if (link == null || link.state != BluetoothProfile.STATE_CONNECTED
                    || SystemClock.elapsedRealtime() - link.connectedMs < SETTLE_MS) return;
            ended(link, false);
        }
        end(link);
    }

    /** The next park tries this phone again. */
    static void forgetRefusals(String address) {
        synchronized (LINKS) { REFUSALS.remove(key(address)); }
    }

    /** Phones linked or being linked. */
    static List<String> phones() {
        List<String> addresses;
        synchronized (LINKS) { addresses = new ArrayList<>(LINKS.keySet()); }
        List<String> open = new ArrayList<>();
        for (String address : addresses) if (state(address) != BluetoothProfile.STATE_DISCONNECTED) open.add(address);
        return open;
    }

    static boolean accepted(String address) {
        synchronized (LINKS) {
            Integer refusals = REFUSALS.get(key(address));
            return refusals == null || refusals < MAX_REFUSALS;
        }
    }

    /** A classic link to this phone came up while ours was being made. */
    static void answered(String address) {
        synchronized (LINKS) {
            Link link = LINKS.get(key(address));
            if (link != null) link.answered = true;
        }
    }

    static void close(String address) {
        Link link;
        synchronized (LINKS) { link = LINKS.remove(key(address)); }
        end(link);
    }

    /** Ends every link and forgets the refusals: the next park tries each phone again. */
    static void closeAll() {
        List<Link> links;
        synchronized (LINKS) {
            links = new ArrayList<>(LINKS.values());
            LINKS.clear();
            REFUSALS.clear();
            LAST_STATUS.clear();
        }
        for (Link link : links) end(link);
    }

    /** For the proximity log: which link this phone has, or why it has none. */
    static String describe(String address) {
        int state = state(address);
        return state == BluetoothProfile.STATE_CONNECTED ? "plain" : state != BluetoothProfile.STATE_DISCONNECTED
                ? "plain_connecting" : accepted(address) ? "plain_waiting" : "hands_free";
    }

    /** The last native status a plain link ended with; -1 before the first. */
    static int lastStatus(String address) {
        synchronized (LINKS) {
            Integer status = LAST_STATUS.get(key(address));
            return status == null ? -1 : status;
        }
    }

    /** Caller holds {@link #LINKS}. */
    private static void ended(Link link, boolean refused) {
        LINKS.remove(link.address);
        if (!refused) {
            REFUSALS.remove(link.address);
            return;
        }
        Integer before = REFUSALS.get(link.address);
        REFUSALS.put(link.address, before == null ? 1 : before + 1);
    }

    private static void end(Link link) {
        BluetoothGatt client = link == null ? null : link.client;
        if (client == null) return;
        try {
            client.disconnect();
            client.close();
        } catch (RuntimeException unavailable) {
            // Bluetooth is going away, and the link with it.
        }
    }

    private static String key(String address) { return address == null ? "" : address.toUpperCase(Locale.US); }
}
