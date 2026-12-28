package com.overdrive.app.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The projection preview takes touches on every cluster transport, the Sealion 7's HDMI one included, and at any
 * time: the owner allows it while driving. Only the fixed full-panel window stays uneditable there.
 */
public class ProjectionPreviewTouchContractTest {

    private static final String FRAGMENT =
            "app/src/main/java/com/overdrive/app/ui/fragment/ProjectionFragment.kt";
    private static final String MIRROR_SERVICE =
            "app/src/main/java/com/overdrive/app/surveillance/ClusterViewMirrorService.java";
    private static final String RELAY =
            "app/src/main/java/com/overdrive/app/surveillance/ClusterInputRelay.java";
    private static final String[] DRIVING_GATES = {
            "DrivingSafetyGuard", "isParked", "Gear", "gear", "speedKmh", "isMoving",
    };

    @Test
    public void previewTouchIsNotRefusedOnTheSealion7() throws IOException {
        String fragment = read(FRAGMENT);
        for (String start : new String[] {
                "private fun applyBoundsMode() {", "b.onTouchFrame = stream@{",
                "private fun postTap(", "private fun postSwipe(" }) {
            assertFalse(start, block(fragment, start).contains("aaosHostedMap"));
        }
        assertTrue(block(fragment, "private fun applyBoundsMode() {")
                .contains("mirrorMode == MODE_ACTIVE -> ProjectionBoundsView.Mode.CONTROL"));
    }

    @Test
    public void theFixedSealion7WindowStaysUneditable() throws IOException {
        String fragment = read(FRAGMENT);
        assertTrue(block(fragment, "private fun toggleAdjust() {")
                .contains("if (aaosHostedMap || layoutActive || layoutBusy) return"));
        assertTrue(block(fragment, "b.onWindowChanged = window@{")
                .contains("if (aaosHostedMap || layoutActive || layoutBusy) return@window"));
    }

    @Test
    public void previewTouchHasNoDrivingGate() throws IOException {
        String fragment = read(FRAGMENT);
        String relay = read(RELAY);
        String service = read(MIRROR_SERVICE);
        String[] paths = {
                block(fragment, "b.onTouchFrame = stream@{"),
                block(fragment, "b.onTap = {"),
                block(fragment, "b.onSwipe = {"),
                block(fragment, "private fun postTap("),
                block(fragment, "private fun postSwipe("),
                block(relay, "public static final class TouchStream {"),
                block(service, "case TXN_INPUT_CANCEL: {"),
        };
        for (String path : paths) {
            for (String gate : DRIVING_GATES) assertFalse(gate, path.contains(gate));
        }
    }

    /** From {@code start} through the brace that closes the first one it opens. */
    private static String block(String source, String start) {
        int at = source.indexOf(start);
        assertTrue("missing " + start, at >= 0);
        int open = source.indexOf('{', at);
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(at, i + 1);
        }
        throw new AssertionError("unclosed " + start);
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
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
