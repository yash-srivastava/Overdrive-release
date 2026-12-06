package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public class StorageManagerMp4ListingTest {

    @Test
    public void missingRootIsUnavailableAndIncomplete() throws Exception {
        StorageManager manager = allocateWithoutConstructor();
        File missing = new File(Files.createTempDirectory("missing-root").toFile(), "gone");

        StorageManager.Mp4Listing listing = manager.listMp4FilesWithStatus(missing);

        assertFalse(listing.available);
        assertFalse(listing.complete);
        assertEquals(0, listing.files.length);
    }

    @Test
    public void directListingIsAvailableCompleteAndFiltered() throws Exception {
        StorageManager manager = allocateWithoutConstructor();
        Path directory = Files.createTempDirectory("complete-root");
        Files.write(directory.resolve("cam.mp4"), "video".getBytes(StandardCharsets.UTF_8));
        Files.write(directory.resolve("cam.json"), "{}".getBytes(StandardCharsets.UTF_8));
        Files.write(directory.resolve("other.JSON"), "{}".getBytes(StandardCharsets.UTF_8));

        StorageManager.Mp4Listing listing =
                manager.listMp4FilesWithStatus(directory.toFile());

        assertTrue(listing.available);
        assertTrue(listing.complete);
        assertEquals(1, listing.files.length);
        assertEquals("cam.mp4", listing.files[0].getName());
        File sidecar = directory.resolve("cam.json").toFile();
        assertEquals(sidecar, listing.resolveSidecar(sidecar));
        File caseVariant = directory.resolve("other.json").toFile();
        assertEquals(caseVariant, listing.resolveSidecar(caseVariant));
        assertNull(listing.resolveSidecar(directory.resolve("missing.json").toFile()));
    }

    @Test
    public void fallbackListingDoesNotAssumeSidecarAbsence() {
        File sidecar = new File("/recordings/cam.json");
        for (boolean complete : new boolean[]{false, true}) {
            StorageManager.Mp4Listing listing =
                    new StorageManager.Mp4Listing(new File[0], true, complete);
            assertEquals(sidecar, listing.resolveSidecar(sidecar));
        }
    }

    @Test
    public void stuckDirectListingReturnsAtDeadline() {
        File blocking = new File("/blocking") {
            private final CountDownLatch never = new CountDownLatch(1);

            @Override
            public File[] listFiles(java.io.FileFilter filter) {
                try {
                    never.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }
        };
        long started = System.nanoTime();

        StorageManager.DirListing result = StorageManager.listFilesDirectWithStatus(
                blocking, file -> true, 25L);

        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertFalse(result.complete);
        assertEquals(0, result.files.length);
        assertTrue("bounded listing took " + elapsedMs + "ms", elapsedMs < 1_000L);
    }

    @Test
    public void categoryStatsKeepByteAndCountGatesSeparate() throws Exception {
        Path first = Files.createTempDirectory("stats-first");
        Path mirror = Files.createTempDirectory("stats-mirror");
        Files.write(first.resolve("cam_a.mp4"), new byte[10]);
        Files.write(first.resolve("cam_a.json"), new byte[2]);
        Files.write(first.resolve("dvr_b.mp4"), new byte[3]);
        Files.write(first.resolve("proximity_c.mp4.tmp"), new byte[4]);
        Files.write(first.resolve("event_other.mp4"), new byte[100]);
        Files.createDirectory(first.resolve("cam_dir.mp4"));
        Files.write(mirror.resolve("cam_a.mp4"), new byte[50]);
        Files.write(mirror.resolve("cam_d.mp4"), new byte[5]);

        StorageManager manager = allocateWithoutConstructor();
        List<File> roots = Arrays.asList(first.toFile(), mirror.toFile());
        Method scan = StorageManager.class.getDeclaredMethod("scanCategoryStats",
                String.class, List.class, String.class);
        scan.setAccessible(true);
        Object stats = scan.invoke(manager, "recordings", roots, "cam");
        Field size = stats.getClass().getDeclaredField("sizeBytes");
        Field count = stats.getClass().getDeclaredField("count");
        size.setAccessible(true);
        count.setAccessible(true);
        assertEquals(24L, size.getLong(stats));
        assertEquals(2, count.getInt(stats));

        Method uncached = StorageManager.class.getDeclaredMethod("getDirectoriesTotalSize",
                String.class, List.class, String.class);
        uncached.setAccessible(true);
        assertEquals(24L, ((Long) uncached.invoke(manager, "recordings", roots, "cam")).longValue());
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
