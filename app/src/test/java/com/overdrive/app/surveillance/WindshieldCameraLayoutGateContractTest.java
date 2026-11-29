package com.overdrive.app.surveillance;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * The dedicated windshield camera is composed only by the Dashcam layout. In the 2x2 grid it
 * used to be opened, imported on every frame and dropped, so it is now opened only when the
 * active profile's layout is Dashcam.
 */
public class WindshieldCameraLayoutGateContractTest {

    private static final String PIPELINE =
            "app/src/main/java/com/overdrive/app/surveillance/GpuSurveillancePipeline.java";
    private static final String RECORDER =
            "app/src/main/java/com/overdrive/app/surveillance/GpuMosaicRecorder.java";

    @Test
    public void windshieldCameraFollowsTheDashcamLayout() throws IOException {
        String pipeline = read(PIPELINE);
        int start = pipeline.indexOf("private void applyActiveLayoutProfile() {");
        assertTrue(start >= 0);
        String body = pipeline.substring(start, pipeline.indexOf("\n    }", start));
        assertTrue(body.contains("applyWindshieldToCamera(useWindshield && layout == 1);"));
    }

    @Test
    public void onlyTheDashcamLayoutComposesTheWindshieldFrame() throws IOException {
        // If another layout starts using the windshield frame, the gate above must follow.
        String recorder = read(RECORDER);
        assertTrue(recorder.contains(
                "CpuFrameSource windshield = layout == 1 && windshieldReady ? windshieldFrame : null;"));
    }

    @Test
    public void everyLayoutChangeReappliesTheGate() throws IOException {
        String pipeline = read(PIPELINE);
        for (String setter : new String[] {
                "public void setRecordingLayout(int layout) {",
                "public void setSurveillanceRecordingLayout(int layout) {",
                "public void setDashcamUseWindshield(boolean useWindshield) {",
                "public void setSurveillanceUseWindshield(boolean useWindshield) {"}) {
            int i = pipeline.indexOf(setter);
            assertTrue("missing " + setter, i >= 0);
            assertTrue(pipeline.substring(i, i + 300).contains("applyActiveLayoutProfile();"));
        }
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
