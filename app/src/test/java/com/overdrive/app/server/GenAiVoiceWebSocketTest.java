package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class GenAiVoiceWebSocketTest {

    @Test
    public void providerSetupsUseNativeAudioWithoutInputTranscription() throws Exception {
        JSONObject openAi = GenAiVoiceWebSocket.openAiSetup(
                "gpt-realtime-2.1", "grounded");
        JSONObject session = openAi.getJSONObject("session");
        assertEquals("audio",
                session.getJSONArray("output_modalities").getString(0));
        assertEquals(24_000, session.getJSONObject("audio")
                .getJSONObject("input")
                .getJSONObject("format")
                .getInt("rate"));
        assertEquals("semantic_vad", session.getJSONObject("audio")
                .getJSONObject("input")
                .getJSONObject("turn_detection")
                .getString("type"));
        assertEquals("propose_overdrive_action",
                session.getJSONArray("tools")
                        .getJSONObject(0).getString("name"));
        assertEquals("get_overdrive_context",
                session.getJSONArray("tools")
                        .getJSONObject(1).getString("name"));
        assertFalse(openAi.toString().contains("transcription"));

        JSONObject gemini = GenAiVoiceWebSocket.geminiSetup(
                "gemini-3.1-flash-live-preview", "grounded");
        JSONObject setup = gemini.getJSONObject("setup");
        assertEquals("models/gemini-3.1-flash-live-preview",
                setup.getString("model"));
        assertTrue(setup.has("outputAudioTranscription"));
        // Near-field (the Assistant page) keeps the server's default VAD and no input transcript.
        assertFalse(setup.has("inputAudioTranscription"));
        assertFalse(setup.has("realtimeInputConfig"));
        assertEquals("{\"realtimeInput\":{\"audioStreamEnd\":true}}",
                GenAiVoiceWebSocket.geminiAudioStreamEnd().toString());
        assertEquals("propose_overdrive_action",
                setup.getJSONArray("tools").getJSONObject(0)
                        .getJSONArray("functionDeclarations")
                        .getJSONObject(0).getString("name"));
        assertEquals("get_overdrive_context",
                setup.getJSONArray("tools").getJSONObject(0)
                        .getJSONArray("functionDeclarations")
                        .getJSONObject(1).getString("name"));
    }

    @Test
    public void farFieldSetupsAddTheTypedCommandToolAsThirdTool() throws Exception {
        JSONObject openAi = GenAiVoiceWebSocket.openAiSetup(
                "gpt-realtime-2.1", "grounded", true);
        JSONArray openAiTools = openAi.getJSONObject("session")
                .getJSONArray("tools");
        // The fourth is search_web, which every OpenAI session gets.
        assertEquals(4, openAiTools.length());
        assertEquals("propose_overdrive_action",
                openAiTools.getJSONObject(0).getString("name"));
        assertEquals("get_overdrive_context",
                openAiTools.getJSONObject(1).getString("name"));
        assertEquals("run_overdrive_command",
                openAiTools.getJSONObject(2).getString("name"));
        assertFalse(openAi.toString().contains("transcription"));
        JSONObject gemini = GenAiVoiceWebSocket.geminiSetup(
                "gemini-3.1-flash-live-preview", "grounded", true);
        JSONArray declarations = gemini.getJSONObject("setup")
                .getJSONArray("tools").getJSONObject(0)
                .getJSONArray("functionDeclarations");
        assertEquals(3, declarations.length());
        assertEquals("propose_overdrive_action",
                declarations.getJSONObject(0).getString("name"));
        assertEquals("get_overdrive_context",
                declarations.getJSONObject(1).getString("name"));
        assertEquals("run_overdrive_command",
                declarations.getJSONObject(2).getString("name"));
        assertFalse(declarations.toString().contains("transcription"));
    }

    @Test
    public void nearFieldSetupsKeepExactlyTheTwoPageTools() throws Exception {
        for (JSONObject openAi : new JSONObject[] {
                GenAiVoiceWebSocket.openAiSetup("gpt-realtime-2.1", "grounded"),
                GenAiVoiceWebSocket.openAiSetup("gpt-realtime-2.1", "grounded", false)}) {
            JSONArray tools = openAi.getJSONObject("session").getJSONArray("tools");
            // The read-only search_web is the only addition; never the typed command tool.
            assertEquals(3, tools.length());
            assertEquals("propose_overdrive_action",
                    tools.getJSONObject(0).getString("name"));
            assertEquals("get_overdrive_context",
                    tools.getJSONObject(1).getString("name"));
            assertEquals("search_web", tools.getJSONObject(2).getString("name"));
        }
        for (JSONObject gemini : new JSONObject[] {
                GenAiVoiceWebSocket.geminiSetup("gemini-3.1-flash-live-preview", "grounded"),
                GenAiVoiceWebSocket.geminiSetup("gemini-3.1-flash-live-preview", "grounded", false)}) {
            JSONArray declarations = gemini.getJSONObject("setup")
                    .getJSONArray("tools").getJSONObject(0)
                    .getJSONArray("functionDeclarations");
            assertEquals(2, declarations.length());
            assertEquals("propose_overdrive_action",
                    declarations.getJSONObject(0).getString("name"));
            assertEquals("get_overdrive_context",
                    declarations.getJSONObject(1).getString("name"));
        }
    }

    @Test
    public void approvedVoiceContextIsStrictlyBounded() throws Exception {
        StringBuilder large = new StringBuilder();
        for (int i = 0; i < 60_000; i++) large.append('x');

        String bounded = GenAiVoiceWebSocket.boundedToolOutput(
                new JSONObject().put("data", large.toString()));

        assertTrue(bounded.length() <= 48_000);
        assertTrue(new JSONObject(bounded).optBoolean("truncated"));
    }

    @Test
    public void defaultSetupsSendTheProviderDefaultVoice() throws Exception {
        JSONObject openAi = GenAiVoiceWebSocket.openAiSetup(
                "gpt-realtime-2.1", "grounded");
        assertEquals("marin", openAi.getJSONObject("session")
                .getJSONObject("audio").getJSONObject("output")
                .getString("voice"));

        JSONObject gemini = GenAiVoiceWebSocket.geminiSetup(
                "gemini-3.1-flash-live-preview", "grounded");
        assertEquals("Kore", gemini.getJSONObject("setup")
                .getJSONObject("generationConfig")
                .getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName"));
    }

    @Test
    public void chosenVoiceIsSentWithAnOtherwiseIdenticalPayload() throws Exception {
        for (boolean farField : new boolean[] { false, true }) {
            JSONObject openAiDefault = GenAiVoiceWebSocket.openAiSetup(
                    "gpt-realtime-2.1", "grounded", farField);
            JSONObject openAiChosen = GenAiVoiceWebSocket.openAiSetup(
                    "gpt-realtime-2.1", "grounded", farField, "cedar");
            assertEquals("cedar", openAiChosen.getJSONObject("session")
                    .getJSONObject("audio").getJSONObject("output")
                    .getString("voice"));
            assertEquals(openAiDefault.toString().replace("marin", "cedar"),
                    openAiChosen.toString());

            JSONObject geminiDefault = GenAiVoiceWebSocket.geminiSetup(
                    "gemini-3.1-flash-live-preview", "grounded", farField);
            JSONObject geminiChosen = GenAiVoiceWebSocket.geminiSetup(
                    "gemini-3.1-flash-live-preview", "grounded", farField,
                    false, false, "Puck");
            assertEquals("Puck", geminiChosen.getJSONObject("setup")
                    .getJSONObject("generationConfig")
                    .getJSONObject("speechConfig")
                    .getJSONObject("voiceConfig")
                    .getJSONObject("prebuiltVoiceConfig")
                    .getString("voiceName"));
            assertEquals(geminiDefault.toString().replace("Kore", "Puck"),
                    geminiChosen.toString());
        }
    }

    @Test
    public void providerSessionsUseTheSavedVoice() throws Exception {
        String source = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiVoiceWebSocket.java");
        int start = source.indexOf(
                "public void onOpen(WebSocket webSocket, Response response)");
        assertTrue(start >= 0);
        int end = source.indexOf("webSocket.send(setup.toString())", start);
        assertTrue(end > start);
        String block = source.substring(start, end).replaceAll("\\s+", "");
        assertTrue(block.contains(
                "briefingSetup(openAi,modelThisAttempt,instructions,briefing,config.realtimeVoiceOrDefault())"));
        assertTrue(block.contains(
                "openAiSetup(modelThisAttempt,instructions,farField,config.realtimeVoiceOrDefault())"));
        assertTrue(block.contains(
                "geminiSetup(modelThisAttempt,instructions,farField,searchThisAttempt,searchFunctionThisAttempt,config.realtimeVoiceOrDefault())"));
    }

    @Test
    public void onlyCarCommandsWithIdsRunSeveralInOneTurn() throws Exception {
        assertFalse("one call keeps its own path", GenAiVoiceWebSocket.severalCommands(calls(1)));
        assertTrue(GenAiVoiceWebSocket.severalCommands(calls(2)));
        assertTrue(GenAiVoiceWebSocket.severalCommands(calls(GenAiVoiceWebSocket.MAX_COMMANDS_PER_TURN)));
        assertFalse(GenAiVoiceWebSocket.severalCommands(calls(GenAiVoiceWebSocket.MAX_COMMANDS_PER_TURN + 1)));
        assertFalse("another tool among them", GenAiVoiceWebSocket.severalCommands(
                calls(2).put(new JSONObject().put("name", "search_web").put("id", "s"))));
        assertFalse("a call without an id cannot be answered", GenAiVoiceWebSocket.severalCommands(
                calls(1).put(new JSONObject().put("name", "run_overdrive_command"))));
        assertFalse(GenAiVoiceWebSocket.severalCommands(calls(1).put(JSONObject.NULL)));
    }

    @Test
    public void severalCommandsRunOnlyHandsFreeAndNeverInABriefing() throws Exception {
        String source = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiVoiceWebSocket.java");
        int handler = source.indexOf("private boolean handleGeminiToolCalls(");
        int several = source.indexOf(
                "if (farField && briefing == null && severalCommands(calls))", handler);
        assertTrue(handler >= 0 && several > handler);
        assertTrue("ahead of the one-tool-at-a-time answers",
                several < source.indexOf("Request one tool at a time.", handler));
        assertTrue("one thread keeps the driver's order", source.contains(
                "private final ExecutorService commands = Executors.newSingleThreadExecutor("));
        assertTrue("one the driver spoke over does not run once its turn comes", source.contains(
                "commands.submit(() -> withdrawnCommands.remove(callId) ? null"));
    }

    private static JSONArray calls(int count) throws Exception {
        JSONArray calls = new JSONArray();
        for (int i = 0; i < count; i++) {
            calls.put(new JSONObject().put("name", "run_overdrive_command").put("id", "c" + i));
        }
        return calls;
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
