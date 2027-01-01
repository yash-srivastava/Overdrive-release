package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Fallback ordering for a panoramic slot that opens but never streams
 * (issue #170 — BYD Seal on 2602 firmware, profile camera ID 1 probes 0x0).
 */
public class PanoCameraFallbackOrderTest {

    @Test
    public void halTagMappingIsPreferredOverRawStrip() {
        assertEquals(Arrays.asList(2, 0), PanoCameraFallbackOrder.candidates(2));
    }

    @Test
    public void rawStripIsTheOnlyCandidateWhenHalMappingIsUnavailable() {
        // BmmCameraInfo is absent on DiLink 3.0, so discoverPanoCameraId
        // returns -1. Camera 0 must still be reachable — this is the exact
        // path that fixes the reported Seal.
        assertEquals(Collections.singletonList(0), PanoCameraFallbackOrder.candidates(-1));
    }

    @Test
    public void halMappingOfZeroIsNotDuplicated() {
        // The reported board maps pano_h -> 0, which is also the raw-strip
        // fallback. One attempt, not two.
        assertEquals(Collections.singletonList(0), PanoCameraFallbackOrder.candidates(0));
    }

    @Test
    public void outOfRangeHalMappingIsIgnored() {
        assertEquals(Collections.singletonList(0), PanoCameraFallbackOrder.candidates(6));
        assertEquals(Collections.singletonList(0), PanoCameraFallbackOrder.candidates(Integer.MIN_VALUE));
    }

    @Test
    public void sealOn2602FallsBackFromDeadIdOneToZero() {
        // The issue-#170 scenario end to end: profile picked 1, it opened but
        // never delivered a frame, BmmCameraInfo is unavailable.
        Set<Integer> tried = new HashSet<>(Collections.singletonList(1));
        assertEquals(0, PanoCameraFallbackOrder.next(-1, tried));
    }

    @Test
    public void exhaustedCandidatesReportNoCandidate() {
        Set<Integer> tried = new HashSet<>(Arrays.asList(0, 1, 2));
        assertEquals(PanoCameraFallbackOrder.NO_CANDIDATE,
                PanoCameraFallbackOrder.next(2, tried));
        assertEquals(PanoCameraFallbackOrder.NO_CANDIDATE,
                PanoCameraFallbackOrder.next(-1, tried));
    }

    @Test
    public void nullTriedSetYieldsFirstCandidate() {
        assertEquals(3, PanoCameraFallbackOrder.next(3, null));
        assertEquals(0, PanoCameraFallbackOrder.next(-1, null));
    }

    @Test
    public void walkVisitsEachCandidateExactlyOnce() {
        Set<Integer> tried = new HashSet<>(Collections.singletonList(1));
        List<Integer> expected = Arrays.asList(4, 0);
        for (int expectedId : expected) {
            int next = PanoCameraFallbackOrder.next(4, tried);
            assertEquals(expectedId, next);
            tried.add(next);
        }
        assertEquals(PanoCameraFallbackOrder.NO_CANDIDATE,
                PanoCameraFallbackOrder.next(4, tried));
    }

    @Test
    public void aSingleViewIsNotTheStripTheProfileExpects() {
        // Issue #2857: camera id 0 on a China-market Seal delivered 1920x1080
        // and was saved as the validated panoramic slot.
        assertTrue(PanoCameraFallbackOrder.notAStrip(5120, 1920, 1080));
        assertTrue(PanoCameraFallbackOrder.notAStrip(5120, 1280, 720));
        // Two-tile halves (ids 2 and 4 on the same car) are not the strip either.
        assertTrue(PanoCameraFallbackOrder.notAStrip(5120, 2560, 960));
    }

    @Test
    public void aRealStripOrAnUnknownSizeIsNeverRejected() {
        assertFalse(PanoCameraFallbackOrder.notAStrip(5120, 5120, 960));
        assertFalse(PanoCameraFallbackOrder.notAStrip(5120, 5120, 720));
        assertFalse(PanoCameraFallbackOrder.notAStrip(5120, -1, -1));
        assertFalse(PanoCameraFallbackOrder.notAStrip(5120, 0, 0));
        // A profile that does not expect a strip keeps its behaviour.
        assertFalse(PanoCameraFallbackOrder.notAStrip(1920, 1920, 1080));
    }

    @Test
    public void frameFifteenChecksTheStripBeforeSelectingAnAutoProbeCandidate() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        int start = source.indexOf("if (frameCounter == 15 &&");
        int guard = source.indexOf("PanoCameraFallbackOrder.notAStrip(", start);
        int accept = source.indexOf("if (hasData && isPanoramic)", start);
        int fallback = source.indexOf("lastDataCameraId = currentId", start);
        int callback = source.indexOf("probeCallback.onCameraFound(", start);
        assertTrue(start > 0 && guard > start && guard < accept);
        assertTrue("the strip check must protect both the fallback and the validated save",
                accept < fallback && fallback < callback);
    }

    @Test
    public void frameFiftyChecksTheStripBeforeItSavesTheCameraAsValidated() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java");
        int start = source.indexOf("if (frameCounter == 50 && !autoProbeCameras");
        int guard = source.indexOf("PanoCameraFallbackOrder.notAStrip(", start);
        int persist = source.indexOf("CameraConfigResolver.persistPanoramicProbe(", start);
        assertTrue(start > 0 && guard > start);
        assertTrue("the strip check must come before the validated save", guard < persist);
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
