package com.overdrive.app.remoteaccess;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The parked car's link to a trusted phone without hands-free (#2661). A phone moves its calls to any hands-free
 * device that connects, also during a call; this link carries neither calls nor music, and signal strength reads from
 * it the same way. The car mostly connects hands-free first, so this link joins it, and once it holds
 * {@link ParkedPhoneAudioGuard} switches the phone's calls off. A link lasts while this process keeps it open, and
 * {@link AndroidParkedPhoneAudio#handBack} swaps it for hands-free when the car powers on.
 */
final class ParkedPlainLink {
    /** What the car connects to on the phone. Neither asks the phone's owner anything. */
    enum Way {
        /**
         * Android's Bluetooth file sharing: open to every paired device, and silent until a file is sent. While it is
         * held, the phone can't receive one from another device. iPhones don't have it.
         */
        FILES,
        /** A classic GATT client, which some phone makers switch off. */
        GATT
    }

    /** Failed tries in a row, with the phone there, before a way counts as refused for the rest of the park. */
    static final int MAX_REFUSALS = 3;
    static final long CONNECT_TIMEOUT_MS = 20_000L;
    /** Bluetooth may already report no link while ours is only just up; past this it really is gone. */
    private static final long SETTLE_MS = 5_000L;
    /** A link that ends sooner, other than by distance, won't last on this phone or car. */
    private static final long SHORT_MS = 10_000L;
    /** By now Bluetooth has dropped a phone that left; one that only closed our link is still connected. */
    private static final long LEFT_MS = 500L;
    private static final long RETRY_MS = BluetoothPhoneReconnectController.RETRY_INTERVAL_MS;
    /** A link that was closed longer ago than this waits for its turn like any other. */
    private static final long RELINK_MS = 10_000L;
    /** HCI "connection timeout": the phone went out of range. */
    private static final int OUT_OF_RANGE = 0x08;
    private static final int UNKNOWN = -1;
    private static final UUID OBJECT_PUSH = UUID.fromString("00001105-0000-1000-8000-00805f9b34fb");

    private static final Map<String, Phone> PHONES = new HashMap<>();
    /** Which way has held each phone, kept across restarts. */
    private static SharedPreferences saved;

    private ParkedPlainLink() {}

    /** What is known about one phone; every use holds {@link #PHONES}. */
    static final class Phone {
        Link link;
        /** The way that has held this phone before, also in an earlier park. It goes first, and is not given up lightly. */
        Way known;
        /** The phone lists file sharing, or has no list to go by. */
        boolean listsFiles = true;
        /** When it was last tried; 0 when its link ended with the process or the last settings. */
        long triedMs;
        /** When its link was closed with the phone here. */
        long closedHereMs;
        String lastEnd = "";
        /** The services this phone lists, read once it refused something. */
        String services = "";
        private final Set<Way> refused = EnumSet.noneOf(Way.class);
        private int refusals;
        private long goneMs;
        private int goneReason = UNKNOWN;

        /** The way to try now; null when the phone refused them all. */
        Way way() {
            if (known != null) return known;
            Way first = listsFiles ? Way.FILES : Way.GATT, second = listsFiles ? Way.GATT : Way.FILES;
            return !refused.contains(first) ? first : !refused.contains(second) ? second : null;
        }

        /** A try or a link ended: {@code count} is what {@link #refusals} made of it. */
        void ended(Way way, int count) {
            refusals = count == 0 ? 0 : refusals + count;
            if (refusals < MAX_REFUSALS) return;
            refused.add(way);
            refusals = 0;
            if (known == way) known = null;
        }

        void forgetRefusals() {
            refused.clear();
            refusals = 0;
        }

        boolean refusedAny() { return refusals > 0 || !refused.isEmpty(); }
    }

    private abstract static class Link {
        final String address;
        final Phone phone;
        final BluetoothDevice device;
        final Way way;
        final long startedMs = SystemClock.elapsedRealtime();
        volatile int state = BluetoothProfile.STATE_CONNECTING;
        long connectedMs;
        boolean handingBack;
        /** The phone answered the page: a failure from here on is more likely a refusal than an absent phone. */
        boolean answered;

        Link(String address, Phone phone, BluetoothDevice device, Way way) {
            this.address = address;
            this.phone = phone;
            this.device = device;
            this.way = way;
        }

        /** False when Bluetooth refuses to start. */
        abstract boolean open();

        /** Closes the connection, also while it is being made. */
        abstract void end();

        final boolean phoneConnected() {
            return BluetoothAccessMonitor.connected(device, BluetoothAdapter.getDefaultAdapter());
        }

        final void up() {
            synchronized (PHONES) {
                if (phone.link != this) return;
                state = BluetoothProfile.STATE_CONNECTED;
                connectedMs = SystemClock.elapsedRealtime();
            }
        }

        /** The connection, or the try, is over; {@code here}: the phone was still connected after it. */
        final void down(boolean here, int status) {
            synchronized (PHONES) {
                if (phone.link != this) return;
                boolean connected = state == BluetoothProfile.STATE_CONNECTED;
                long now = SystemClock.elapsedRealtime();
                if (connected && here) phone.closedHereMs = now;
                // At the edge of its range a phone answers and is lost again, also one that this way has held before.
                boolean known = phone.known == way;
                over(this, refusals(connected, here || !connected && answered && !known, now - connectedMs, known),
                        status);
            }
        }
    }

    /** Held open without a word: the phone waits for a file that never comes. */
    private static final class FilesLink extends Link implements Runnable {
        private BluetoothSocket socket;

        FilesLink(String address, Phone phone, BluetoothDevice device) { super(address, phone, device, Way.FILES); }

        @Override boolean open() {
            try { socket = device.createRfcommSocketToServiceRecord(OBJECT_PUSH); }
            catch (IOException unavailable) { return false; }
            Thread thread = new Thread(this, "OverDrive-ParkedLink");
            thread.setDaemon(true);
            thread.start();
            return true;
        }

        @Override public void run() {
            try {
                socket.connect();
                up();
                InputStream in = socket.getInputStream();
                while (in.read() >= 0) { /* nothing the phone says matters */ }
            } catch (IOException | RuntimeException over) {
                // Refused, out of reach, or closed by either side: what Bluetooth says next tells which.
            }
            end();
            SystemClock.sleep(LEFT_MS);
            boolean here = phoneConnected();
            int reason = UNKNOWN;
            synchronized (PHONES) { if (phone.goneMs >= startedMs) reason = phone.goneReason; }
            down(here || state == BluetoothProfile.STATE_CONNECTED && reason != UNKNOWN && reason != OUT_OF_RANGE, reason);
        }

        @Override void end() {
            try { socket.close(); }
            catch (IOException | RuntimeException unavailable) {
                // Bluetooth is going away, and the link with it.
            }
        }
    }

    private static final class GattLink extends Link {
        private final Context context;
        private BluetoothGatt client;

        GattLink(String address, Phone phone, BluetoothDevice device, Context context) {
            super(address, phone, device, Way.GATT);
            this.context = context;
        }

        @Override boolean open() {
            client = device.connectGatt(context, false, new BluetoothGattCallback() {
                @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) up();
                    if (newState != BluetoothProfile.STATE_DISCONNECTED) return;
                    // GATT_FAILURE: there was no Bluetooth client to link with.
                    down(status == BluetoothGatt.GATT_FAILURE || (state == BluetoothProfile.STATE_CONNECTED
                            ? status != OUT_OF_RANGE : phoneConnected()), status);
                    gatt.close();
                }
            }, BluetoothDevice.TRANSPORT_BREDR);
            return client != null;
        }

        @Override void end() {
            if (client == null) return;
            try {
                client.disconnect();
                client.close();
            } catch (RuntimeException unavailable) {
                // Bluetooth is going away, and the link with it.
            }
        }
    }

    /** Android 10 is the only version that lets an app switch a phone's calls off beside this link. */
    static boolean supported() { return Build.VERSION.SDK_INT == Build.VERSION_CODES.Q; }

    /** Phones that held in an earlier park are known again from here on. */
    static void load(Context context) {
        SharedPreferences preferences = context.getSharedPreferences("parked_phone_link", Context.MODE_PRIVATE);
        synchronized (PHONES) { saved = preferences; }
    }

    /** Caller holds {@link #PHONES}. */
    private static void save(String address, Phone phone) {
        if (saved == null) return;
        SharedPreferences.Editor edit = saved.edit();
        (phone.known == null ? edit.remove(address) : edit.putString(address, phone.known.name())).apply();
    }

    /** Starts linking; false when Bluetooth refuses to start. The result shows in {@link #state}. */
    static boolean connect(Context context, BluetoothDevice device) { return connect(context, device, false); }

    private static boolean connect(Context context, BluetoothDevice device, boolean present) {
        String address = key(device.getAddress());
        close(address);
        boolean files = listsFiles(device);
        synchronized (PHONES) {
            Phone phone = phone(address);
            phone.listsFiles = files;
            Way way = phone.way();
            if (way == null) return false;
            Link link = way == Way.FILES ? new FilesLink(address, phone, device)
                    : new GattLink(address, phone, device, context);
            link.answered = present;
            phone.link = link;
            phone.triedMs = link.startedMs;
            phone.closedHereMs = 0;
            boolean started = false;
            try { started = link.open(); }
            finally { if (!started) over(link, 1, UNKNOWN); }
            return started;
        }
    }

    /** By the phone's own list, which the car read when they were paired. */
    private static boolean listsFiles(BluetoothDevice device) {
        ParcelUuid[] services = device.getUuids();
        if (services == null || services.length == 0) return true;
        for (ParcelUuid service : services) if (OBJECT_PUSH.equals(service.getUuid())) return true;
        return false;
    }

    /** The car has this phone connected in another way, and it is time to try this link beside it. */
    static boolean shouldJoin(String address) {
        synchronized (PHONES) {
            Phone phone = phone(address);
            return phone.link == null && phone.way() != null
                    && (phone.triedMs == 0 || SystemClock.elapsedRealtime() - phone.triedMs >= RETRY_MS);
        }
    }

    /**
     * This link ended while the phone may well be here: it was closed, or it went with the app. So link again without
     * waiting for a turn, before the gap looks like the phone leaving.
     */
    static boolean shouldRelink(String address) {
        synchronized (PHONES) {
            Phone phone = phone(address);
            return phone.link == null && phone.way() != null && (phone.triedMs == 0 || phone.closedHereMs != 0
                    && SystemClock.elapsedRealtime() - phone.closedHereMs < RELINK_MS);
        }
    }

    /** {@code present}: the car has the phone connected in another way, so a failure is a refusal. */
    static void link(Context context, String address, boolean present) {
        BluetoothDevice device = BluetoothAccessMonitor.findBonded(address);
        if (device != null) connect(context, device, present);
    }

    /**
     * How often a link or a try that ended counts as refused: not at all when the phone just isn't here. One that has
     * held this phone before may only be busy, with a file or with another car.
     */
    static int refusals(boolean wasConnected, boolean here, long heldMs, boolean known) {
        if (!here || wasConnected && heldMs >= SHORT_MS) return 0;
        return wasConnected && !known ? MAX_REFUSALS : 1;
    }

    /**
     * {@link BluetoothProfile} state of this phone's link. An attempt without an answer in time ends here, and a link
     * that has lasted is remembered.
     */
    static int state(String address) {
        Link late;
        synchronized (PHONES) {
            Phone phone = phone(address);
            Link link = phone.link;
            if (link == null) return BluetoothProfile.STATE_DISCONNECTED;
            long now = SystemClock.elapsedRealtime();
            if (link.state != BluetoothProfile.STATE_CONNECTING || now - link.startedMs < CONNECT_TIMEOUT_MS) {
                if (link.state == BluetoothProfile.STATE_CONNECTED && phone.known != link.way
                        && now - link.connectedMs >= SHORT_MS) {
                    phone.known = link.way;
                    save(link.address, phone);
                }
                return link.state;
            }
            over(link, link.phoneConnected() || link.answered && phone.known != link.way ? 1 : 0, UNKNOWN);
            late = link;
        }
        late.end();
        return BluetoothProfile.STATE_DISCONNECTED;
    }

    /** Linked, and not on its way back to hands-free. */
    static boolean held(String address) {
        if (state(address) != BluetoothProfile.STATE_CONNECTED) return false;
        synchronized (PHONES) {
            Link link = phone(address).link;
            return link != null && !link.handingBack;
        }
    }

    /** This link has held the phone before, so it can be counted on when the phone comes back. */
    static boolean known(String address) {
        synchronized (PHONES) { return phone(address).known != null; }
    }

    /** True once per link: the caller now asks for hands-free and then closes this link. */
    static boolean takeForHandBack(String address) {
        if (!held(address)) return false;
        synchronized (PHONES) {
            Link link = phone(address).link;
            if (link == null || link.handingBack) return false;
            return link.handingBack = true;
        }
    }

    /** The phone's calls could not be switched on yet: hold it, and hand it back on a later tick. */
    static void keep(String address) {
        synchronized (PHONES) {
            Link link = phone(address).link;
            if (link != null) link.handingBack = false;
        }
    }

    /** Anything to end or forget for this phone when the car powers on. */
    static boolean inUse(String address) {
        synchronized (PHONES) {
            Phone phone = phone(address);
            return phone.link != null || phone.refusedAny();
        }
    }

    /** Bluetooth reports no link to this phone: ours is gone too, even if nobody told us. */
    static void lost(String address) {
        Link link;
        synchronized (PHONES) {
            link = phone(address).link;
            if (link == null || link.state != BluetoothProfile.STATE_CONNECTED
                    || SystemClock.elapsedRealtime() - link.connectedMs < SETTLE_MS) return;
            over(link, 0, UNKNOWN);
        }
        link.end();
    }

    /** The next park tries this phone again. */
    static void forgetRefusals(String address) {
        synchronized (PHONES) { phone(address).forgetRefusals(); }
    }

    /** Phones linked or being linked. */
    static List<String> phones() {
        List<String> addresses = new ArrayList<>(), open = new ArrayList<>();
        synchronized (PHONES) {
            for (Map.Entry<String, Phone> phone : PHONES.entrySet())
                if (phone.getValue().link != null) addresses.add(phone.getKey());
        }
        for (String address : addresses) if (state(address) != BluetoothProfile.STATE_DISCONNECTED) open.add(address);
        return open;
    }

    /** False once the phone refused every way: it then gets hands-free until the car powers on. */
    static boolean accepted(String address) {
        synchronized (PHONES) { return phone(address).way() != null; }
    }

    /** A classic link to this phone came up while ours was being made. */
    static void answered(String address) {
        synchronized (PHONES) {
            Phone phone = PHONES.get(key(address));
            if (phone != null && phone.link != null) phone.link.answered = true;
        }
    }

    /** Bluetooth lost its last classic link to this phone; {@code reason} is the HCI one, or -1. */
    static void gone(String address, int reason) {
        synchronized (PHONES) {
            Phone phone = PHONES.get(key(address));
            if (phone == null) return;
            phone.goneMs = SystemClock.elapsedRealtime();
            phone.goneReason = reason;
        }
    }

    static void close(String address) {
        Link link;
        synchronized (PHONES) {
            Phone phone = phone(address);
            link = phone.link;
            phone.link = null;
        }
        if (link != null) link.end();
    }

    /** Ends every link and forgets the refusals: the next park tries each phone again. */
    static void closeAll() {
        List<Link> links = new ArrayList<>();
        synchronized (PHONES) {
            for (Phone phone : PHONES.values()) {
                if (phone.link != null) links.add(phone.link);
                phone.link = null;
            }
            PHONES.clear();
        }
        for (Link link : links) link.end();
    }

    /** For the proximity log: which link this phone has, or why it has none. */
    static String describe(String address) {
        int state = state(address);
        synchronized (PHONES) {
            Phone phone = phone(address);
            Way way = phone.link != null ? phone.link.way : phone.way();
            if (way == null) return "hands_free";
            return name(way) + (state == BluetoothProfile.STATE_CONNECTED ? ""
                    : state == BluetoothProfile.STATE_DISCONNECTED ? "_waiting" : "_connecting");
        }
    }

    /** For the proximity log: how the last link or try ended; empty before the first. */
    static String lastEnd(String address) {
        synchronized (PHONES) { return phone(address).lastEnd; }
    }

    /** For the proximity log: what a phone that refused something offers instead; empty before that. */
    static String services(String address) {
        synchronized (PHONES) { return phone(address).services; }
    }

    /** Caller holds {@link #PHONES}. */
    private static void over(Link link, int refusals, int status) {
        Phone phone = link.phone;
        phone.link = null;
        phone.lastEnd = name(link.way) + (link.state == BluetoothProfile.STATE_CONNECTED
                ? "_held_" + (SystemClock.elapsedRealtime() - link.connectedMs) / 1_000L + "s"
                : refusals > 0 ? "_refused" : "_no_answer") + (status == UNKNOWN ? "" : "_" + status);
        Way known = phone.known;
        // The car switches its Bluetooth off right after the power, and every link with it.
        phone.ended(link.way, radioOn() ? refusals : 0);
        if (known != phone.known) save(link.address, phone);
        if (refusals > 0) phone.services = listServices(link.device);
    }

    private static String listServices(BluetoothDevice device) {
        StringBuilder list = new StringBuilder();
        ParcelUuid[] services = device.getUuids();
        if (services != null) for (ParcelUuid service : services) {
            String id = service.toString();
            if (id.endsWith("-0000-1000-8000-00805f9b34fb"))
                list.append(list.length() == 0 ? "" : "_").append(id, 4, 8);
        }
        return list.toString();
    }

    private static boolean radioOn() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        return adapter != null && adapter.getState() == BluetoothAdapter.STATE_ON;
    }

    /** Caller holds {@link #PHONES}. */
    private static Phone phone(String address) {
        String key = key(address);
        Phone phone = PHONES.get(key);
        if (phone == null) {
            PHONES.put(key, phone = new Phone());
            String known = saved == null ? null : saved.getString(key, null);
            for (Way way : Way.values()) if (way.name().equals(known)) phone.known = way;
        }
        return phone;
    }

    private static String name(Way way) { return way.name().toLowerCase(Locale.US); }

    private static String key(String address) { return address == null ? "" : address.toUpperCase(Locale.US); }
}
