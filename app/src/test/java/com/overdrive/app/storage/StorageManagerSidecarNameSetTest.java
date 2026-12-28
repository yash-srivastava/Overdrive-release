package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;

/** The size walk lists a directory once instead of stat-ing every absent sidecar name. */
public class StorageManagerSidecarNameSetTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final String[] EXTS = {".json", ".srt", ".jpg"};

    @Test
    public void namesSetMeasuresTheSameAsProbingEveryName() throws Exception {
        Path dir = temp.newFolder().toPath();
        write(dir, "cam_1.json", 10);
        write(dir, "cam_1.jpg", 5);
        write(dir, "cam_2.mp4", 100);
        write(dir, "cam_2.srt", 7);

        Set<String> names = StorageManager.listLowerCaseNames(dir.toFile());

        assertEquals(15L, StorageManager.sidecarBytes(dir.toFile(), "cam_1", EXTS, null));
        assertEquals(15L, StorageManager.sidecarBytes(dir.toFile(), "cam_1", EXTS, names));
        assertEquals(7L, StorageManager.sidecarBytes(dir.toFile(), "cam_2", EXTS, names));
    }

    @Test
    public void absentNamesAreNotStatted() throws Exception {
        Path dir = temp.newFolder().toPath();
        write(dir, "cam_1.json", 10);

        // A set without the name stands in for "absent": the file on disk must not be probed.
        assertEquals(0L, StorageManager.sidecarBytes(
                dir.toFile(), "cam_1", EXTS, Collections.<String>emptySet()));
    }

    @Test
    public void namesAreMatchedCaseInsensitively() throws Exception {
        Path dir = temp.newFolder().toPath();
        write(dir, "Cam_1.JSON", 10);

        // FAT lookups ignore case: the stem and extension cases must not decide membership.
        Set<String> names = StorageManager.listLowerCaseNames(dir.toFile());
        assertTrue(names.contains("cam_1.json"));
        assertEquals(10L, StorageManager.sidecarBytes(
                dir.toFile(), "Cam_1", new String[]{".JSON"}, names));
    }

    @Test
    public void unlistableDirectoryYieldsNullSoCallersProbeEveryName() throws Exception {
        File missing = new File(temp.newFolder(), "gone");

        assertNull(StorageManager.listLowerCaseNames(missing));
    }

    private static void write(Path dir, String name, int bytes) throws Exception {
        Files.write(dir.resolve(name), new String(new char[bytes]).replace('\0', 'x')
                .getBytes(StandardCharsets.UTF_8));
    }
}
