package com.overdrive.app.surveillance;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * ImageWriter input is used only with the encoder it was measured on; any other encoder gets
 * buffer input, checked like today's (flexible YUV), before configure(). The test hook fails
 * a write through the real exception path, so the fallback it starts is the production one.
 */
public class CpuWriterInputGateContractTest {

    private static final String RECORDER =
            "app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java";

    @Test
    public void otherEncodersGetBufferInputBeforeConfigure() throws Exception {
        String src = read(RECORDER);
        assertTrue(src.contains("WRITER_ENCODER = \"OMX.qcom.video.encoder.hevc\";"));
        int named = src.indexOf("activeEncoderName = negotiatedName;");
        int gate = src.indexOf("if (writer && !WRITER_ENCODER.equals(activeEncoderName)) {");
        int flexible = src.indexOf("if (cpuFrames && !writer && !acceptsFlexibleYuv(");
        int configure = src.indexOf("encoder.configure(finalFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);");
        assertTrue(named > 0 && named < gate && gate < flexible && flexible < configure);
        String body = src.substring(gate, flexible);
        assertTrue(body.contains("writer = false;"));
        assertTrue(body.contains("COLOR_FormatYUV420Flexible"));
    }

    @Test
    public void testHookThrowsInsideTheWriteSoTheRealFallbackRuns() throws Exception {
        String src = read(RECORDER);
        assertTrue(src.contains("WRITER_FAIL_PROPERTY = \"debug.overdrive.writer_fail\";"));
        int start = src.indexOf("private int queueWriterFrame(");
        String queue = src.substring(start, src.indexOf("public boolean failWriterInput(", start));
        int hook = queue.indexOf("if (writerFaultRequested()) throw new IllegalStateException(");
        assertTrue(hook > queue.indexOf("image = iw.dequeueInputImage();"));
        assertTrue(queue.indexOf("failWriterInput(\"ImageWriter: \" + e);") > hook);
        // Read at most every 5 s, not on every frame.
        assertTrue(src.contains("now - writerFaultCheckNs < 5_000_000_000L"));
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
