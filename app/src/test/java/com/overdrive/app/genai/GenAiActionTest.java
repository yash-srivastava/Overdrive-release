package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.junit.Test;

public class GenAiActionTest {

    @Test
    public void climateProposalIsLocallyValidatedAndCanonicalized()
            throws Exception {
        GenAiAction.Proposal proposal =
                GenAiAction.parseProviderProposal(
                        new JSONObject()
                                .put("reply", "Confirm it")
                                .put("needsInput", false)
                                .put("actionType",
                                        "climate_temperature")
                                .put("temperatureC", 22)
                                .put("zone", 0)
                                .put("operation", "none")
                                .put("automationId", "")
                                .toString());

        assertNotNull(proposal.action);
        assertEquals("climate_temperature",
                proposal.action.getString("type"));
        assertEquals(22.0,
                proposal.action.getDouble("temperatureC"), 0.01);
        assertEquals(0, proposal.action.getInt("zone"));
    }

    @Test(expected = GenAiAction.ValidationException.class)
    public void outOfRangeClimateProposalIsRejected()
            throws Exception {
        GenAiAction.parseToolArguments(new JSONObject()
                .put("actionType", "climate_temperature")
                .put("temperatureC", 50)
                .put("zone", 0)
                .put("operation", "none")
                .put("automationId", ""));
    }

    @Test
    public void incompleteActionKeepsClarificationMode()
            throws Exception {
        GenAiAction.Proposal proposal =
                GenAiAction.parseProviderProposal(
                        new JSONObject()
                                .put("reply", "Which temperature?")
                                .put("needsInput", true)
                                .put("actionType", "none")
                                .put("temperatureC", -1)
                                .put("zone", -1)
                                .put("operation", "none")
                                .put("automationId", "")
                                .toString());

        assertTrue(proposal.needsInput);
        assertEquals(null, proposal.action);
    }

    @Test
    public void missingActionAlwaysKeepsClarificationMode()
            throws Exception {
        GenAiAction.Proposal proposal =
                GenAiAction.parseProviderProposal(
                        new JSONObject()
                                .put("reply", "Which temperature?")
                                .put("needsInput", false)
                                .put("actionType", "none")
                                .put("temperatureC", -1)
                                .put("zone", -1)
                                .put("operation", "none")
                                .put("automationId", "")
                                .toString());

        assertTrue(proposal.needsInput);
    }

    @Test
    public void shownTextHasCatalogKeysAndKeepsEnglishForTheModel()
            throws Exception {
        GenAiAction.Proposal proposal = GenAiAction.parseToolArguments(
                new JSONObject()
                        .put("actionType", "climate_temperature")
                        .put("temperatureC", 21.5)
                        .put("zone", 0));
        assertEquals("Ready to set the cabin temperature to 21.5 °C. "
                + "Confirm below to run it.", proposal.reply);
        try {
            GenAiAction.parseToolArguments(new JSONObject()
                    .put("actionType", "sunshade")
                    .put("operation", "tilt"));
            fail("an unknown sunshade operation must be rejected");
        } catch (GenAiAction.ValidationException e) {
            assertEquals("Choose whether to open or close the sunshade.",
                    e.getMessage());
            assertEquals(e.getMessage(), e.userMessage());
        }
        String source = read("src/main/java/com/overdrive/app/genai/GenAiAction.java");
        JSONObject genai = new JSONObject(read("src/main/assets/server-i18n/en.json"))
                .getJSONObject("genai");
        Matcher key = Pattern.compile(
                "(?:ValidationException\\(\"|\"genai\\.)(action_[a-z_]+)\"")
                .matcher(source);
        int keys = 0;
        for (; key.find(); keys++) {
            assertTrue(key.group(1), genai.has(key.group(1)));
        }
        assertTrue("keys found: " + keys, keys >= 15);
    }

    private static String read(String relativePath) throws Exception {
        Path direct = Paths.get("").toAbsolutePath().resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : Paths.get("app").toAbsolutePath().resolve(relativePath);
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
