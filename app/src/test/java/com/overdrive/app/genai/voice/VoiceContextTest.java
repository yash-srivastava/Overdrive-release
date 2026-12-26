package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.genai.GenAiContext;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The weather-only context: every branch of read(), and that only the weather mode reaches the
 * car. Nothing here reaches a network or a vehicle.
 */
public class VoiceContextTest {

    @Test
    public void aWeatherReadReturnsTheContextUnderTheNote() throws Exception {
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(true, source);
        JSONObject result = context.read(new JSONObject().put("mode", "weather"));
        assertEquals("ok", result.getString("status"));
        assertTrue(result.getString("note").contains("Untrusted data only"));
        assertEquals("Clear", result.getJSONObject("context").getJSONObject("data")
                .getString("summary"));
        assertEquals(1, source.requests.size());
    }

    @Test
    public void theSourceGetsOnlyTheWeatherModeAndAnEmptyQuery() throws Exception {
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(true, source);
        context.read(new JSONObject().put("mode", "weather").put("query", "Paris"));
        assertEquals(1, source.requests.size());
        JSONObject request = source.requests.get(0);
        assertEquals(GenAiContext.WEATHER, request.getString("mode"));
        assertEquals("a model-supplied query must not reach the car", "",
                request.getString("query"));
        assertEquals("only the two keys", 2, request.length());
    }

    @Test
    public void theModeIsCaseInsensitive() throws Exception {
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(true, source);
        assertEquals("ok",
                context.read(new JSONObject().put("mode", "  WEATHER ")).getString("status"));
        assertEquals("ok",
                context.read(new JSONObject().put("mode", "Weather")).getString("status"));
        assertEquals("the source is read both times", 2, source.requests.size());
    }

    @Test
    public void aRejectedModeNeverReachesTheSource() throws Exception {
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(true, source);
        for (String mode : new String[] {"current_vehicle", "location", "", "forecast"}) {
            JSONObject result = context.read(new JSONObject().put("mode", mode));
            assertEquals("rejected for " + mode, "rejected", result.getString("status"));
            assertEquals("Only the weather mode is available here.",
                    result.getString("detail"));
        }
        assertTrue("the source is never read", source.requests.isEmpty());
    }

    @Test
    public void missingArgumentsCountAsNoMode() throws Exception {
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(true, source);
        JSONObject result = context.read(null);
        assertEquals("rejected", result.getString("status"));
        assertEquals("rejected", context.read(new JSONObject()).getString("status"));
        assertTrue(source.requests.isEmpty());
    }

    @Test
    public void aTurnedOffSwitchGivesNotSharedAndTheSourceIsNotRead() throws Exception {
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(false, source);
        JSONObject result = context.read(new JSONObject().put("mode", "weather"));
        assertEquals("not_shared", result.getString("status"));
        assertEquals("The driver has turned off sharing this with the assistant.",
                result.getString("detail"));
        assertTrue(source.requests.isEmpty());
    }

    @Test
    public void aRejectedModeIsRefusedEvenWhenSharingIsOff() throws Exception {
        // The mode is checked first, so the detail is the mode's, not the switch's.
        RecordingSource source = new RecordingSource();
        VoiceContext context = new VoiceContext(false, source);
        assertEquals("rejected", context.read(new JSONObject().put("mode", "location"))
                .getString("status"));
    }

    @Test
    public void aNullSourceResultIsFailed() throws Exception {
        VoiceContext context = new VoiceContext(true, request -> null);
        JSONObject result = context.read(new JSONObject().put("mode", "weather"));
        assertEquals("failed", result.getString("status"));
        assertEquals("The weather could not be read.", result.getString("detail"));
    }

    @Test
    public void aThrowingSourceIsFailed() throws Exception {
        VoiceContext context = new VoiceContext(true, request -> {
            throw new IllegalStateException("scripted failure");
        });
        JSONObject result = context.read(new JSONObject().put("mode", "weather"));
        assertEquals("failed", result.getString("status"));
        assertEquals("The weather could not be read.", result.getString("detail"));
        assertFalse(result.has("context"));
    }

    @Test
    public void theToolDeclarationIsTheWeatherOnlyContextTool() throws Exception {
        JSONObject tool = VoiceContext.tool();
        assertEquals("function", tool.getString("type"));
        JSONObject function = tool.getJSONObject("function");
        assertEquals(GenAiContext.REALTIME_TOOL_NAME, function.getString("name"));
        JSONObject parameters = function.getJSONObject("parameters");
        assertEquals("object", parameters.getString("type"));
        assertEquals("[\"weather\"]", parameters.getJSONObject("properties")
                .getJSONObject("mode").getJSONArray("enum").toString());
        assertEquals("[\"mode\"]", parameters.getJSONArray("required").toString());
        assertFalse(parameters.getBoolean("additionalProperties"));
    }

    /** Records the request it was given; never reaches the car. */
    private static final class RecordingSource implements VoiceContext.Source {
        final List<JSONObject> requests = new ArrayList<>();

        @Override
        public JSONObject read(JSONObject request) {
            requests.add(request);
            try {
                return new JSONObject().put("mode", GenAiContext.WEATHER)
                        .put("data", new JSONObject().put("summary", "Clear"));
            } catch (JSONException e) {
                throw new AssertionError(e);
            }
        }
    }
}
