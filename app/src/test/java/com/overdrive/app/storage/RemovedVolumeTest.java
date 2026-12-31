package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public class RemovedVolumeTest {
    // The camera daemon's mounts on a BYD Seal (DiLink 3), with the SD card in.
    private static final List<String> MOUNTS = Arrays.asList(
            "/dev/block/bootdevice/by-name/userdata /mnt/media_rw/sdcardv f2fs rw,lazytime 0 0",
            "/data/media /storage/emulated sdcardfs rw,nosuid 0 0",
            "/dev/block/vold/public:8,97 /mnt/media_rw/4A21-0000 exfat rw,dirsync 0 0",
            "/mnt/media_rw/4A21-0000 /storage/4A21-0000 sdcardfs rw,nosuid 0 0");

    @Test
    public void findsTheBlockDeviceOfAMountedVolume() {
        assertEquals("8:97", RemovedVolume.mountedDevice(MOUNTS, "4A21-0000"));
        assertNull("another volume", RemovedVolume.mountedDevice(MOUNTS, "1234-ABCD"));
        assertNull("not a removable volume", RemovedVolume.mountedDevice(MOUNTS, "sdcardv"));
        assertNull(RemovedVolume.mountedDevice(MOUNTS, ""));
        assertNull(RemovedVolume.mountedDevice(MOUNTS, null));
        assertNull(RemovedVolume.mountedDevice(new ArrayList<>(), "4A21-0000"));
    }

    @Test
    public void watchesOnlyADeviceThatExists() {
        List<String> asked = new ArrayList<>();
        assertEquals("8:97", RemovedVolume.deviceToWatch(MOUNTS, "4A21-0000", device -> asked.add(device)));
        assertEquals(Arrays.asList("8:97"), asked);
        assertNull("a mount left over from a removed card",
                RemovedVolume.deviceToWatch(MOUNTS, "4A21-0000", device -> false));
        assertNull("not mounted", RemovedVolume.deviceToWatch(MOUNTS, "1234-ABCD", device -> true));
    }

    @Test
    public void aVolumeWithNothingStoredOnItIsNotTreatedAsFaulty() {
        StorageManager.StorageType sd = StorageManager.StorageType.SD_CARD;
        StorageManager.StorageType usb = StorageManager.StorageType.USB;
        StorageManager.StorageType internal = StorageManager.StorageType.INTERNAL;
        assertFalse("a music stick", StorageManager.isStoredOn(usb, sd, sd, internal));
        assertTrue(StorageManager.isStoredOn(sd, sd, internal, internal));
        assertTrue(StorageManager.isStoredOn(sd, internal, sd, internal));
        assertTrue("trips only", StorageManager.isStoredOn(usb, internal, internal, usb));
    }

    @Test
    public void letsGoOfTheFilesOnThatVolumeOnly() {
        Map<String, String> open = new TreeMap<>();
        open.put("5", "/storage/4A21-0000/Overdrive/recordings/cam_1.mp4.tmp");
        open.put("6", "/storage/emulated/0/Overdrive/recordings/cam_2.mp4.tmp");
        open.put("7", "socket:[123]");
        open.put("8", "/mnt/media_rw/4A21-0000/Overdrive/recordings/cam_1.mp4.tmp.journal");
        open.put("9", null);  // closed meanwhile
        List<Integer> discarded = new ArrayList<>();
        RemovedVolume.OpenFiles files = new RemovedVolume.OpenFiles() {
            @Override public String[] numbers() { return open.keySet().toArray(new String[0]); }
            @Override public String target(String number) { return open.get(number); }
            @Override public void discard(int number) throws Exception {
                if (number == 5 && discarded.isEmpty()) {
                    discarded.add(-5);
                    throw new Exception("EBUSY");
                }
                discarded.add(number);
                open.put(String.valueOf(number), "/dev/null");
            }
        };
        assertEquals("one that fails does not stop the others", 1, RemovedVolume.letGo(files, "4A21-0000").size());
        assertEquals("the next pass takes it", 1, RemovedVolume.letGo(files, "4A21-0000").size());
        assertEquals(Arrays.asList(-5, 8, 5), discarded);
        assertTrue(RemovedVolume.letGo(files, "4A21-0000").isEmpty());
        assertTrue("never every file", RemovedVolume.letGo(files, "").isEmpty());
        assertTrue(RemovedVolume.letGo(files, null).isEmpty());
    }
}
