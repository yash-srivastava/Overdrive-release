package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** An SD card or USB drive missing at daemon start must not cut a large persisted limit (#2328). */
public class StorageLimitUnmountedClampTest {

    private static final long LIMIT_ABOVE_100_GB_MB = 483_100L;

    @Test
    public void loadAndSetterCeilingKeepsLargeLimitWhileExternalIsUnmounted() throws Exception {
        StorageManager manager = allocateWithoutConstructor();  // sdCardAvailable/usbAvailable = false

        for (StorageManager.StorageType type : externalTypes()) {
            long ceiling = (Long) method("loadTimeCeilingMb", StorageManager.StorageType.class)
                    .invoke(manager, type);
            assertTrue(type + " ceiling must not cut a 483,100 MB limit", ceiling >= LIMIT_ABOVE_100_GB_MB);
            assertTrue(type + " ceiling must survive the MB to bytes conversion",
                    ceiling <= Long.MAX_VALUE / (1024L * 1024L));
        }
    }

    /** Nor may a mounted one that reads as 0 bytes for a moment. */
    @Test
    public void loadAndSetterCeilingKeepsLargeLimitWhileAMountedExternalReadsAsEmpty() throws Exception {
        StorageManager manager = allocateWithoutConstructor();  // no paths, so every size reads as 0
        for (String mounted : new String[] {"sdCardAvailable", "usbAvailable"}) {
            Field field = StorageManager.class.getDeclaredField(mounted);
            field.setAccessible(true);
            field.setBoolean(manager, true);
        }

        for (StorageManager.StorageType type : externalTypes()) {
            long ceiling = (Long) method("loadTimeCeilingMb", StorageManager.StorageType.class)
                    .invoke(manager, type);
            assertTrue(type + " ceiling must not cut a 483,100 MB limit", ceiling >= LIMIT_ABOVE_100_GB_MB);
        }
    }

    @Test
    public void reclampHoldsLimitWhileExternalIsUnmounted() throws Exception {
        StorageManager manager = allocateWithoutConstructor();
        Method reclamp = method("reclampTargetMb", StorageManager.StorageType.class, long.class);

        for (StorageManager.StorageType type : externalTypes()) {
            assertEquals(LIMIT_ABOVE_100_GB_MB,
                    ((Long) reclamp.invoke(manager, type, LIMIT_ABOVE_100_GB_MB)).longValue());
            assertEquals(0L, ((Long) reclamp.invoke(manager, type, 0L)).longValue());
        }
    }

    private static StorageManager.StorageType[] externalTypes() {
        return new StorageManager.StorageType[] {
                StorageManager.StorageType.SD_CARD, StorageManager.StorageType.USB };
    }

    private static Method method(String name, Class<?>... types) throws Exception {
        Method m = StorageManager.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m;
    }

    private static StorageManager allocateWithoutConstructor() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        return (StorageManager) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StorageManager.class);
    }
}
