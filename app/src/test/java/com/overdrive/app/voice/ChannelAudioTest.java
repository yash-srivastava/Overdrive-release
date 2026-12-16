package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * DiLink 5 routes by AudioAttributes usage, so the configured channel maps to a usage there and
 * the OEM stream ints stay for every other head unit; the audio paths use one shared mapping.
 */
public class ChannelAudioTest {

    private static final String ENGINE =
            "src/main/java/com/overdrive/app/voice/VoiceEngine.java";
    private static final String PROMPTS =
            "src/main/java/com/overdrive/app/voice/VoicePrompts.java";
    private static final String BRIEFING =
            "src/main/java/com/overdrive/app/voice/BriefingSpeech.java";

    @Test
    public void usageRoutingMapsVoiceAndNavigation() {
        // AudioAttributes.USAGE_ASSISTANT and USAGE_ASSISTANCE_NAVIGATION_GUIDANCE.
        assertEquals(16, ChannelAudio.usageFor("voice", true));
        assertEquals(16, ChannelAudio.usageFor(" Voice ", true));
        assertEquals(12, ChannelAudio.usageFor("navigation", true));
        assertEquals(-1, ChannelAudio.usageFor("media", true));
        assertEquals(-1, ChannelAudio.usageFor("notification", true));
        assertEquals(-1, ChannelAudio.usageFor("", true));
        assertEquals(-1, ChannelAudio.usageFor(null, true));
    }

    @Test
    public void otherHeadUnitsKeepTheirLegacyStream() {
        for (String channel : new String[] {"voice", " Voice ", "navigation", "media",
                "notification", "", null}) {
            assertEquals(String.valueOf(channel), -1, ChannelAudio.usageFor(channel, false));
        }
    }

    @Test
    public void unduckAbandonsTheRequestItHeldAndForgetsIt() throws Exception {
        String body = block(readProjectFile(ENGINE), "    private void unduck() {");
        int clear = body.indexOf("duckRequest = null;");
        int abandon = body.indexOf("abandonAudioFocusRequest(");
        assertTrue(clear >= 0);
        assertTrue(abandon > clear);
        // The stream-typed request is still abandoned when the duck used it.
        assertTrue(body.contains("abandonAudioFocus(focusListener)"));
    }

    @Test
    public void promptsAndBriefingRouteThroughOnePlace() throws Exception {
        assertTrue(readProjectFile(PROMPTS).contains("ChannelAudio.route(mp, channel)"));
        assertTrue(readProjectFile(BRIEFING).contains("ChannelAudio.route(mp, channel)"));
    }

    /** Returns the text between a method's opening line and its closing brace at the same indent. */
    private static String block(String src, String openingLine) {
        int start = src.indexOf(openingLine);
        assertTrue("missing " + openingLine.trim(), start >= 0);
        int bodyStart = start + openingLine.length();
        int end = src.indexOf("\n    }\n", bodyStart);
        assertTrue(end > bodyStart);
        return src.substring(bodyStart, end);
    }

    private static String readProjectFile(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path direct = current.resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : current.resolve("app").resolve(relativePath);
        if (!Files.exists(file)) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
