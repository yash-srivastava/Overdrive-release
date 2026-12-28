package com.overdrive.app.storage;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Brings a stuck SD card back without a restart. The DiLink 3 kernel refuses all access to a disk once its card reader has
 * reported a changed card, and never lifts that again. Taking the reader from the kernel's storage driver and giving it
 * back, through Android's USB service, makes the kernel create the disk anew. Nothing else on the USB bus is touched.
 */
final class SdReaderReattach implements AutoCloseable {
    /** A USB interface in a disk's sysfs path: {@code 1-1.3.1:1.0} is interface 0 of the device at port 1-1.3.1. */
    private static final Pattern INTERFACE = Pattern.compile("\\d+-[\\d.]+:\\d+\\.(\\d+)");

    private static final long TIMEOUT_MS = 20_000L;

    private final File interfaceDir;
    private final UsbDeviceConnection connection;
    private final UsbInterface storage;

    private SdReaderReattach(File interfaceDir, UsbDeviceConnection connection, UsbInterface storage) {
        this.interfaceDir = interfaceDir;
        this.connection = connection;
        this.storage = storage;
    }

    /** The sysfs folder of the USB interface a disk hangs off, or null for a disk that isn't a USB one. */
    static File interfaceOf(File disk) {
        for (File d = disk; d != null; d = d.getParentFile()) {
            if (INTERFACE.matcher(d.getName()).matches()) return d;
        }
        return null;
    }

    /** What the USB service calls the device in {@code dir}. */
    static String deviceName(File dir) throws IOException {
        try {
            return String.format(Locale.ROOT, "/dev/bus/usb/%03d/%03d",
                    Integer.parseInt(readLine(dir, "busnum")), Integer.parseInt(readLine(dir, "devnum")));
        } catch (NumberFormatException e) {
            throw new IOException("no USB address in " + dir);
        }
    }

    /**
     * Gets hold of the reader behind {@code disk}; changes nothing yet.
     *
     * @throws IOException with the reason when the USB service doesn't hand it out
     */
    static SdReaderReattach open(Context context, File disk) throws IOException {
        File interfaceDir = interfaceOf(disk);
        if (interfaceDir == null) throw new IOException(disk + " is not a USB disk");
        String name = deviceName(interfaceDir.getParentFile());
        UsbManager usb = context == null ? null : (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) throw new IOException("no USB service");
        Map<String, UsbDevice> devices = devices(usb);
        UsbDevice device = devices.get(name);
        if (device == null) {
            throw new IOException("the USB service doesn't list " + name + ", only " + devices.keySet()
                    + "; device files: " + Arrays.toString(new File(name).getParentFile().list()));
        }
        Matcher number = INTERFACE.matcher(interfaceDir.getName());
        UsbInterface storage = null;
        for (int i = 0; number.matches() && i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getId() == Integer.parseInt(number.group(1))
                    && candidate.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) storage = candidate;
        }
        if (storage == null) throw new IOException(name + " has no storage interface " + interfaceDir.getName());
        try {
            UsbManager.class.getMethod("grantPermission", UsbDevice.class).invoke(usb, device);
        } catch (ReflectiveOperationException e) {
            throw new IOException("no permission for " + name + ": " + (e.getCause() != null ? e.getCause() : e));
        }
        UsbDeviceConnection connection = usb.openDevice(device);
        if (connection == null) throw new IOException(name + " could not be opened");
        return new SdReaderReattach(interfaceDir, connection, storage);
    }

    /** Android won't read USB devices in a process set up as the system's own, as our daemons are, so it isn't one meanwhile. */
    private static Map<String, UsbDevice> devices(UsbManager usb) throws IOException {
        try {
            Class<?> type = Class.forName("android.app.ActivityThread");
            Object thread = type.getMethod("currentActivityThread").invoke(null);
            Field system = type.getDeclaredField("mSystemThread");
            system.setAccessible(true);
            boolean was = thread != null && system.getBoolean(thread);
            if (was) system.setBoolean(thread, false);
            try {
                return usb.getDeviceList();
            } finally {
                if (was) system.setBoolean(thread, true);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IOException("the USB devices can't be read: " + e);
        }
    }

    /**
     * Takes the reader from its driver and gives it back. Unmount the card first.
     *
     * @return the new disk's sysfs folder
     */
    File reattach() throws IOException, InterruptedException {
        File before = diskOf(interfaceDir);
        String[] failure = {"the kernel did not let go of the reader in time"};
        // The kernel may have to wait for I/O in flight, and nothing can interrupt that.
        Thread handover = new Thread(() -> failure[0] = !connection.claimInterface(storage, true)
                ? "its driver did not let go of the reader"
                : connection.releaseInterface(storage) ? null : "the reader did not go back to its driver", "SdReaderHandover");
        handover.setDaemon(true);
        handover.start();
        handover.join(TIMEOUT_MS);
        if (failure[0] != null) throw new IOException(failure[0]);
        long until = System.nanoTime() + TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < until) {
            File now = diskOf(interfaceDir);
            if (now != null && !now.equals(before)) return now;
            Thread.sleep(200L);
        }
        throw new IOException("the reader has no disk");
    }

    /** The disk of an interface, as {@code …/host1/target1:0:0/1:0:0:0/block/sdg}: the host number is new each time. */
    static File diskOf(File interfaceDir) {
        for (String[] step : new String[][]{{"host"}, {"target"}, {""}, {"block"}, {"sd"}}) {
            File next = null;
            File[] entries = interfaceDir.listFiles();
            if (entries != null) for (File f : entries) {
                boolean fits = step[0].isEmpty() ? f.getName().matches("\\d+:\\d+:\\d+:\\d+") : f.getName().startsWith(step[0]);
                if (fits && f.isDirectory()) next = f;
            }
            if (next == null) return null;
            interfaceDir = next;
        }
        return interfaceDir;
    }

    /** At most once a minute and six times an hour: a card that keeps failing must not be unmounted all the time. */
    static final class Budget {
        static final long GAP_MS = 60_000L;
        static final long WINDOW_MS = 60 * 60_000L;
        static final int TRIES = 6;

        private int tries;
        private long firstMs;
        private long lastMs;

        synchronized boolean take(long nowMs) {
            if (tries > 0 && nowMs - firstMs >= WINDOW_MS) tries = 0;
            if (tries >= TRIES || tries > 0 && nowMs - lastMs < GAP_MS) return false;
            if (tries++ == 0) firstMs = nowMs;
            lastMs = nowMs;
            return true;
        }

        synchronized boolean isSpent(long nowMs) {
            return tries >= TRIES && nowMs - firstMs < WINDOW_MS;
        }
    }

    private static String readLine(File dir, String name) throws IOException {
        try (BufferedReader in = new BufferedReader(new FileReader(new File(dir, name)))) {
            String line = in.readLine();
            return line == null ? "" : line.trim();
        }
    }

    @Override
    public void close() {
        connection.close();
    }
}
