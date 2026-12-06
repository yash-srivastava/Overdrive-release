package com.overdrive.app.surveillance;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Every recorder logs the frame rate its encoder actually produced, once per 30 s window,
 * counted where coded frames are counted, so a log shows an encoder falling behind its rate.
 */
public class EncodedFpsLogContractTest {

    private static final String RECORDER =
            "app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java";

    @Test
    public void codedFramesFeedA30SecondFpsLog() throws Exception {
        String src = read(RECORDER);
        assertTrue(src.contains("codedFrameCount++;\n                    logEncodedFps(lastEncodedFrameElapsedMs);"));
        int start = src.indexOf("private void logEncodedFps(long nowMs)");
        assertTrue(start > 0);
        String body = src.substring(start, src.indexOf("\n    }\n", start));
        assertTrue(body.contains("if (elapsed < 30_000L) return;"));
        assertTrue(body.contains("\"Encoded %.1f fps over %d s (%dx%d, %s)\""));
        // A clock step back restarts the window instead of logging a negative rate.
        assertTrue(body.contains("nowMs < fpsWindowStartMs"));
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
