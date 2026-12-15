package com.overdrive.app.storage;

import com.overdrive.app.safekeep.Retention;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

public class StorageManagerRecordingReapOrderTest {
    @Test
    public void routineClipsPrecedeProximityAndEachTierIsStable() {
        Clip proximityFirst = clip("sd/proximity_1.mp4", 1L);
        Clip proximityTie = clip("internal/proximity_2.mp4", 1L);
        Clip normalFirst = clip("sd/replay_1.mp4", 10L);
        Clip normalTie = clip("internal/dvr_1.mp4", 10L);
        Clip missingStamp = clip("sd/cam_1.mp4", 0L);
        Clip normalNewest = clip("internal/cam_2.mp4", 100L);
        List<File> files = Arrays.asList(proximityFirst, normalFirst, proximityTie,
                normalTie, normalNewest, missingStamp);

        StorageManager.sortRecordingsForReap(files);

        assertOrder(files, missingStamp, normalFirst, normalTie, normalNewest,
                proximityFirst, proximityTie);
        for (File file : files) {
            Clip clip = (Clip) file;
            assertEquals(1, clip.timestampReads);
            assertEquals(1, clip.basenameReads);
        }
    }

    @Test
    public void exactFileOrderMatchesStableReferenceAcrossTiedAndShuffledInputs() {
        Random random = new Random(224629L);
        for (int size = 0; size < 96; size++) {
            List<File> actual = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                String prefix = i % 3 == 0 ? "proximity_" : "cam_";
                actual.add(clip("vol" + (i % 3) + "/" + prefix + i + ".mp4", random.nextInt(8)));
            }
            Collections.shuffle(actual, random);
            List<File> expected = new ArrayList<>(actual);
            expected.sort(Comparator.comparingInt((File f) -> f.getName().startsWith("proximity_") ? 1 : 0)
                    .thenComparingLong(File::lastModified));

            StorageManager.sortRecordingsForReap(actual);

            assertOrder(actual, expected.toArray(new File[0]));
        }
    }

    @Test
    public void equalTimestampOrderDeterminesWhichPinFitsTheRetentionBudget() throws Exception {
        Clip proximityFirst = clip("sd/proximity_1.mp4", 1L);
        Clip newestLoop = clip("internal/cam_9.mp4", 100L);
        Clip proximityTie = clip("internal/proximity_2.mp4", 1L);
        List<File> files = Arrays.asList(proximityFirst, newestLoop, proximityTie);
        StorageManager.sortRecordingsForReap(files);

        Retention retention = new Retention();
        Method pin = Retention.class.getDeclaredMethod("pin", String.class, long.class, long.class);
        pin.setAccessible(true);
        long now = System.currentTimeMillis();
        for (File file : files) pin.invoke(retention, file.getAbsolutePath(), file.length(), now);
        Method retainedAmong = Retention.class.getDeclaredMethod("retainedAmong", List.class, long.class);
        retainedAmong.setAccessible(true);

        // The 20-byte budget fits exactly one pin. Retention visits the ordered list in reverse.
        assertEquals(Collections.singleton(proximityTie.getAbsolutePath()),
                retainedAmong.invoke(retention, files, 100L));
        // At double that budget, only the loop clip has no protection.
        assertEquals(new HashSet<>(Arrays.asList(proximityTie.getAbsolutePath(), proximityFirst.getAbsolutePath())),
                retainedAmong.invoke(retention, files, 200L));
    }

    private static void assertOrder(List<File> actual, File... expected) {
        assertEquals(expected.length, actual.size());
        for (int i = 0; i < expected.length; i++) assertSame(expected[i], actual.get(i));
    }

    private static Clip clip(String path, long modified) {
        return new Clip("/retention-fixture/" + path, modified);
    }

    private static final class Clip extends File {
        final long modified;
        int timestampReads;
        int basenameReads;

        Clip(String path, long modified) {
            super(path);
            this.modified = modified;
        }

        @Override public long lastModified() {
            timestampReads++;
            return modified;
        }

        @Override public String getName() {
            basenameReads++;
            return super.getName();
        }

        @Override public long length() {
            return 20L;
        }
    }
}
