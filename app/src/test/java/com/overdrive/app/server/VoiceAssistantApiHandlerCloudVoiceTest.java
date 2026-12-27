package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;

import com.overdrive.app.genai.CloudVoiceSettings;
import com.overdrive.app.genai.GenAiConfig;

import org.junit.Test;

/**
 * The in-car voice readiness gate: a live realtime model (OpenAI/Gemini) or
 * cloud voice on an OpenAI-compatible provider both count as ready. The
 * constructors are package-private to the genai package, so the tests build
 * configs through reflection, the same way the genai tests build them directly.
 */
public class VoiceAssistantApiHandlerCloudVoiceTest {

    private static final String COMPATIBLE_URL = "http://192.168.1.20:11434";

    private static CloudVoiceSettings voice(String sttModel, String ttsModel,
            String ttsVoice) throws Exception {
        Constructor<CloudVoiceSettings> c = CloudVoiceSettings.class
                .getDeclaredConstructor(String.class, String.class, String.class,
                        String.class, String.class, String.class, String.class,
                        String.class, Double.class);
        c.setAccessible(true);
        return c.newInstance(sttModel, "", "", ttsModel, ttsVoice, "", "", "", null);
    }

    private static GenAiConfig config(boolean enabled, String provider,
            String baseUrl, String model, String realtimeModel, String apiKey,
            CloudVoiceSettings cloudVoice) throws Exception {
        Class<?>[] types = new Class<?>[]{
                boolean.class, String.class, String.class, String.class,
                String.class, String.class, int.class, String.class, int.class,
                int.class, int.class, String.class, boolean.class, boolean.class,
                boolean.class, String.class, Object.class, String.class,
                CloudVoiceSettings.class
        };
        Constructor<GenAiConfig> c = GenAiConfig.class.getDeclaredConstructor(types);
        c.setAccessible(true);
        return c.newInstance(enabled, provider, baseUrl, model, realtimeModel,
                apiKey, 4096,
                GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", null, "", cloudVoice);
    }

    private static GenAiConfig compatible(String model, CloudVoiceSettings voice)
            throws Exception {
        return config(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE, COMPATIBLE_URL,
                model, "", "", voice);
    }

    @Test
    public void aCompatibleProviderWithAllThreeVoiceFieldsIsReady() throws Exception {
        GenAiConfig config = compatible("text-model",
                voice("stt-model", "tts-model", "Nova"));
        assertTrue(VoiceAssistantApiHandler.voiceReady(config));
        assertEquals("ready", VoiceAssistantApiHandler.genAiReason(config));
    }

    @Test
    public void aMissingVoiceFieldIsNotReady() throws Exception {
        // Each of the three fields, dropped in turn, turns cloud voice off.
        GenAiConfig[] missing = new GenAiConfig[]{
                compatible("text-model", voice("", "tts-model", "Nova")),
                compatible("text-model", voice("stt-model", "", "Nova")),
                compatible("text-model", voice("stt-model", "tts-model", "")),
        };
        for (GenAiConfig config : missing) {
            assertFalse(VoiceAssistantApiHandler.voiceReady(config));
            assertEquals("no_cloud_voice", VoiceAssistantApiHandler.genAiReason(config));
        }
    }

    @Test
    public void aCompatibleProviderWithoutATextModelIsIncomplete() throws Exception {
        GenAiConfig config = compatible("",
                voice("stt-model", "tts-model", "Nova"));
        assertFalse(VoiceAssistantApiHandler.voiceReady(config));
        assertEquals("genai_incomplete", VoiceAssistantApiHandler.genAiReason(config));
    }

    @Test
    public void aDisabledGenAiIsOff() throws Exception {
        GenAiConfig config = config(false, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE,
                COMPATIBLE_URL, "text-model", "", "",
                voice("stt-model", "tts-model", "Nova"));
        assertFalse(VoiceAssistantApiHandler.voiceReady(config));
        assertEquals("genai_off", VoiceAssistantApiHandler.genAiReason(config));
    }

    @Test
    public void anthropicIsNotReadyEvenWithVoiceFieldsFilledIn() throws Exception {
        GenAiConfig config = config(true, GenAiConfig.PROVIDER_ANTHROPIC,
                "https://api.anthropic.com", "text-model", "", "key",
                voice("stt-model", "tts-model", "Nova"));
        assertFalse(VoiceAssistantApiHandler.voiceReady(config));
        assertEquals("provider_unsupported", VoiceAssistantApiHandler.genAiReason(config));
    }

    @Test
    public void openAiWithARealtimeModelIsReady() throws Exception {
        GenAiConfig config = config(true, GenAiConfig.PROVIDER_OPENAI,
                "https://api.openai.com", "example-model", "example-realtime",
                "secret", CloudVoiceSettings.EMPTY);
        assertTrue(VoiceAssistantApiHandler.voiceReady(config));
        assertEquals("ready", VoiceAssistantApiHandler.genAiReason(config));
    }

    @Test
    public void openAiWithoutARealtimeModelIsNotReady() throws Exception {
        GenAiConfig config = config(true, GenAiConfig.PROVIDER_OPENAI,
                "https://api.openai.com", "example-model", "",
                "secret", CloudVoiceSettings.EMPTY);
        assertFalse(VoiceAssistantApiHandler.voiceReady(config));
        assertEquals("no_realtime_model", VoiceAssistantApiHandler.genAiReason(config));
    }
}
