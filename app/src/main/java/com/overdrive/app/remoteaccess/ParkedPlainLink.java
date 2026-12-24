package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The parked car's link to a trusted phone through a classic GATT client instead of hands-free (#2661). A phone
 * moves its calls to any hands-free device that connects, also during a call; this link carries neither calls nor
 * music, and signal strength reads from it the same way. The car mostly connects hands-free first, so this link
 * joins it, and once it holds {@link ParkedPhoneAudioGuard} switches the phone's calls off. A link lasts while its
 * client is open, so it ends with the process, and {@link AndroidParkedPhoneAudio#handBack} swaps it for hands-free
 * when the car powers on.
 */
final class ParkedPlainLink {
    /** Failed tries in a row, with the phone there, before it gets hands-free again for the rest of the park. */
    static final int MAX_REFUSALS = 3;
    static final long CONNECT_TIMEOUT_MS = 20_000L;
    /** Bluetooth may already report no link while ours is only just up; past this it really is gone. */
    private static final long SETTLE_MS = 5_000L;
    /** A link that ends sooner, other than by distance, won't last on this phone or car: that settles it at once. */
    private static final long SHORT_MS = 10_000L;
    private static final long RETRY_MS = BluetoothPhoneReconnectController.RETRY_INTERVAL_MS;
    /** A link that was closed longer ago than this waits for its turn like any other. */
    private static final long RELINK_MS = 10_000L;
    /** HCI "connection timeout": the phone went out of range. */
    private static final int OUT_OF_RANGE = 0x08;

    private static final Map<String, Link> LINKS = new HashMap<>();
    private static final Map<String, Integer> REFUSALS = new HashMap<>();
    private static final Map<String, Integer> LAST_STATUS = new HashMap<>();
    /** When each phone was last tried; a phone not listed had its link end with the process or the last settings. */
    private static final Map<String, Long> TRIED = new HashMap<>();
    /** When a phone's link was closed with the phone here. */
    private static final Map<String, Long> CLOSED_HERE = new HashMap<>();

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
                    boolean connected = state == BluetoothProfile.STATE_CONNECTED;
                    if (connected && status != OUT_OF_RANGE)
                        CLOSED_HERE.put(address, SystemClock.elapsedRealtime());
                    ended(this, refusals(connected, answered, status, SystemClock.elapsedRealtime() - connectedMs));
                }
            }
            gatt.close();
        }
    }

    /** Android 10 is the only version that lets an app switch a phone's calls off beside this link. */
    static boolean supported() { return Build.VERSION.SDK_INT == Build.VERSION_CODES.Q; }

    /** Starts linking; false when Bluetooth refuses to start. The result shows in {@link #state}. */
    static boolean connect(Context context, BluetoothDevice device) { return connect(context, device, false); }

    private static boolean connect(Context context, BluetoothDevice device, boolean present) {
        String address = key(device.getAddress());
        close(address);
        Link link = new Link(address);
        link.answered = present;
        synchronized (LINKS) {
            CLOSED_HERE.remove(address);
            TRIED.put(address, link.startedMs);
            LINKS.put(address, link);
            try {
                link.client = device.connectGatt(context, false, link, BluetoothDevice.TRANSPORT_BREDR);
            } finally {
                if (link.client == null) ended(link, 1);
            }
            return link.client != null;
        }
    }

    /** The car has this phone connected in another way, and it is time to try this link beside it. */
    static boolean shouldJoin(String address) {
        synchronized (LINKS) {
            Long before = TRIED.get(key(address));
            return !LINKS.containsKey(key(address)) && accepted(address)
                    && (before == null || SystemClock.elapsedRealtime() - before >= RETRY_MS);
        }
    }

    /**
     * This link ended while the phone may well be here: it was closed, or it went with the app. So link again without
     * waiting for a turn, before the gap looks like the phone leaving.
     */
    static boolean shouldRelink(String address) {
        synchronized (LINKS) {
            Long closed = CLOSED_HERE.get(key(address));
            return (closed != null && SystemClock.elapsedRealtime() - closed < RELINK_MS
                    || !TRIED.containsKey(key(address))) && !LINKS.containsKey(key(address)) && accepted(address);
        }
    }

    /** {@code present}: the car has the phone connected in another way, so a failure is a refusal. */
    static void link(Context context, String address, boolean present) {
        BluetoothDevice device = BluetoothAccessMonitor.findBonded(address);
        if (device != null) connect(context, device, present);
    }

    /** How often a link that ended counts as refused: not at all when the phone just isn't here. */
    static int refusals(boolean wasConnected, boolean answered, int status, long heldMs) {
        if (wasConnected) return status != OUT_OF_RANGE && heldMs < SHORT_MS ? MAX_REFUSALS : 0;
        return answered || status == BluetoothGatt.GATT_FAILURE ? 1 : 0;
    }

    /** {@link BluetoothProfile} state of this phone's plain link; an attempt without an answer in time ends here. */
    static int state(String address) {
        Link late;
        synchronized (LINKS) {
            Link link = LINKS.get(key(address));
            if (link == null) return BluetoothProfile.STATE_DISCONNECTED;
            if (link.state != BluetoothProfile.STATE_CONNECTING
                    || SystemClock.elapsedRealtime() - link.startedMs < CONNECT_TIMEOUT_MS) return link.state;
            ended(link, link.answered ? 1 : 0);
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

    /** The phone's calls could not be switched on yet: hold it, and hand it back on a later tick. */
    static void keep(String address) {
        synchronized (LINKS) {
            Link link = LINKS.get(key(address));
            if (link != null) link.handingBack = false;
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
            ended(link, 0);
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
            TRIED.clear();
            CLOSED_HERE.clear();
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
    private static void ended(Link link, int refusals) {
        LINKS.remove(link.address);
        // The car switches its Bluetooth off right after the power, and every link with it.
        if (refusals == 0 || !radioOn()) {
            REFUSALS.remove(link.address);
            return;
        }
        Integer before = REFUSALS.get(link.address);
        REFUSALS.put(link.address, before == null ? refusals : before + refusals);
    }

    private static boolean radioOn() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        return adapter != null && adapter.getState() == BluetoothAdapter.STATE_ON;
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
