package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

public class VoiceAssistantConfigWakeWordTest {
    @Test public void wakeWordIsOnByDefault() throws Exception {
        assertTrue(VoiceAssistantConfig.from(new JSONObject()).wakeWord);
    }

    @Test public void wakeWordOffIsReadAndWrittenBack() throws Exception {
        VoiceAssistantConfig c = VoiceAssistantConfig.from(new JSONObject().put("wakeWord", false));
        assertFalse(c.wakeWord);
        assertFalse(VoiceAssistantConfig.from(c.toJson()).wakeWord);
    }

    @Test public void switchingTheWakeWordChangesTheRuntimeShape() throws Exception {
        VoiceAssistantConfig on = VoiceAssistantConfig.from(new JSONObject());
        VoiceAssistantConfig off = VoiceAssistantConfig.from(new JSONObject().put("wakeWord", false));
        assertFalse(on.sameRuntimeShape(off));
    }

    @Test public void patchTakesOnlyABoolean() throws Exception {
        assertEquals(false, VoiceAssistantConfig.validatedPatch(new JSONObject().put("wakeWord", false)).get("wakeWord"));
        try {
            VoiceAssistantConfig.validatedPatch(new JSONObject().put("wakeWord", "no"));
            fail("a string must be refused");
        } catch (IllegalArgumentException expected) {
        }
    }
}
