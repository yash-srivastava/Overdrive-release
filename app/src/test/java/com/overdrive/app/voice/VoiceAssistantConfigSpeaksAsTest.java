package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

/**
 * The "assistant speaks as" setting: unspecified is the default, male and female load, an unknown
 * stored value falls back to unspecified, the JSON carries the field, and the patch accepts only
 * the three values.
 */
public class VoiceAssistantConfigSpeaksAsTest {

    private static VoiceAssistantConfig withSpeaksAs(String value) throws Exception {
        JSONObject section = new JSONObject();
        if (value != null) section.put("speaksAs", value);
        return VoiceAssistantConfig.from(section);
    }

    @Test
    public void unspecifiedIsTheDefault() throws Exception {
        assertEquals("unspecified", withSpeaksAs(null).speaksAs);
        assertEquals("unspecified",
                VoiceAssistantConfig.from(new JSONObject()).speaksAs);
    }

    @Test
    public void maleAndFemaleLoad() throws Exception {
        assertEquals("male", withSpeaksAs("male").speaksAs);
        assertEquals("female", withSpeaksAs("female").speaksAs);
    }

    @Test
    public void unknownStoredValueFallsBackToUnspecified() throws Exception {
        assertEquals("unspecified", withSpeaksAs("robot").speaksAs);
        assertEquals("unspecified", withSpeaksAs("MALE").speaksAs);
    }

    @Test
    public void toJsonCarriesSpeaksAs() throws Exception {
        assertEquals("female", withSpeaksAs("female").toJson().getString("speaksAs"));
        assertEquals("unspecified", withSpeaksAs(null).toJson().getString("speaksAs"));
        assertEquals("male", VoiceAssistantConfig.from(
                withSpeaksAs("male").toJson()).speaksAs);
    }

    @Test
    public void validatedPatchAcceptsOnlyTheThreeValues() throws Exception {
        for (String value : new String[] {"unspecified", "male", "female"}) {
            JSONObject out = VoiceAssistantConfig.validatedPatch(
                    new JSONObject().put("speaksAs", value));
            assertEquals(value, out.getString("speaksAs"));
        }
        try {
            VoiceAssistantConfig.validatedPatch(new JSONObject().put("speaksAs", "robot"));
            fail("robot is not a speaksAs value");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("speaksAs"));
        }
    }
}
