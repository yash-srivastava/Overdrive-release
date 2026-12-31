package com.overdrive.app.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** File-level contracts for finalized trip telemetry rehome. */
public class TripStorageRehomeTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void onlySettledFinalizedTelemetryNamesAreEligible() {
        long now = 1_800_000_000_000L;
        assertTrue(StorageManager.isSettledTripTelemetryFile(
                "42.jsonl.gz", now - 3L * 60_000L, now));
        assertFalse(StorageManager.isSettledTripTelemetryFile(
                "42.jsonl.gz.tmp", now - 3L * 60_000L, now));
        assertFalse(StorageManager.isSettledTripTelemetryFile(
                "42.jsonl.gz", now - 1L, now));
        assertFalse(StorageManager.isSettledTripTelemetryFile(
                "42.jsonl.gz", 0L, now));
    }

    @Test
    public void stagedTripCopyIsVerifiedAndLeavesTheInternalSource() throws Exception {
        File sourceDir = temporary.newFolder("internal-trips");
        File destinationDir = temporary.newFolder("sd-trips");
        File source = new File(sourceDir, "42.jsonl.gz");
        byte[] bytes = "compressed-trip-payload".getBytes(StandardCharsets.UTF_8);
        Files.write(source.toPath(), bytes);

        File staged = StorageManager.stageTripTelemetryFile(source, destinationDir);

        assertTrue(source.isFile());
        assertTrue(staged.getName().endsWith(".jsonl.gz.tmp"));
        assertArrayEquals(bytes, Files.readAllBytes(staged.toPath()));
        assertTrue(StorageManager.sameTripTelemetryBytes(source, staged));
    }

    @Test
    public void tripByteComparisonRejectsSameLengthDifferentPayloads() throws Exception {
        File first = new File(temporary.newFolder("first-trip"), "42.jsonl.gz");
        File second = new File(temporary.newFolder("second-trip"), "42.jsonl.gz");
        Files.write(first.toPath(), new byte[]{1, 2, 3, 4});
        Files.write(second.toPath(), new byte[]{1, 2, 9, 4});

        assertFalse(StorageManager.sameTripTelemetryBytes(first, second));
        Files.write(second.toPath(), new byte[]{1, 2, 3, 4});
        assertTrue(StorageManager.sameTripTelemetryBytes(first, second));
    }

    @Test
    public void publishedTripCopyCanKeepItsOriginalModificationTime() throws Exception {
        File destination = new File(temporary.newFolder("published-trip"), "42.jsonl.gz");
        Files.write(destination.toPath(), new byte[]{1, 2, 3});
        long originalMtime = 1_700_000_000_000L;

        StorageManager.preserveTripTelemetryMtime(destination, originalMtime);

        assertEquals(originalMtime, destination.lastModified());
    }

    @Test
    public void tripFilesAreSortedOldestFirst() throws Exception {
        File older = new File(temporary.newFolder("older-trip"), "41.jsonl.gz");
        File newer = new File(temporary.newFolder("newer-trip"), "42.jsonl.gz");
        Files.write(older.toPath(), new byte[]{1});
        Files.write(newer.toPath(), new byte[]{2});
        Files.setLastModifiedTime(older.toPath(), java.nio.file.attribute.FileTime.fromMillis(1000L));
        Files.setLastModifiedTime(newer.toPath(), java.nio.file.attribute.FileTime.fromMillis(2000L));
        File[] files = {newer, older};

        StorageManager.sortTripTelemetryOldestFirst(files);

        assertEquals(older, files[0]);
        assertEquals(newer, files[1]);
    }
}
