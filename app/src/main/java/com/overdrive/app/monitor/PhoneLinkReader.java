package com.overdrive.app.monitor;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.os.Build;

import com.overdrive.app.remoteaccess.RemoteAccessSettings;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads one {@link PhoneLink} answer from Android's Bluetooth stack. Never throws: a read that fails
 * leaves its source unread, and {@link PhoneLink#resolve} decides what that means.
 *
 * <p>The app process passes the client profiles' bound proxies. The daemon passes none: a shell-UID
 * process can't bind them (nor receive broadcasts), so it reads the adapter-level profile states,
 * which are plain Binder calls.
 */
public final class PhoneLinkReader {
    private static volatile Method bydList;
    private static volatile boolean bydProbed;
    private static volatile Method linkUp;
    private static volatile boolean linkProbed;

    private PhoneLinkReader() {}

    /**
     * @param proxies the client profiles' proxies by profile id, or null
     * @param requirePaired see {@link PhoneLink.Inputs#requirePaired}
     */
    public static PhoneLink.Snapshot read(BluetoothAdapter adapter, Map<Integer, BluetoothProfile> proxies,
                                          boolean requirePaired) {
        try {
            if (adapter == null) return PhoneLink.unknown("no Bluetooth adapter");
            PhoneLink.Inputs in = new PhoneLink.Inputs();
            in.requirePaired = requirePaired;
            int radio = adapter.getState();
            in.radio = radio == BluetoothAdapter.STATE_ON ? PhoneLink.RADIO_ON
                    : radio >= BluetoothAdapter.STATE_OFF && radio <= BluetoothAdapter.STATE_TURNING_OFF
                    ? PhoneLink.RADIO_OFF : PhoneLink.RADIO_UNKNOWN;
            if (in.radio != PhoneLink.RADIO_ON) return PhoneLink.resolve(in);
            for (int p : PhoneLink.PROFILES) {
                BluetoothProfile proxy = proxies == null ? null : proxies.get(p);
                if (proxy != null) {
                    try {
                        in.proxies.put(p, devices(proxy.getConnectedDevices()));
                    } catch (Throwable unread) {
                        // left unread
                    }
                }
                try {
                    in.states.put(p, adapter.getProfileConnectionState(p));
                } catch (Throwable unread) {
                    // left unread
                }
            }
            in.byd = bydDevices(adapter);
            Set<BluetoothDevice> bonded = null;
            if (requirePaired) {
                bonded = bonded(adapter);
                in.paired = bonded == null ? -1 : bonded.size();
            }
            PhoneLink.Snapshot s = PhoneLink.resolve(in);
            Set<String> quiet = s.connected ? Collections.emptySet() : RemoteAccessSettings.phonesHeldWithoutCalls();
            if (!quiet.isEmpty()) {
                if (bonded == null) bonded = bonded(adapter);
                in.parked = proven(bonded, quiet);
                s = PhoneLink.resolve(in);
            }
            // The last resort, and the device's identity when only an adapter-level state showed it.
            if (s.known && (!s.connected || s.device != null)) return s;
            if (bonded == null) bonded = bonded(adapter);
            if (bonded == null) return s;
            in.paired = bonded.size();
            in.linked = linked(bonded);
            return PhoneLink.resolve(in);
        } catch (Throwable t) {
            return PhoneLink.unknown(t.getClass().getSimpleName());
        }
    }

    private static List<PhoneLink.Device> devices(Iterable<?> list) {
        List<PhoneLink.Device> out = new ArrayList<>(2);
        if (list == null) return out;
        for (Object o : list) {
            if (o instanceof BluetoothDevice) out.add(device((BluetoothDevice) o));
        }
        return out;
    }

    /** Its name, else (Android 11 and later) the alias set on the car; the published name since before this class. */
    private static PhoneLink.Device device(BluetoothDevice d) {
        String name = null;
        try {
            name = d.getName();
        } catch (Throwable ignored) {
            // unknown for now
        }
        if ((name == null || name.trim().isEmpty()) && Build.VERSION.SDK_INT >= 30) {
            try {
                name = d.getAlias();
            } catch (Throwable ignored) {
                // unknown for now
            }
        }
        return new PhoneLink.Device(d.getAddress(), name);
    }

    /** BYD's {@code BluetoothAdapter.getConnectDevices()} (a Set of devices), or null where absent or failing. */
    private static List<PhoneLink.Device> bydDevices(BluetoothAdapter adapter) {
        if (!bydProbed) {
            try {
                bydList = adapter.getClass().getMethod("getConnectDevices");
            } catch (Throwable absent) {
                bydList = null;
            }
            bydProbed = true;
        }
        Method m = bydList;
        if (m == null) return null;
        try {
            Object r = m.invoke(adapter);
            if (r instanceof Iterable) return devices((Iterable<?>) r);
            if (r instanceof BluetoothDevice[]) return devices(java.util.Arrays.asList((BluetoothDevice[]) r));
            return null;
        } catch (Throwable failed) {
            return null;
        }
    }

    private static Set<BluetoothDevice> bonded(BluetoothAdapter adapter) {
        try {
            return adapter.getBondedDevices();
        } catch (Throwable unread) {
            return null;
        }
    }

    /** Those of {@code phones} on an encrypted link: an address alone can be imitated, the pairing key can't. */
    private static List<PhoneLink.Device> proven(Set<BluetoothDevice> bonded, Set<String> phones) {
        List<BluetoothDevice> up = new ArrayList<>(2);
        if (bonded != null) for (BluetoothDevice d : bonded) {
            try {
                if (phones.contains(d.getAddress())
                        && Boolean.TRUE.equals(BluetoothDevice.class.getMethod("isEncrypted").invoke(d))) up.add(d);
            } catch (Throwable unread) {
                // not proven
            }
        }
        return devices(up);
    }

    /** Paired devices with a live link (hidden {@code BluetoothDevice.isConnected()}), or null where it is missing. */
    private static List<PhoneLink.Device> linked(Set<BluetoothDevice> bonded) {
        if (!linkProbed) {
            try {
                linkUp = BluetoothDevice.class.getMethod("isConnected");
            } catch (Throwable absent) {
                linkUp = null;
            }
            linkProbed = true;
        }
        Method m = linkUp;
        if (m == null) return null;
        List<BluetoothDevice> up = new ArrayList<>(2);
        for (BluetoothDevice d : bonded) {
            try {
                if (Boolean.TRUE.equals(m.invoke(d))) up.add(d);
            } catch (Throwable ignored) {
                // try the next one
            }
        }
        return devices(up);
    }
}
