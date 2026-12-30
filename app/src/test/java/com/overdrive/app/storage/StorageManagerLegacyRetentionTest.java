package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public class StorageManagerLegacyRetentionTest {

    private static final long MB = 1024L * 1024L;

    @Test
    public void surveillanceRetentionKeepsOtherCategoryThumbnailsOutOfSharedRootStats()
            throws Exception {
        Path legacyBase = Files.createTempDirectory("legacy-media");
        Files.write(legacyBase.resolve("cam_X.mp4"), new byte[]{1, 2, 3});
        File cameraThumb = legacyBase.resolve("thumb_cam_X_a1_100.jpg").toFile();
        Files.write(cameraThumb.toPath(), new byte[]{4, 5, 6, 7});
        File eventThumb = legacyBase.resolve("thumb_event_new_a2_100.jpg").toFile();
        Files.write(eventThumb.toPath(), new byte[]{8, 9});

        File olderEvent = sparseFile(legacyBase.resolve("event_old.mp4"), 60 * MB);
        File newerEvent = sparseFile(legacyBase.resolve("event_new.mp4"), 60 * MB);
        long now = System.currentTimeMillis();
        assertTrue(olderEvent.setLastModified(now - 2 * 60 * 60 * 1000L));
        assertTrue(newerEvent.setLastModified(now - 60 * 60 * 1000L));

        StorageManager manager = allocateWithoutConstructor();
        setField(manager, "surveillanceDir", legacyBase.toFile());
        setField(manager, "surveillanceStorageType", StorageManager.StorageType.INTERNAL);
        setField(manager, "surveillanceCleanupLock", new Object());
        setField(manager, "encoderWritingProbe", (BooleanSupplier) () -> false);
        setField(manager, "deferredCleanupDirs", ConcurrentHashMap.newKeySet());
        setField(manager, "parkedClips", ConcurrentHashMap.newKeySet());
        setField(manager, "poolChangeSeq", poolChangeSequences());
        setField(manager, "enforcementSizes", new HashMap<>());
        setField(manager, "categoryStatCacheLock", new Object());
        setField(manager, "cachedCategoryStats", new HashMap<>());

        Field limit = StorageManager.class.getDeclaredField("surveillanceLimitMb");
        limit.setAccessible(true);
        long previousLimit = limit.getLong(null);
        try {
            limit.setLong(null, 100L);
            assertTrue(manager.ensureSurveillanceSpace(0));

            assertTrue("recording thumbnail must survive surveillance retention", cameraThumb.isFile());
            assertTrue("recording clip must remain in the shared root",
                    new File(legacyBase.toFile(), "cam_X.mp4").isFile());
            assertTrue("surveillance thumbnail must remain counted with its owner", eventThumb.isFile());
            assertFalse("old surveillance clip should be reaped", olderEvent.exists());
            assertTrue("newer surveillance clip should remain under the limit", newerEvent.isFile());

            Method scan = StorageManager.class.getDeclaredMethod(
                    "scanCategoryStats", String.class, java.util.List.class, String.class);
            scan.setAccessible(true);
            Object stats = scan.invoke(manager, "surveillance",
                    Arrays.asList(legacyBase.toFile()), "event_");
            Field size = stats.getClass().getDeclaredField("sizeBytes");
            Field count = stats.getClass().getDeclaredField("count");
            size.setAccessible(true);
            count.setAccessible(true);
            assertEquals(60 * MB + eventThumb.length(), size.getLong(stats));
            assertEquals(1, count.getInt(stats));
        } finally {
            limit.setLong(null, previousLimit);
        }
    }

    private static File sparseFile(Path path, long length) throws Exception {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.setLength(length);
        }
        return path.toFile();
    }

    private static Map<String, AtomicLong> poolChangeSequences() {
        Map<String, AtomicLong> sequences = new HashMap<>();
        for (String category : new String[]{"recordings", "surveillance", "proximity"}) {
            sequences.put(category, new AtomicLong());
        }
        return sequences;
    }

    private static StorageManager allocateWithoutConstructor() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        return (StorageManager) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StorageManager.class);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
