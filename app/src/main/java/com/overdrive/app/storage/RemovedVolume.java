package com.overdrive.app.storage;

import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileReader;
import java.io.IOException;
import java.util.List;
import java.util.function.Predicate;

/**
 * An SD card or USB drive that leaves the bus while it is mounted. vold then unmounts it, and a few seconds later signals
 * every process that still has a file open there: SIGINT, SIGTERM, SIGKILL. The camera daemon records to the card, so it
 * would die, and the cluster and launcher panes with it.
 */
final class RemovedVolume {
    private static final String MEDIA_RW = "/mnt/media_rw/";
    private static final String VOLD_DEVICE = "/dev/block/vold/public:";

    private RemovedVolume() {}

    /** The "major:minor" mounted as volume {@code uuid}, or null when it is not mounted from a block device. */
    static String mountedDevice(List<String> mounts, String uuid) {
        if (uuid == null || uuid.isEmpty()) return null;
        for (String line : mounts) {
            String[] f = line.split(" ");
            if (f.length < 2 || !f[0].startsWith(VOLD_DEVICE) || !f[1].equals(MEDIA_RW + uuid)) continue;
            int[] dev = StorageManager.parsePublicVolumeDevice(f[0].substring(f[0].lastIndexOf('/') + 1));
            if (dev != null) return dev[0] + ":" + dev[1];
        }
        return null;
    }

    /**
     * The device to watch for volume {@code uuid}, or null while there is none. One that does not exist now can't be seen
     * going away: a mount left over from a removed card, or firmware where /sys/dev/block is not readable.
     */
    static String deviceToWatch(List<String> mounts, String uuid, Predicate<String> exists) {
        String device = mountedDevice(mounts, uuid);
        return device != null && exists.test(device) ? device : null;
    }

    static List<String> readMounts() {
        List<String> lines = new java.util.ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/mounts"))) {
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
        } catch (IOException ignored) {
            // no answer this time
        }
        return lines;
    }

    /** Whether the kernel still has the block device. */
    static boolean deviceExists(String device) {
        return new File("/sys/dev/block/" + device).exists();
    }

    /** The open files of a process: its /proc fd folder, and a way to point one elsewhere. */
    interface OpenFiles {
        String[] numbers();
        String target(String number);
        void discard(int number) throws Exception;
    }

    /**
     * Points every file open on volume {@code uuid} at /dev/null, so vold finds none. The owner keeps a valid descriptor:
     * its writes go nowhere, and it closes the file as usual whenever it gets there. Closing them here instead would let
     * the owner write to, or close, whatever file gets the number next.
     *
     * @return the paths let go
     */
    static List<String> letGo(OpenFiles files, String uuid) {
        List<String> paths = new java.util.ArrayList<>();
        if (uuid == null || uuid.isEmpty()) return paths;
        String[] numbers = files.numbers();
        if (numbers == null) return paths;
        for (String number : numbers) {
            String target = files.target(number);
            if (!StorageManager.isOnVolume(target, "/" + uuid)) continue;
            try {
                files.discard(Integer.parseInt(number));
                paths.add(target);
            } catch (Exception ignored) {
                // the next pass tries again
            }
        }
        return paths;
    }

    static List<String> letGoOwnFiles(String uuid) throws Exception {
        FileDescriptor nowhere = Os.open("/dev/null", OsConstants.O_RDWR, 0);
        try {
            return letGo(new OpenFiles() {
                @Override public String[] numbers() {
                    return new File("/proc/self/fd").list();
                }
                @Override public String target(String number) {
                    try {
                        return Os.readlink("/proc/self/fd/" + number);
                    } catch (Exception closed) {
                        return null;
                    }
                }
                @Override public void discard(int number) throws Exception {
                    Os.dup2(nowhere, number);
                }
            }, uuid);
        } finally {
            Os.close(nowhere);
        }
    }
}
