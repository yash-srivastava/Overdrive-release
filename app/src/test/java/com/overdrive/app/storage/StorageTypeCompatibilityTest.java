package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class StorageTypeCompatibilityTest {

    @Test
    public void parsesCanonicalAndLegacySdCardValues() {
        assertEquals(StorageManager.StorageType.SD_CARD,
                StorageManager.parseStorageType("SD_CARD"));
        assertEquals(StorageManager.StorageType.SD_CARD,
                StorageManager.parseStorageType("SDCARD"));
        assertEquals(StorageManager.StorageType.SD_CARD,
                StorageManager.parseStorageType(" sdcard "));
        assertEquals(StorageManager.StorageType.SD_CARD,
                StorageManager.parseStorageType("sd_card"));
    }

    @Test
    public void keepsUsbAndInternalValues() {
        assertEquals(StorageManager.StorageType.USB,
                StorageManager.parseStorageType(" USB "));
        assertEquals(StorageManager.StorageType.INTERNAL,
                StorageManager.parseStorageType("INTERNAL"));
    }

    @Test
    public void unknownOrMissingValuesFailSafeToInternal() {
        assertEquals(StorageManager.StorageType.INTERNAL,
                StorageManager.parseStorageType("unknown"));
        assertEquals(StorageManager.StorageType.INTERNAL,
                StorageManager.parseStorageType(null));
    }
}
