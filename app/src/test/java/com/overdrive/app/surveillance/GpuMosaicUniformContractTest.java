package com.overdrive.app.surveillance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** Protect the recording hot path and replay of its program state on EGL recovery. */
public class GpuMosaicUniformContractTest {
    private static final String RECORDER =
            "app/src/main/java/com/overdrive/app/surveillance/GpuMosaicRecorder.java";

    @Test
    public void samplerUnitsAreAssignedAtInitNotOnEveryDraw() throws IOException {
        String source = readRecorder();
        String init = section(source, "public void init(EGLCore", "public void drawFrame(");
        String draw = section(source, "public void drawFrame(", "public boolean startRecording(");
        assertTrue(init.contains("GLES20.glUseProgram(programId);"));
        assertTrue(init.contains("GLES20.glUniform1i(uCameraTexLocation, 0);"));
        assertTrue(init.contains("GLES20.glUniform1i(uWindshieldTexLocation, 2);"));
        assertTrue(init.contains("GLES20.glUniform1i(uOverlayTexLocation, 1);"));
        assertFalse(draw.contains("GLES20.glUniform1i("));
        // Bindings are context state, not program state; other passes may change them.
        assertTrue(draw.contains("GLES20.glActiveTexture(GLES20.GL_TEXTURE0);"));
        assertTrue(draw.contains("GLES20.glActiveTexture(GLES20.GL_TEXTURE2);"));
        assertTrue(draw.contains("else if (overlayTextureReady)"));
    }

    @Test
    public void changingFrameStateIsUploadedAndReplayedAfterInit() throws IOException {
        String source = readRecorder();
        String init = section(source, "public void init(EGLCore", "public void drawFrame(");
        String draw = section(source, "public void drawFrame(", "public boolean startRecording(");
        assertTrue(init.contains("lastTextureReadyMask = -1;"));
        assertTrue(init.contains("texMatrixUploaded = false;"));
        assertTrue(init.contains("uniformsDirty.set(true);"));
        assertTrue(draw.contains("textureReadyMask != lastTextureReadyMask"));
        assertTrue(draw.contains("lastTextureReadyMask = textureReadyMask;"));
        assertTrue(draw.contains("!texMatrixUploaded"));
        assertTrue(draw.contains("!java.util.Arrays.equals(currentTexMatrix, uploadedTexMatrix)"));
        assertTrue(draw.contains("glUniformMatrix4fv(uTexMatrixLocation, 1, false, uploadedTexMatrix, 0)"));
    }

    @Test
    public void bothLegacyDewarpBranchesUsePrecomputedZoom() throws IOException {
        String source = readRecorder();
        String draw = section(source, "public void drawFrame(", "public boolean startRecording(");
        String shader = source.substring(source.indexOf("private static String buildFragmentShader("));
        assertTrue(draw.contains("float zoom = 1.0f + k1 * aspect2 + k2 * aspect4;"));
        assertTrue(draw.contains("glUniform4f(uRectifyLocation, k1, k2, aspect, zoom)"));
        assertTrue(shader.contains("uniform vec4 uRectify;"));
        String zoom = "(nxyAspect * invDenom) * uRectify.w;";
        assertTrue(shader.indexOf(zoom) >= 0);
        assertTrue(shader.lastIndexOf(zoom) > shader.indexOf(zoom));
        assertFalse(shader.contains("float aspect2 ="));
        assertTrue(shader.contains("if (uRectify.x == 0.0 && uRectify.y == 0.0) return t;"));
        assertTrue(shader.contains("if (uRectify.x == 0.0 && uRectify.y == 0.0) {"));
    }

    private static String section(String source, String start, String end) {
        int from = source.indexOf(start);
        assertTrue(from >= 0);
        int to = source.indexOf(end, from + start.length());
        assertTrue(to > from);
        return source.substring(from, to);
    }

    private static String readRecorder() throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            Path candidate = current.resolve(RECORDER);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new IOException("Could not locate " + RECORDER);
    }
}
