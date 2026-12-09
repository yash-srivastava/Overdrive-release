package com.overdrive.app.keygrab;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Passive key logger, on every car, whatever the settings. It never grabs: it reads the
 * button devices alongside Android, so every key still works as before. Its only output is
 * local, for learning what other cars' buttons send before exclusive capture is offered there:
 * <ul>
 *   <li>the input device list (name, ids, and which .kl layout Android uses for it), logged
 *       when it changes;</li>
 *   <li>a line the first time a key is seen on a device (raw code, Android keycode, label,
 *       hold time);</li>
 *   <li>per device and key: count and shortest/longest hold, in {@code key_observer.json} and
 *       at GET /api/keymap/keys.</li>
 * </ul>
 * Devices with absolute or relative axes (touch screens, pointers) are left out, and so is
 * our own uinput clone. While exclusive capture has a device grabbed, that device delivers
 * nothing here; the grab loop records its keys instead.
 */
final class KeyObserver {

    private static final DaemonLogger log = DaemonLogger.getInstance("KeyObserver");

    private static final long RESCAN_MS = 5 * 60_000L;
    private static final long FLUSH_MS = 30_000L;
    private static final int READ_TIMEOUT_MS = 1000;
    private static final String CLONE_PHYS = "overdrive-keygrab";

    private static final class Dev {
        final String path, name;
        final KeyLayout layout;
        Dev(String path, String name, KeyLayout layout) { this.path = path; this.name = name; this.layout = layout; }
    }

    private KeyObserver() {}

    static void start(String nativeLibDir) {
        Thread t = new Thread(() -> {
            if (!KeyGrabNative.load(nativeLibDir)) {
                log.warn("not observing: libkeygrab: " + KeyGrabNative.loadError());
                return;
            }
            run();
        }, "KeyObserver");
        t.setDaemon(true);
        t.start();
    }

    private static void run() {
        List<Dev> devs = new ArrayList<>();
        String lastInventory = "";
        long nextScan = 0, nextFlush = 0;
        int[] ev = new int[5];
        while (true) {
            try {
                long now = System.currentTimeMillis();
                if (now >= nextScan) {
                    nextScan = now + RESCAN_MS;
                    List<JSONObject> inventory = new ArrayList<>();
                    devs = scan(inventory);
                    String inv = inventory.toString();
                    if (!inv.equals(lastInventory)) {
                        lastInventory = inv;
                        for (JSONObject d : inventory) log.info("device " + d);
                        SteeringKeys.setDevices(inventory);
                    }
                    String[] paths = new String[devs.size()];
                    for (int i = 0; i < paths.length; i++) paths[i] = devs.get(i).path;
                    KeyGrabNative.nativeObserveSet(paths);
                }
                if (now >= nextFlush) {
                    nextFlush = now + FLUSH_MS;
                    SteeringKeys.flush();
                }
                int rc = KeyGrabNative.nativeObserveRead(ev, READ_TIMEOUT_MS);
                if (rc < 0) { Thread.sleep(READ_TIMEOUT_MS); continue; }
                if (rc == 0 || ev[0] < 0 || ev[0] >= devs.size()) continue;
                Dev d = devs.get(ev[0]);
                int raw = ev[1], value = ev[2];
                int code = d.layout == null ? -1 : d.layout.toAndroid(raw);
                String label = d.layout == null ? null : d.layout.label(raw);
                long tMs = ev[3] * 1000L + ev[4] / 1000;
                if (SteeringKeys.record(d.name, raw, code, label, value, tMs)) {
                    log.info("first key on '" + d.name + "': raw=" + raw + " key=" + code
                            + " label=" + label + " " + (value == 1 ? "DOWN" : value == 0 ? "UP" : "REPEAT"));
                }
            } catch (InterruptedException e) {
                KeyGrabNative.nativeObserveClose();
                return;
            } catch (Throwable t) {
                log.warn("observer error: " + t);
                try { Thread.sleep(10_000L); } catch (InterruptedException e) { return; }
            }
        }
    }

    /** Button devices under /dev/input, with their layout. Fills [inventory] with every input device. */
    private static List<Dev> scan(List<JSONObject> inventory) {
        List<Dev> out = new ArrayList<>();
        File[] nodes = new File("/dev/input").listFiles();
        if (nodes == null) return out;
        java.util.Arrays.sort(nodes);
        Map<String, KeyLayout> layouts = new HashMap<>();
        for (File n : nodes) {
            if (!n.getName().startsWith("event")) continue;
            String info = KeyGrabNative.nativeDescribe(n.getPath());
            if (info == null) continue;
            String[] f = info.split("\\|", -1);
            if (f.length < 7) continue;
            String name = f[0], phys = f[1], flags = f[6];
            int vendor = hex(f[3]), product = hex(f[4]), version = hex(f[5]);
            boolean buttons = flags.contains("k") && !flags.contains("a") && !flags.contains("r")
                    && !CLONE_PHYS.equals(phys);
            String kl = KeyLayout.findPath(name, vendor, product, version);
            JSONObject d = new JSONObject();
            try {
                d.put("path", n.getPath());
                d.put("name", name);
                if (!phys.isEmpty()) d.put("phys", phys);
                d.put("ids", f[2] + ":" + f[3] + ":" + f[4] + ":" + f[5]);
                d.put("flags", flags);
                d.put("layout", kl == null ? JSONObject.NULL : kl);
                d.put("observed", buttons);
            } catch (Throwable ignored) { }
            inventory.add(d);
            if (!buttons) continue;
            KeyLayout l = null;
            if (kl != null) {
                l = layouts.get(kl);
                if (l == null) {
                    try { l = KeyLayout.load(kl); layouts.put(kl, l); } catch (Throwable ignored) { }
                }
            }
            out.add(new Dev(n.getPath(), name, l));
        }
        return out;
    }

    private static int hex(String s) {
        try { return Integer.parseInt(s, 16); } catch (Throwable t) { return 0; }
    }
}
