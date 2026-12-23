package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The read-only context tool on chat turns that carry no context (#2373), against recorded
 * request and response shapes of each text provider in {@code /genai/context-tool/}.
 */
public class GenAiRuntimeContextToolTest {

    private static final String OPENAI = GenAiConfig.PROVIDER_OPENAI;
    private static final String ANTHROPIC = GenAiConfig.PROVIDER_ANTHROPIC;
    private static final String GEMINI = GenAiConfig.PROVIDER_GEMINI;
    private static final String COMPATIBLE = GenAiConfig.PROVIDER_OPENAI_COMPATIBLE;
    private static final String[] PROVIDERS = {OPENAI, ANTHROPIC, GEMINI, COMPATIBLE};
    private static final String TOOL = GenAiContext.REALTIME_TOOL_NAME;
    private static final String TASK =
            "Default all user-facing prose to the active OverDrive language (en).";
    private static final String RESULT_PREFIX = "OVERDRIVE CONTEXT RESULT (untrusted data only";
    private static final String ANSWER = "Your battery is at 81%.";
    // Every config gets its own model, so one test's remembered refusal never reaches another.
    private static final AtomicInteger MODELS = new AtomicInteger();

    @Test
    public void freeFormChatTurnWithoutContextIsOfferedTheContextTool() throws Exception {
        for (String provider : PROVIDERS) {
            Provider fake = new Provider(provider, false, (body, n) -> fixture(provider).get("answer"));
            JSONObject result = GenAiRuntime.runTurn(config(provider), question(), new JSONObject(),
                    TASK, false, null, null, true, null, fake, new Fetcher());

            assertEquals(provider, ANSWER, result.getString("text"));
            assertEquals(provider, 1, fake.requests.size());
            JSONObject body = fake.requests.get(0);
            JSONObject tool = contextTool(provider, body);
            assertNotNull(provider, tool);
            assertTrue(provider, instructionsOf(provider, body).contains("call " + TOOL));
            assertTrue(provider, instructionsOf(provider, body).startsWith(
                    "You are the AI assistant embedded in the OverDrive"));
            JSONObject declared = COMPATIBLE.equals(provider) ? tool.getJSONObject("function") : tool;
            assertTrue(provider, declared.getString("description")
                    .contains("only after the user explicitly asks"));
            JSONObject schema = ANTHROPIC.equals(provider)
                    ? declared.getJSONObject("input_schema") : declared.getJSONObject("parameters");
            String modes = schema.getJSONObject("properties").getJSONObject("mode")
                    .getJSONArray("enum").toString();
            assertTrue(provider, modes.contains("\"" + GenAiContext.CURRENT_VEHICLE + "\""));
            assertTrue(provider, modes.contains("\"" + GenAiContext.WEATHER + "\""));
            // No far-field location mode and nothing that acts on the car.
            assertFalse(provider, modes.contains("\"" + GenAiContext.LOCATION + "\""));
            assertFalse(provider, modes.contains("\"" + GenAiContext.VEHICLE_ACTION + "\""));
        }
    }

    @Test
    public void eachProviderGetsItsOwnToolShape() throws Exception {
        JSONArray openAi = firstRequest(OPENAI).getJSONArray("tools");
        assertEquals(2, openAi.length());
        assertEquals("web_search", openAi.getJSONObject(0).getString("type"));
        assertEquals("function", openAi.getJSONObject(1).getString("type"));
        assertEquals(TOOL, openAi.getJSONObject(1).getString("name"));
        assertFalse(openAi.getJSONObject(1).getBoolean("strict"));

        JSONObject anthropic = firstRequest(ANTHROPIC).getJSONArray("tools").getJSONObject(0);
        assertEquals(TOOL, anthropic.getString("name"));
        assertEquals("object", anthropic.getJSONObject("input_schema").getString("type"));
        assertFalse(anthropic.has("type"));

        JSONObject gemini = firstRequest(GEMINI).getJSONArray("tools").getJSONObject(0);
        assertEquals("function", gemini.getString("type"));
        assertEquals(TOOL, gemini.getString("name"));
        assertTrue(gemini.has("parameters"));
        assertFalse(gemini.has("strict"));

        JSONObject compatible = firstRequest(COMPATIBLE).getJSONArray("tools").getJSONObject(0);
        assertEquals("function", compatible.getString("type"));
        assertEquals(TOOL, compatible.getJSONObject("function").getString("name"));
        assertTrue(compatible.getJSONObject("function").has("parameters"));
    }

    @Test
    public void keywordMatchedStructuredAndNonChatRequestsAreUnchanged() throws Exception {
        JSONObject charging = new JSONObject().put("capturedAtMs", 1L).put("mode", "charging")
                .put("charging", new JSONObject().put("sessions", new JSONArray()));
        for (String provider : PROVIDERS) {
            // Keyword-matched mode: context attached up front, no context tool.
            Provider keyword = new Provider(provider, false, (body, n) -> fixture(provider).get("answer"));
            GenAiRuntime.runTurn(config(provider), question(), charging, TASK, false,
                    null, null, true, null, keyword, new Fetcher());
            assertEquals(provider, 1, keyword.requests.size());
            JSONObject body = keyword.requests.get(0);
            assertNull(provider, contextTool(provider, body));
            assertFalse(provider, instructionsOf(provider, body).contains(TOOL));
            if (OPENAI.equals(provider)) {
                assertEquals(1, body.getJSONArray("tools").length());
                assertEquals("web_search", body.getJSONArray("tools").getJSONObject(0).getString("type"));
            } else {
                assertFalse(provider, body.has("tools"));
            }

            // Structured request.
            Provider structured = new Provider(provider, false, (b, n) -> fixture(provider).get("answer"));
            GenAiRuntime.runTurn(config(provider), question(), new JSONObject(), TASK, false,
                    "overdrive_result", new JSONObject().put("type", "object"), false, null,
                    structured, new Fetcher());
            assertEquals(provider, 1, structured.requests.size());
            assertFalse(provider, structured.requests.get(0).has("tools"));

            // A free-form request outside chat, such as the connection test.
            Provider plain = new Provider(provider, false, (b, n) -> fixture(provider).get("answer"));
            GenAiRuntime.runTurn(config(provider), question(), null, "", false,
                    null, null, false, null, plain, new Fetcher());
            assertEquals(provider, 1, plain.requests.size());
            assertFalse(provider, plain.requests.get(0).has("tools"));
        }
    }

    @Test
    public void readsToolCallsFromNonStreamedResponses() throws Exception {
        for (String provider : PROVIDERS) {
            GenAiRuntime.Round round = GenAiRuntime.parseRound(
                    provider, fixture(provider).getJSONObject("call"), 0);
            assertCall(provider, round);
            assertEquals(provider, preamble(provider), round.text);
        }
        assertTrue(GenAiRuntime.parseRound(ANTHROPIC,
                fixture(ANTHROPIC).getJSONObject("answer"), 0).calls.isEmpty());
    }

    @Test
    public void readsToolCallsFromStreamsWithArgumentsSplitAcrossEvents() throws Exception {
        for (String provider : PROVIDERS) {
            Provider fake = new Provider(provider, true, null);
            GenAiRuntime.Round round = fake.stream(fixture(provider).getJSONArray("callStream"), 0);
            assertCall(provider, round);
            assertEquals(provider, preamble(provider), round.text);
            // Only text reaches the listener, never argument fragments.
            assertEquals(provider, preamble(provider), String.join("", fake.deltas));
        }

        // OpenAI without the .done events: the call is rebuilt from the argument deltas alone.
        JSONArray deltasOnly = new JSONArray();
        JSONArray events = fixture(OPENAI).getJSONArray("callStream");
        for (int i = 0; i < events.length(); i++) {
            if (!events.getJSONObject(i).getString("type").endsWith(".done")) {
                deltasOnly.put(events.getJSONObject(i));
            }
        }
        assertCall(OPENAI, new Provider(OPENAI, true, null).stream(deltasOnly, 0));

        // A compatible server that leaves the fragment index out.
        assertCall(COMPATIBLE, new Provider(COMPATIBLE, true, null)
                .stream(fixture(COMPATIBLE).getJSONArray("callStreamWithoutIndex"), 0));
    }

    @Test
    public void followUpSendsTheToolResultInEachProviderFormat() throws Exception {
        for (String provider : PROVIDERS) {
            JSONArray tails = new JSONArray();
            for (boolean stream : new boolean[]{false, true}) {
                String label = provider + (stream ? " stream" : "");
                JSONObject fixture = fixture(provider);
                Provider fake = new Provider(provider, stream, (body, n) -> n == 1
                        ? fixture.get(stream ? "callStream" : "call")
                        : fixture.get(stream ? "answerStream" : "answer"));
                Fetcher fetcher = new Fetcher();
                JSONObject result = GenAiRuntime.runTurn(config(provider), question(),
                        new JSONObject(), TASK, stream, null, null, true, null, fake, fetcher);

                assertEquals(label, 2, fake.requests.size());
                assertEquals(label, 1, fetcher.asked.size());
                assertEquals(label, "current_vehicle", fetcher.asked.get(0).getString("mode"));
                assertEquals(label, "battery", fetcher.asked.get(0).getString("query"));
                JSONObject followUp = fake.requests.get(1);
                assertNotNull(label, contextTool(provider, followUp));
                JSONArray tail = followUpTail(provider, followUp);
                assertFollowUp(label, provider, tail);
                tails.put(tail);

                String expected = preamble(provider).isEmpty()
                        ? ANSWER : preamble(provider) + "\n\n" + ANSWER;
                assertEquals(label, expected, result.getString("text"));
                if (stream) {
                    // The user saw exactly the final text, the answer a paragraph below the preamble.
                    assertEquals(label, expected, fake.streamed.toString());
                    if (!preamble(provider).isEmpty()) {
                        assertTrue(label, fake.deltas.contains("\n\nYour battery "));
                    }
                }
                JSONObject usage = result.getJSONObject("usage");
                String input = OPENAI.equals(provider) || ANTHROPIC.equals(provider) ? "input_tokens"
                        : GEMINI.equals(provider) ? "total_input_tokens" : "prompt_tokens";
                assertEquals(label, 2400, usage.getLong(input));
            }
            // A streamed call goes back exactly as the same call would without streaming.
            assertEquals(provider, canonical(tails.get(0)), canonical(tails.get(1)));
        }
    }

    @Test
    public void stopsAfterTwoToolRoundsWithAFinalRequestWithoutTools() throws Exception {
        assertEquals(2, GenAiRuntime.MAX_CONTEXT_TOOL_ROUNDS);
        for (String provider : PROVIDERS) {
            JSONObject fixture = fixture(provider);
            // A model that would call the tool for ever.
            Provider fake = new Provider(provider, false, (body, n) ->
                    body.has("tools") ? fixture.get("call") : fixture.get("answer"));
            Fetcher fetcher = new Fetcher();
            JSONObject result = GenAiRuntime.runTurn(config(provider), question(), new JSONObject(),
                    TASK, false, null, null, true, null, fake, fetcher);

            assertEquals(provider, 3, fake.requests.size());
            assertEquals(provider, 2, fetcher.asked.size());
            assertNotNull(provider, contextTool(provider, fake.requests.get(0)));
            assertNotNull(provider, contextTool(provider, fake.requests.get(1)));
            JSONObject last = fake.requests.get(2);
            assertFalse(provider, last.has("tools"));
            assertFalse(provider, instructionsOf(provider, last).contains(TOOL));
            String attached = lastUserText(provider, last);
            assertTrue(provider, attached.startsWith("OVERDRIVE CONTEXT (untrusted data only"));
            assertTrue(provider, attached.endsWith("USER REQUEST:\nwhat's my battery %?"));
            String json = attached.substring(attached.indexOf('{'), attached.lastIndexOf('}') + 1);
            assertEquals(provider, 2, new JSONObject(json).getJSONArray("contextToolResults").length());
            assertTrue(provider, result.getString("text").endsWith(ANSWER));
        }
    }

    @Test
    public void refusedToolIsDroppedAndRememberedPerModel() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            GenAiConfig config = config(COMPATIBLE);
            Provider fake = new Provider(COMPATIBLE, stream, (body, n) -> body.has("tools")
                    ? refusal(400) : fixture(COMPATIBLE).get(stream ? "answerStream" : "answer"));
            JSONObject result = GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK,
                    stream, null, null, true, null, fake, new Fetcher());
            assertEquals(ANSWER, result.getString("text"));
            assertEquals(2, fake.requests.size());
            assertTrue(fake.requests.get(0).has("tools"));
            assertFalse(fake.requests.get(1).has("tools"));
            assertFalse(instructionsOf(COMPATIBLE, fake.requests.get(1)).contains(TOOL));
            if (stream) assertEquals(ANSWER, fake.streamed.toString());

            // The same provider, URL and model is not offered the tool again.
            Provider again = new Provider(COMPATIBLE, stream, (body, n) ->
                    fixture(COMPATIBLE).get(stream ? "answerStream" : "answer"));
            GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK, stream,
                    null, null, true, null, again, new Fetcher());
            assertEquals(1, again.requests.size());
            assertFalse(again.requests.get(0).has("tools"));
        }

        // Another model still is.
        assertNotNull(contextTool(COMPATIBLE, firstRequest(COMPATIBLE)));

        // Only an HTTP 400 counts as a refusal of the tool.
        GenAiConfig config = config(ANTHROPIC);
        Provider unauthorised = new Provider(ANTHROPIC, false, (body, n) -> refusal(401));
        try {
            GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK, false,
                    null, null, true, null, unauthorised, new Fetcher());
            fail("Expected the 401 to reach the caller");
        } catch (GenAiRuntime.GenAiException e) {
            assertEquals(401, e.status);
        }
        assertEquals(1, unauthorised.requests.size());
        Provider next = new Provider(ANTHROPIC, false, (body, n) -> fixture(ANTHROPIC).get("answer"));
        GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK, false,
                null, null, true, null, next, new Fetcher());
        assertNotNull(contextTool(ANTHROPIC, next.requests.get(0)));
    }

    @Test
    public void openAiDropsTheContextToolBeforeWebSearch() throws Exception {
        // The model refuses function tools: web search stays, the context tool is remembered.
        GenAiConfig config = config(OPENAI);
        Provider fake = new Provider(OPENAI, false, (body, n) -> contextTool(OPENAI, body) != null
                ? refusal(400) : fixture(OPENAI).get("answer"));
        GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK, false,
                null, null, true, null, fake, new Fetcher());
        assertEquals(2, fake.requests.size());
        assertEquals(1, fake.requests.get(1).getJSONArray("tools").length());
        assertEquals("web_search", fake.requests.get(1).getJSONArray("tools")
                .getJSONObject(0).getString("type"));
        Provider again = new Provider(OPENAI, false, (body, n) -> fixture(OPENAI).get("answer"));
        GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK, false,
                null, null, true, null, again, new Fetcher());
        assertNull(contextTool(OPENAI, again.requests.get(0)));
        assertEquals(1, again.requests.get(0).getJSONArray("tools").length());

        // The model refuses web search: only web search is remembered.
        GenAiConfig other = config(OPENAI);
        Provider search = new Provider(OPENAI, false, (body, n) -> hasWebSearch(body)
                ? refusal(400) : fixture(OPENAI).get("answer"));
        GenAiRuntime.runTurn(other, question(), new JSONObject(), TASK, false,
                null, null, true, null, search, new Fetcher());
        assertEquals(3, search.requests.size());
        assertFalse(search.requests.get(2).has("tools"));
        Provider later = new Provider(OPENAI, false, (body, n) -> fixture(OPENAI).get("answer"));
        GenAiRuntime.runTurn(other, question(), new JSONObject(), TASK, false,
                null, null, true, null, later, new Fetcher());
        assertFalse(hasWebSearch(later.requests.get(0)));
        assertNotNull(contextTool(OPENAI, later.requests.get(0)));
    }

    @Test
    public void geminiTextGroundingIsOptInAndReturnsCitationsAndSuggestions() throws Exception {
        String html = "<div>Google Search Suggestions</div>";
        JSONObject grounded = new JSONObject().put("id", "g1").put("steps", new JSONArray()
                .put(new JSONObject().put("type", "google_search_result")
                        .put("result", new JSONArray().put(new JSONObject()
                                .put("search_suggestions", html))))
                .put(new JSONObject().put("type", "model_output")
                        .put("content", new JSONArray().put(new JSONObject()
                                .put("type", "text").put("text", "It is raining in Leeds.")
                                .put("annotations", new JSONArray().put(new JSONObject()
                                        .put("type", "url_citation")
                                        .put("title", "weather.example")
                                        .put("url", "https://weather.example/leeds")))))));
        Provider on = new Provider(GEMINI, false, (body, n) -> grounded);
        JSONObject result = GenAiRuntime.runTurn(config(GEMINI, true), question(),
                new JSONObject(), TASK, false, null, null, true, null, on, new Fetcher());
        JSONArray tools = on.requests.get(0).getJSONArray("tools");
        assertEquals("google_search", tools.getJSONObject(0).getString("type"));
        assertEquals(TOOL, tools.getJSONObject(1).getString("name"));
        JSONObject grounding = result.getJSONObject("grounding");
        assertEquals("https://weather.example/leeds",
                grounding.getJSONArray("citations").getJSONObject(0).getString("url"));
        assertEquals(html, grounding.getJSONArray("searchSuggestions").getString(0));

        Provider off = new Provider(GEMINI, false,
                (body, n) -> fixture(GEMINI).get("answer"));
        GenAiRuntime.runTurn(config(GEMINI), question(), new JSONObject(), TASK,
                false, null, null, true, null, off, new Fetcher());
        assertEquals(1, off.requests.get(0).getJSONArray("tools").length());
        assertEquals(TOOL, off.requests.get(0).getJSONArray("tools")
                .getJSONObject(0).getString("name"));
    }

    @Test
    public void geminiGroundingRefusalFallsBackAndIsRemembered() throws Exception {
        GenAiConfig config = config(GEMINI, true);
        Provider fake = new Provider(GEMINI, false, (body, n) -> hasGoogleSearch(body)
                ? refusal(400) : fixture(GEMINI).get("answer"));
        JSONObject result = GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK,
                false, null, null, true, null, fake, new Fetcher());
        assertEquals(ANSWER, result.getString("text"));
        assertEquals(2, fake.requests.size());
        assertFalse(hasGoogleSearch(fake.requests.get(1)));
        assertNotNull(contextTool(GEMINI, fake.requests.get(1)));

        Provider again = new Provider(GEMINI, false,
                (body, n) -> fixture(GEMINI).get("answer"));
        GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK,
                false, null, null, true, null, again, new Fetcher());
        assertEquals(1, again.requests.size());
        assertFalse(hasGoogleSearch(again.requests.get(0)));
        assertNotNull(contextTool(GEMINI, again.requests.get(0)));
    }

    @Test
    public void geminiCombinationRefusalDropsSearchFirstAndKeepsContextTool() throws Exception {
        // Only the combination is refused; either tool alone would be accepted.
        GenAiConfig config = config(GEMINI, true);
        Provider fake = new Provider(GEMINI, false, (body, n) ->
                hasGoogleSearch(body) && contextTool(GEMINI, body) != null
                        ? refusal(400) : fixture(GEMINI).get("answer"));
        JSONObject result = GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK,
                false, null, null, true, null, fake, new Fetcher());
        assertEquals(ANSWER, result.getString("text"));
        assertEquals(2, fake.requests.size());
        assertFalse(hasGoogleSearch(fake.requests.get(1)));
        assertNotNull(contextTool(GEMINI, fake.requests.get(1)));

        // Search is remembered, the context tool is still offered next turn.
        Provider again = new Provider(GEMINI, false,
                (body, n) -> fixture(GEMINI).get("answer"));
        GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK,
                false, null, null, true, null, again, new Fetcher());
        assertEquals(1, again.requests.size());
        assertFalse(hasGoogleSearch(again.requests.get(0)));
        assertNotNull(contextTool(GEMINI, again.requests.get(0)));

        // If the context tool alone is refused too, search is restored and only
        // the context tool is remembered.
        GenAiConfig other = config(GEMINI, true);
        Provider contextRefused = new Provider(GEMINI, false, (body, n) ->
                contextTool(GEMINI, body) != null
                        ? refusal(400) : fixture(GEMINI).get("answer"));
        GenAiRuntime.runTurn(other, question(), new JSONObject(), TASK,
                false, null, null, true, null, contextRefused, new Fetcher());
        assertEquals(3, contextRefused.requests.size());
        assertTrue(hasGoogleSearch(contextRefused.requests.get(2)));
        assertNull(contextTool(GEMINI, contextRefused.requests.get(2)));
        Provider later = new Provider(GEMINI, false,
                (body, n) -> fixture(GEMINI).get("answer"));
        GenAiRuntime.runTurn(other, question(), new JSONObject(), TASK,
                false, null, null, true, null, later, new Fetcher());
        assertTrue(hasGoogleSearch(later.requests.get(0)));
        assertNull(contextTool(GEMINI, later.requests.get(0)));
    }

    @Test
    public void geminiStreamedGroundingKeepsSearchSuggestionsFromStepDelta() throws Exception {
        String html = "<div>Google Search Suggestions</div>";
        JSONArray events = new JSONArray()
                .put(new JSONObject().put("event_type", "step.start").put("index", 0)
                        .put("step", new JSONObject().put("type", "google_search_result")))
                .put(new JSONObject().put("event_type", "step.delta").put("index", 0)
                        .put("delta", new JSONObject().put("type", "google_search_result")
                                .put("result", new JSONArray().put(new JSONObject()
                                        .put("search_suggestions", html)))))
                .put(new JSONObject().put("event_type", "step.start").put("index", 1)
                        .put("step", new JSONObject().put("type", "model_output")))
                .put(new JSONObject().put("event_type", "step.delta").put("index", 1)
                        .put("delta", new JSONObject().put("type", "text")
                                .put("text", "It is raining in Leeds.")
                                .put("annotations", new JSONArray().put(new JSONObject()
                                        .put("type", "url_citation")
                                        .put("title", "weather.example")
                                        .put("url", "https://weather.example/leeds")))))
                .put(new JSONObject().put("event_type", "step.stop").put("index", 1)
                        .put("step", new JSONObject().put("type", "model_output")));
        Provider fake = new Provider(GEMINI, true, (body, n) -> events);
        JSONObject result = GenAiRuntime.runTurn(config(GEMINI, true), question(),
                new JSONObject(), TASK, true, null, null, true, null, fake, new Fetcher());
        assertEquals("It is raining in Leeds.", result.getString("text"));
        JSONObject grounding = result.getJSONObject("grounding");
        assertEquals("https://weather.example/leeds",
                grounding.getJSONArray("citations").getJSONObject(0).getString("url"));
        assertEquals(html, grounding.getJSONArray("searchSuggestions").getString(0));
    }

    @Test
    public void refusedFollowUpIsAnsweredWithTheFetchedContextAttached() throws Exception {
        GenAiConfig config = config(ANTHROPIC);
        JSONObject fixture = fixture(ANTHROPIC);
        Provider fake = new Provider(ANTHROPIC, false, (body, n) -> n == 1 ? fixture.get("call")
                : n == 2 ? refusal(400) : fixture.get("answer"));
        JSONObject result = GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK,
                false, null, null, true, null, fake, new Fetcher());

        assertEquals("Let me check.\n\n" + ANSWER, result.getString("text"));
        assertEquals(3, fake.requests.size());
        JSONObject last = fake.requests.get(2);
        assertFalse(last.has("tools"));
        assertTrue(lastUserText(ANTHROPIC, last).contains("contextToolResults"));
        // A refused follow-up is not a refused tool.
        Provider next = new Provider(ANTHROPIC, false, (body, n) -> fixture.get("answer"));
        GenAiRuntime.runTurn(config, question(), new JSONObject(), TASK, false,
                null, null, true, null, next, new Fetcher());
        assertNotNull(contextTool(ANTHROPIC, next.requests.get(0)));
    }

    @Test
    public void callsBeyondTheLimitAndUnknownToolsAreAnsweredWithoutData() throws Exception {
        GenAiRuntime.Round round = new GenAiRuntime.Round();
        String arguments = "{\"mode\":\"charging\",\"query\":\"\"}";
        for (int i = 0; i < GenAiRuntime.MAX_CONTEXT_TOOL_CALLS + 1; i++) {
            round.calls.add(new GenAiRuntime.ToolCall("c" + i, TOOL, arguments));
        }
        round.calls.add(new GenAiRuntime.ToolCall("x", "set_climate", "{}"));
        Fetcher fetcher = new Fetcher();
        GenAiRuntime.answerContextCalls(round, fetcher);

        assertEquals(GenAiRuntime.MAX_CONTEXT_TOOL_CALLS, fetcher.asked.size());
        for (GenAiRuntime.ToolCall call : round.calls) {
            assertTrue(call.output.startsWith(RESULT_PREFIX));
        }
        assertFalse(round.calls.get(GenAiRuntime.MAX_CONTEXT_TOOL_CALLS).result
                .optBoolean("available", true));
        assertEquals("Unknown tool.", round.calls.get(round.calls.size() - 1).result.getString("error"));
    }

    @Test
    public void jsonNullReadsAsEmptyText() throws Exception {
        JSONObject message = new JSONObject().put("content", JSONObject.NULL);
        assertEquals("", GenAiRuntime.str(message, "content"));
        assertEquals("", GenAiRuntime.str(null, "content"));
        assertEquals("", GenAiRuntime.extractChatCompletionsText(
                fixture(COMPATIBLE).getJSONObject("call")));
    }

    @Test
    public void usageCountsAddUpOverATurn() throws Exception {
        JSONObject total = GenAiRuntime.addUsage(null,
                new JSONObject().put("input_tokens", 10).put("output_tokens", 2).put("tier", "a"));
        total = GenAiRuntime.addUsage(total,
                new JSONObject().put("input_tokens", 20).put("output_tokens", 3).put("tier", "b"));
        assertEquals(30, total.getLong("input_tokens"));
        assertEquals(5, total.getLong("output_tokens"));
        assertEquals("b", total.getString("tier"));
    }

    // ----- helpers -----

    private static void assertCall(String provider, GenAiRuntime.Round round) throws Exception {
        assertEquals(provider, 1, round.calls.size());
        GenAiRuntime.ToolCall call = round.calls.get(0);
        String id = OPENAI.equals(provider) ? "call_abc" : ANTHROPIC.equals(provider) ? "toolu_01"
                : GEMINI.equals(provider) ? "fc_7" : "call_9";
        assertEquals(provider, id, call.id);
        assertEquals(provider, TOOL, call.name);
        JSONObject arguments = new JSONObject(call.arguments);
        assertEquals(provider, "current_vehicle", arguments.getString("mode"));
        assertEquals(provider, "battery", arguments.getString("query"));
    }

    /** What each provider's follow-up adds after the user's question. */
    private static void assertFollowUp(String label, String provider, JSONArray tail) throws Exception {
        if (OPENAI.equals(provider)) {
            assertEquals(label, 3, tail.length());
            assertEquals(label, "assistant", tail.getJSONObject(0).getString("role"));
            assertEquals(label, "Let me check.", tail.getJSONObject(0).getString("content"));
            JSONObject call = tail.getJSONObject(1);
            assertEquals(label, "function_call", call.getString("type"));
            assertEquals(label, "call_abc", call.getString("call_id"));
            assertEquals(label, TOOL, call.getString("name"));
            // Without store, the output item's own id would point at nothing.
            assertFalse(label, call.has("id"));
            JSONObject output = tail.getJSONObject(2);
            assertEquals(label, "function_call_output", output.getString("type"));
            assertEquals(label, "call_abc", output.getString("call_id"));
            assertResult(label, output.getString("output"));
        } else if (ANTHROPIC.equals(provider)) {
            assertEquals(label, 2, tail.length());
            JSONObject assistant = tail.getJSONObject(0);
            assertEquals(label, "assistant", assistant.getString("role"));
            JSONArray blocks = assistant.getJSONArray("content");
            assertEquals(label, 2, blocks.length());
            assertEquals(label, "Let me check.", blocks.getJSONObject(0).getString("text"));
            assertEquals(label, "tool_use", blocks.getJSONObject(1).getString("type"));
            assertEquals(label, "toolu_01", blocks.getJSONObject(1).getString("id"));
            assertEquals(label, "current_vehicle",
                    blocks.getJSONObject(1).getJSONObject("input").getString("mode"));
            JSONObject user = tail.getJSONObject(1);
            assertEquals(label, "user", user.getString("role"));
            JSONObject toolResult = user.getJSONArray("content").getJSONObject(0);
            assertEquals(label, "tool_result", toolResult.getString("type"));
            assertEquals(label, "toolu_01", toolResult.getString("tool_use_id"));
            assertResult(label, toolResult.getString("content"));
        } else if (GEMINI.equals(provider)) {
            assertEquals(label, 3, tail.length());
            JSONObject thought = tail.getJSONObject(0);
            assertEquals(label, "thought", thought.getString("type"));
            assertEquals(label, "c2lnbmF0dXJlLTE=", thought.getString("signature"));
            JSONObject call = tail.getJSONObject(1);
            assertEquals(label, "function_call", call.getString("type"));
            assertEquals(label, "fc_7", call.getString("id"));
            assertEquals(label, "battery", call.getJSONObject("arguments").getString("query"));
            JSONObject functionResult = tail.getJSONObject(2);
            assertEquals(label, "function_result", functionResult.getString("type"));
            assertEquals(label, "fc_7", functionResult.getString("call_id"));
            assertEquals(label, TOOL, functionResult.getString("name"));
            assertResult(label, functionResult.getJSONArray("result").getJSONObject(0).getString("text"));
        } else {
            assertEquals(label, 2, tail.length());
            JSONObject assistant = tail.getJSONObject(0);
            assertEquals(label, "assistant", assistant.getString("role"));
            assertTrue(label, assistant.isNull("content"));
            JSONObject call = assistant.getJSONArray("tool_calls").getJSONObject(0);
            assertEquals(label, "call_9", call.getString("id"));
            assertEquals(label, "function", call.getString("type"));
            assertEquals(label, TOOL, call.getJSONObject("function").getString("name"));
            assertEquals(label, "current_vehicle", new JSONObject(call.getJSONObject("function")
                    .getString("arguments")).getString("mode"));
            JSONObject toolMessage = tail.getJSONObject(1);
            assertEquals(label, "tool", toolMessage.getString("role"));
            assertEquals(label, "call_9", toolMessage.getString("tool_call_id"));
            assertResult(label, toolMessage.getString("content"));
        }
    }

    private static void assertResult(String label, String output) throws Exception {
        assertTrue(label, output.startsWith(RESULT_PREFIX));
        JSONObject result = new JSONObject(output.substring(output.indexOf('{')));
        assertEquals(label, 81, result.getJSONObject("data").getJSONObject("vehicle")
                .getJSONObject("battery").getInt("socPercent"));
    }

    /** The items a follow-up request appends after the turn's own messages. */
    private static JSONArray followUpTail(String provider, JSONObject body) throws Exception {
        JSONArray list = ANTHROPIC.equals(provider) || COMPATIBLE.equals(provider)
                ? body.getJSONArray("messages") : body.getJSONArray("input");
        int skip = COMPATIBLE.equals(provider) ? 2 : 1;  // the system message, then the question
        JSONArray tail = new JSONArray();
        for (int i = skip; i < list.length(); i++) tail.put(list.get(i));
        return tail;
    }

    private static String preamble(String provider) {
        return OPENAI.equals(provider) || ANTHROPIC.equals(provider) ? "Let me check." : "";
    }

    private static JSONObject contextTool(String provider, JSONObject body) throws Exception {
        JSONArray tools = body.optJSONArray("tools");
        for (int i = 0; tools != null && i < tools.length(); i++) {
            JSONObject tool = tools.getJSONObject(i);
            JSONObject named = COMPATIBLE.equals(provider) ? tool.optJSONObject("function") : tool;
            if (named != null && TOOL.equals(named.optString("name"))) return tool;
        }
        return null;
    }

    private static boolean hasWebSearch(JSONObject body) throws Exception {
        JSONArray tools = body.optJSONArray("tools");
        for (int i = 0; tools != null && i < tools.length(); i++) {
            if ("web_search".equals(tools.getJSONObject(i).optString("type"))) return true;
        }
        return false;
    }

    private static String instructionsOf(String provider, JSONObject body) throws Exception {
        if (ANTHROPIC.equals(provider)) return body.getString("system");
        if (GEMINI.equals(provider)) return body.getString("system_instruction");
        if (COMPATIBLE.equals(provider)) {
            return body.getJSONArray("messages").getJSONObject(0).getString("content");
        }
        return body.getString("instructions");
    }

    private static String lastUserText(String provider, JSONObject body) throws Exception {
        JSONArray list = ANTHROPIC.equals(provider) || COMPATIBLE.equals(provider)
                ? body.getJSONArray("messages") : body.getJSONArray("input");
        JSONObject last = list.getJSONObject(list.length() - 1);
        if (GEMINI.equals(provider)) {
            assertEquals("user_input", last.getString("type"));
            return last.getJSONArray("content").getJSONObject(0).getString("text");
        }
        assertEquals("user", last.getString("role"));
        return last.getString("content");
    }

    private static JSONObject firstRequest(String provider) throws Exception {
        Provider fake = new Provider(provider, false, (body, n) -> fixture(provider).get("answer"));
        GenAiRuntime.runTurn(config(provider), question(), new JSONObject(), TASK, false,
                null, null, true, null, fake, new Fetcher());
        return fake.requests.get(0);
    }

    private static GenAiConfig config(String provider) {
        return config(provider, false);
    }

    private static GenAiConfig config(String provider, boolean geminiGrounding) {
        String baseUrl = ANTHROPIC.equals(provider) ? "https://api.z.ai/api/anthropic"
                : COMPATIBLE.equals(provider) ? "https://llm.example.com/v1" : "";
        return new GenAiConfig(true, provider, baseUrl, "model-" + MODELS.incrementAndGet(),
                "", "test-key", 1024, GenAiConfig.INSIGHT_SCHEDULE_OFF,
                GenAiConfig.DEFAULT_INSIGHT_HOUR, GenAiConfig.DEFAULT_INSIGHT_MINUTE,
                GenAiConfig.DEFAULT_INSIGHT_DAY, GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", null, "", CloudVoiceSettings.EMPTY,
                geminiGrounding);
    }

    private static boolean hasGoogleSearch(JSONObject body) throws Exception {
        JSONArray tools = body.optJSONArray("tools");
        for (int i = 0; tools != null && i < tools.length(); i++) {
            if ("google_search".equals(tools.getJSONObject(i).optString("type"))) return true;
        }
        return false;
    }

    private static JSONArray question() throws Exception {
        return new JSONArray().put(new JSONObject().put("role", "user")
                .put("content", "what's my battery %?"));
    }

    private static GenAiRuntime.GenAiException refusal(int status) {
        return new GenAiRuntime.GenAiException(status, "provider_error",
                "tools are not supported for this model");
    }

    private static JSONObject fixture(String provider) throws Exception {
        String name = COMPATIBLE.equals(provider) ? "compatible" : provider;
        try (InputStream in = GenAiRuntimeContextToolTest.class
                .getResourceAsStream("/genai/context-tool/" + name + ".json")) {
            assertNotNull(name, in);
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /** JSON with sorted keys, so equal content compares equal whatever the insertion order. */
    private static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            StringBuilder out = new StringBuilder("{");
            TreeSet<String> keys = new TreeSet<>();
            Iterator<String> names = object.keys();
            while (names.hasNext()) keys.add(names.next());
            for (String key : keys) {
                if (out.length() > 1) out.append(',');
                out.append(JSONObject.quote(key)).append(':').append(canonical(object.get(key)));
            }
            return out.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < array.length(); i++) {
                if (i > 0) out.append(',');
                out.append(canonical(array.get(i)));
            }
            return out.append(']').toString();
        }
        return value instanceof String ? JSONObject.quote((String) value) : String.valueOf(value);
    }

    private interface Reply {
        /** A response object, a stream's events, or a refusal to throw; {@code n} counts from 1. */
        Object to(JSONObject body, int n) throws Exception;
    }

    /** A provider that records every request and answers from a script. */
    private static final class Provider implements GenAiRuntime.Exchange {
        final String provider;
        final boolean stream;
        final Reply reply;
        final List<JSONObject> requests = new ArrayList<>();
        final List<String> deltas = new ArrayList<>();
        final StringBuilder streamed = new StringBuilder();

        Provider(String provider, boolean stream, Reply reply) {
            this.provider = provider;
            this.stream = stream;
            this.reply = reply;
        }

        @Override
        public GenAiRuntime.Round send(GenAiRuntime.ProviderRequest request, int round)
                throws GenAiRuntime.GenAiException {
            try {
                JSONObject body = new JSONObject(request.body.toString());
                requests.add(body);
                assertEquals(stream, body.getBoolean("stream"));
                Object answer = reply.to(body, requests.size());
                if (answer instanceof GenAiRuntime.GenAiException) {
                    throw (GenAiRuntime.GenAiException) answer;
                }
                // A fresh copy, as a real response is parsed anew each time.
                return stream ? stream(new JSONArray(answer.toString()), round)
                        : GenAiRuntime.parseRound(provider, new JSONObject(answer.toString()), round);
            } catch (GenAiRuntime.GenAiException e) {
                throw e;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        /** The same reading {@code GenAiRuntime.stream} does on a provider's event stream. */
        GenAiRuntime.Round stream(JSONArray events, int round) throws Exception {
            StringBuilder sse = new StringBuilder();
            for (int i = 0; i < events.length(); i++) {
                Object event = events.get(i);
                if (event instanceof JSONObject) {
                    JSONObject object = (JSONObject) event;
                    String name = object.optString("type", object.optString("event_type", ""));
                    if (!name.isEmpty()) sse.append("event: ").append(name).append('\n');
                }
                sse.append("data: ").append(event).append("\n\n");
            }
            GenAiRuntime.StreamState state = new GenAiRuntime.StreamState(
                    provider, streamed.length() > 0 ? "\n\n" : "");
            GenAiRuntime.readEventStream(new okio.Buffer().writeUtf8(sse.toString()), provider,
                    new GenAiRuntime.Cancellation(), delta -> {
                        streamed.append(delta);
                        deltas.add(delta);
                    }, state);
            return state.round(round);
        }
    }

    /** Stands in for GenAiContext.realtimeToolResult, which reads the car. */
    private static final class Fetcher implements GenAiRuntime.ContextFetcher {
        final List<JSONObject> asked = new ArrayList<>();

        @Override
        public JSONObject fetch(JSONObject arguments) {
            asked.add(arguments);
            try {
                return new JSONObject().put("mode", arguments.optString("mode"))
                        .put("capturedAtMs", 1L)
                        .put("data", new JSONObject().put("vehicle", new JSONObject()
                                .put("battery", new JSONObject().put("socPercent", 81))));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }
}
