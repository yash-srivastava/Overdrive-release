package com.overdrive.app.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.Rule;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/** File-level contracts for queued SD fallback rehome. */
public class SurveillanceSdRehomeTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    // hasPublishedSurveillanceMarker consults the process-wide StorageManager; an instance left
    // by an earlier test points at another internal dir and hides these temp-folder markers.
    private Object savedInstance;

    @org.junit.Before
    public void isolateStorageManager() throws Exception {
        java.lang.reflect.Field field = StorageManager.class.getDeclaredField("instance");
        field.setAccessible(true);
        savedInstance = field.get(null);
        field.set(null, null);
    }

    @org.junit.After
    public void restoreStorageManager() throws Exception {
        java.lang.reflect.Field field = StorageManager.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, savedInstance);
    }

    @Test
    public void eventSidecarsIncludeOnlyTheSelectedSegmentsThumbnails() throws Exception {
        File internal = temporary.newFolder("internal");
        File event = new File(internal, "event_20261119_081000.mp4");
        write(event, "video");
        write(new File(internal, "event_20261119_081000.json"), "{}");
        write(new File(internal, "event_20261119_081000.jpg"), "jpg");
        write(new File(internal, "event_20261119_081000.srt"), "subtitles");
        write(new File(internal, "thumb_event_20261119_081000_a2_100.jpg"), "actor");
        write(new File(internal, "thumb_event_20261119_081000_2_a3_100.jpg"), "other segment");
        write(new File(internal, "event_20261119_081000_2.json"), "{}");
        List<String> names = StorageManager.surveillanceEventSidecars(event).stream()
                .map(File::getName).sorted().collect(Collectors.toList());
        assertEquals(4, names.size());
        assertTrue(names.contains("event_20261119_081000.json"));
        assertTrue(names.contains("event_20261119_081000.jpg"));
        assertTrue(names.contains("event_20261119_081000.srt"));
        assertTrue(names.contains("thumb_event_20261119_081000_a2_100.jpg"));
        assertFalse(names.contains("thumb_event_20261119_081000_2_a3_100.jpg"));
    }

    @Test
    public void proximityRehomeIncludesEveryClipSidecarAndHeroThumbnail() throws Exception {
        File internal = temporary.newFolder("proximity-internal");
        File clip = new File(internal, "proximity_20261227_090000.mp4");
        write(clip, "video");
        write(new File(internal, "proximity_20261227_090000.json"), "{}");
        write(new File(internal, "proximity_20261227_090000.srt"), "captions");
        write(new File(internal, "proximity_20261227_090000.jpg"), "hero");

        List<String> names = StorageManager.clipSidecars(clip, "proximity").stream()
                .map(File::getName).sorted().collect(Collectors.toList());
        assertEquals(3, names.size());
        assertTrue(names.contains("proximity_20261227_090000.json"));
        assertTrue(names.contains("proximity_20261227_090000.srt"));
        assertTrue(names.contains("proximity_20261227_090000.jpg"));
    }

    @Test
    public void stagingUsesSweptPrefixAndKeepsRecentMtimeUntilPublish() throws Exception {
        File internal = temporary.newFolder("staging-internal");
        File sd = temporary.newFolder("staging-sd");
        File source = new File(internal, "event_staging.mp4");
        write(source, "video");
        assertTrue(source.setLastModified(1_640_995_200_000L));
        File staged = StorageManager.stageSurveillanceMigrationFile(source, sd);
        try {
            assertTrue(staged.getName().startsWith(".surv-rehome-"));
            assertFalse(new File(sd, source.getName()).exists());
            assertArrayEquals(Files.readAllBytes(source.toPath()),
                    Files.readAllBytes(staged.toPath()));
            assertTrue("Staging must not inherit an old mtime that the orphan sweep could delete",
                    staged.lastModified() > source.lastModified() + 10L * 60_000L);
        } finally {
            assertTrue(staged.delete());
        }
    }

    @Test
    public void restartFingerprintRequiresBothMatchingSizeAndMtime() throws Exception {
        File internal = temporary.newFolder("internal");
        File sd = temporary.newFolder("sd");
        File source = new File(internal, "event_20261119_081000.mp4");
        File destination = new File(sd, source.getName());
        write(source, "original");
        write(destination, "short");
        assertFalse(StorageManager.matchesPublishedSurveillanceCopy(source, destination));
        write(destination, "altered!");
        assertTrue(source.setLastModified(1_640_995_200_000L));
        assertTrue(destination.setLastModified(1_640_995_202_000L));
        assertTrue("FAT32 rounds down by up to two seconds",
                StorageManager.matchesPublishedSurveillanceCopy(source, destination));
        assertTrue(destination.setLastModified(1_640_995_202_001L));
        assertFalse(StorageManager.matchesPublishedSurveillanceCopy(source, destination));
        assertTrue(destination.setLastModified(source.lastModified() + 10L));
        assertTrue("exFAT can round to 10 milliseconds",
                StorageManager.matchesPublishedSurveillanceCopy(source, destination));
    }

    @Test
    public void unmarkedSameNamedTwinIsNotPublished() throws Exception {
        File internal = temporary.newFolder("unmarked-internal");
        File sd = temporary.newFolder("unmarked-sd");
        File source = new File(internal, "event_20261119_081000.mp4");
        File twin = new File(sd, source.getName());
        write(source, "original");
        write(twin, "original");
        assertTrue(twin.setLastModified(source.lastModified()));
        assertTrue(StorageManager.matchesPublishedSurveillanceCopy(source, twin));
        assertFalse("No marker means the internal clip remains visible",
                StorageManager.hasPublishedSurveillanceMarker(source));
    }

    @Test
    public void markerMustBePublishedAndMatchTheOriginalFingerprint() throws Exception {
        File dir = temporary.newFolder("marked-internal");
        File source = new File(dir, "event_20261119_081000.mp4");
        File marker = new File(dir, ".surv-retained-" + source.getName() + ".marker");
        write(source, "video");
        String fingerprint = source.length() + " " + source.lastModified() + "\n";
        write(marker, "pending " + fingerprint);
        assertFalse(StorageManager.hasPublishedSurveillanceMarker(source));
        write(marker, "published " + fingerprint);
        assertTrue(StorageManager.hasPublishedSurveillanceMarker(source));
        write(source, "a newly recorded clip");
        assertFalse("A reused pathname must never be hidden by a stale marker",
                StorageManager.hasPublishedSurveillanceMarker(source));
        assertTrue(marker.delete());
    }

    @Test
    public void fallbackClipNamesCoverRecordingReplayProximityAndSentry() {
        assertEquals("recordings", StorageManager.rehomeCategoryForClipName("cam_20261227_090000.mp4"));
        assertEquals("recordings", StorageManager.rehomeCategoryForClipName("dvr_20261227_090000.mp4"));
        assertEquals("recordings", StorageManager.rehomeCategoryForClipName("dvr_p_20261227_090000.mp4"));
        assertEquals("recordings", StorageManager.rehomeCategoryForClipName("replay_20261227_090000.mp4"));
        assertEquals("proximity", StorageManager.rehomeCategoryForClipName("proximity_20261227_090000.mp4"));
        assertEquals("surveillance", StorageManager.rehomeCategoryForClipName("event_20261227_090000.mp4"));
        assertNull(StorageManager.rehomeCategoryForClipName("archive_20261227_090000.mp4"));
        assertFalse(StorageManager.isMigratableClipName("recordings", "event_20261227_090000.mp4"));
    }

    @Test
    public void existingClipDiscoveryRequiresASettledMatchingCategory() {
        long now = 1_800_000_000_000L;
        long settled = now - 2L * 60_000L;

        assertTrue(StorageManager.isSettledInternalSdFallbackClip(
                "recordings", "cam_20261227_090000.mp4", settled, now));
        assertTrue(StorageManager.isSettledInternalSdFallbackClip(
                "surveillance", "event_20261227_090000.mp4", settled, now));
        assertTrue(StorageManager.isSettledInternalSdFallbackClip(
                "proximity", "proximity_20261227_090000.mp4", settled, now));
        assertFalse(StorageManager.isSettledInternalSdFallbackClip(
                "recordings", "event_20261227_090000.mp4", settled, now));
        assertFalse(StorageManager.isSettledInternalSdFallbackClip(
                "recordings", "cam_20261227_090000.mp4", now - 1L, now));
        assertFalse(StorageManager.isSettledInternalSdFallbackClip(
                "trips", "trip_20261227_090000.mp4", settled, now));
        assertFalse(StorageManager.isSettledInternalSdFallbackClip(
                "recordings", "cam_20261227_090000.mp4", 0L, now));
    }

    @Test
    public void olderClipsMoveOnlyToACardWithPlentyOfRoom() {
        long gb = 1L << 30;
        assertTrue(StorageManager.hasRoomForOlderClips(20 * gb, 119 * gb));
        // Clean-up on a card this size starts below about 2 GB and goes on to about 4 GB.
        assertFalse(StorageManager.hasRoomForOlderClips(4 * gb, 119 * gb));
        assertFalse(StorageManager.hasRoomForOlderClips(gb, 8 * gb));
        assertFalse(StorageManager.hasRoomForOlderClips(0L, 0L));
    }

    @Test
    public void sentryKeepsItsFastRetryWhileOtherClipTypesWaitForWriters() {
        assertFalse(StorageManager.shouldWaitForClipWriter("surveillance"));
        assertTrue(StorageManager.shouldWaitForClipWriter("recordings"));
        assertTrue(StorageManager.shouldWaitForClipWriter("proximity"));
    }

    @Test
    public void nonSentryFallbackMarkersSurviveForThreeDays() {
        assertEquals(2L * 60 * 60_000L, StorageManager.rehomeMaxWaitMs("surveillance"));
        assertEquals(3L * 24 * 60 * 60_000L, StorageManager.rehomeMaxWaitMs("recordings"));
        assertEquals(3L * 24 * 60 * 60_000L, StorageManager.rehomeMaxWaitMs("proximity"));
    }

    @Test
    public void retainedRecoveryPreservesMarkersWhenCardOrStorageSettingIsUnavailable() {
        assertFalse(StorageManager.canRecoverRetainedCategory(null));
        assertTrue(StorageManager.canRecoverRetainedCategory(new File("sd")));

        assertFalse(StorageManager.shouldDiscardPendingRehomeMarker(
                true, false, StorageManager.StorageType.INTERNAL));
        assertFalse(StorageManager.shouldDiscardPendingRehomeMarker(
                false, true, StorageManager.StorageType.INTERNAL));
        assertTrue(StorageManager.shouldDiscardPendingRehomeMarker(
                false, false, StorageManager.StorageType.INTERNAL));
        assertFalse(StorageManager.shouldDiscardPendingRehomeMarker(
                false, false, StorageManager.StorageType.SD_CARD));
    }

    @Test
    public void aCutOffCopyIsSweptFromEveryClipFolder() {
        for (String category : new String[]{"recordings", "surveillance", "proximity"}) {
            assertTrue(category, StorageManager.isSweptPartial(category, ".surv-rehome-123.tmp", new String[0]));
            assertFalse(category, StorageManager.isSweptPartial(
                    category, ".surv-retained-cam_20261227_090000.mp4.marker", new String[0]));
        }
    }

    @Test
    public void publishedMarkersAlsoRecognizeTheNewClipTypes() throws Exception {
        File dir = temporary.newFolder("marked-recording");
        File source = new File(dir, "cam_20261227_090000.mp4");
        File marker = new File(dir, ".surv-retained-" + source.getName() + ".marker");
        write(source, "video");
        String fingerprint = source.length() + " " + source.lastModified() + "\n";
        write(marker, "pending " + fingerprint);
        assertFalse(StorageManager.hasPublishedSurveillanceMarker(source));
        write(marker, "published " + fingerprint);
        assertTrue(StorageManager.hasPublishedSurveillanceMarker(source));
        write(source, "a new recording reusing the path");
        assertFalse(StorageManager.hasPublishedSurveillanceMarker(source));
    }

    @Test
    public void stagingStopsWhenARecorderStarts() throws Exception {
        File internal = temporary.newFolder("active-internal");
        File sd = temporary.newFolder("active-sd");
        File source = new File(internal, "cam_20261227_090000.mp4");
        Files.write(source.toPath(), new byte[2 * 1024 * 1024]);
        AtomicInteger checks = new AtomicInteger();
        boolean cancelled = false;
        try {
            StorageManager.stageSurveillanceMigrationFile(
                    source, sd, () -> checks.incrementAndGet() < 2);
        } catch (java.io.InterruptedIOException expected) {
            cancelled = true;
        }
        assertTrue(cancelled);
        assertTrue(checks.get() >= 2);
        assertTrue(source.isFile());
        assertEquals(0, sd.listFiles().length);
    }

    private static void write(File path, String value) throws Exception {
        Files.write(path.toPath(), value.getBytes(StandardCharsets.UTF_8));
    }
}
