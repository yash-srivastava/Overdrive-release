package com.overdrive.app.server;

import com.overdrive.app.genai.GenAiWebSearch;
import com.overdrive.app.server.WebSocketFrames.Frame;
import com.overdrive.app.server.WebSocketFrames.IdleReadTimeout;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The session loop and the event mapping, with scripted frames and a clock the test moves; no
 * socket and no network.
 */
public class CloudVoiceWebSocketTest {

    // ── the events ──────────────────────────────────────────────────────────────

    @Test
    public void aNormalTurnWithTwoChunks() throws Exception {
        Recording recording = new Recording();
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.speechStarted();
        events.thinking("speech_stopped");
        events.heard("hi");
        events.replied("ok", false);
        events.audio(new byte[] {1, 2, 3, 4});
        events.audio(new byte[] {5, 6, 7, 8});
        events.listening();
        assertEquals(1, events.turns());
        assertEquals(Arrays.asList(
                "json:{\"type\":\"user_speech_start\"}",
                "json:{\"type\":\"user_speech_end\"}",
                "json:{\"reason\":\"speech_stopped\",\"state\":\"thinking\",\"type\":\"state\"}",
                "json:{\"done\":true,\"text\":\"hi\",\"type\":\"input_transcript\"}",
                "json:{\"text\":\"ok\",\"type\":\"transcript_done\"}",
                "json:{\"contentIndex\":0,\"itemId\":\"cloud-1\",\"type\":\"audio_item\"}",
                "json:{\"state\":\"speaking\",\"type\":\"state\"}",
                "audio:4",
                "audio:4",
                "json:{\"state\":\"listening\",\"type\":\"state\"}"),
                recording.sequence());
    }

    @Test
    public void aSecondReplyGetsTheNextItemId() throws Exception {
        Recording recording = new Recording();
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.replied("one", false);
        events.audio(new byte[] {1, 2});
        events.listening();
        events.replied("two", false);
        events.audio(new byte[] {3, 4});
        events.listening();
        assertEquals(Arrays.asList(
                "json:{\"text\":\"one\",\"type\":\"transcript_done\"}",
                "json:{\"contentIndex\":0,\"itemId\":\"cloud-1\",\"type\":\"audio_item\"}",
                "json:{\"state\":\"speaking\",\"type\":\"state\"}",
                "audio:2",
                "json:{\"state\":\"listening\",\"type\":\"state\"}",
                "json:{\"text\":\"two\",\"type\":\"transcript_done\"}",
                "json:{\"contentIndex\":0,\"itemId\":\"cloud-2\",\"type\":\"audio_item\"}",
                "json:{\"state\":\"speaking\",\"type\":\"state\"}",
                "audio:2",
                "json:{\"state\":\"listening\",\"type\":\"state\"}"),
                recording.sequence());
    }

    @Test
    public void aNotHeardTurnGivesOneListeningWithNoSpeech() throws Exception {
        Recording recording = new Recording();
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.notHeard();
        events.listening();
        events.listening();
        assertEquals(Arrays.asList(
                "json:{\"reason\":\"no_speech\",\"state\":\"listening\",\"type\":\"state\"}",
                "json:{\"state\":\"listening\",\"type\":\"state\"}"),
                recording.sequence());
    }

    @Test
    public void jobDoneOnlyWhenTrue() throws Exception {
        Recording recording = new Recording();
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.replied("a", false);
        events.replied("b", true);
        assertEquals(Arrays.asList(
                "json:{\"text\":\"a\",\"type\":\"transcript_done\"}",
                "json:{\"jobDone\":true,\"text\":\"b\",\"type\":\"transcript_done\"}"),
                recording.sequence());
    }

    @Test
    public void nothingIsSentAfterFailed() throws Exception {
        Recording recording = new Recording();
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.failed("provider_error", "The AI provider failed");
        events.replied("late", false);
        events.audio(new byte[] {1, 2});
        events.listening();
        assertEquals(Arrays.asList("fail:provider_error:The AI provider failed"),
                recording.sequence());
    }

    @Test
    public void anIOExceptionReachesBrokenOnceAndNothingIsSentAfter() throws Exception {
        Recording recording = new Recording();
        recording.jsonFails = true;
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.speechStarted();
        events.heard("late");
        events.audio(new byte[] {1, 2});
        assertEquals(Arrays.asList("broken"), recording.sequence());
        assertEquals(1, recording.brokenCount);
    }

    @Test
    public void speechUnavailable() throws Exception {
        Recording recording = new Recording();
        CloudVoiceWebSocket.Events events = new CloudVoiceWebSocket.Events(recording);
        events.speechUnavailable("provider_error");
        assertEquals("json:{\"code\":\"provider_error\",\"type\":\"speech_unavailable\"}",
                recording.sequence().get(0));
        assertEquals(1, recording.sequence().size());
    }

    // ── the loop ────────────────────────────────────────────────────────────────

    @Test
    public void audioAndEndOfSpeechReachTheVoice() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(0x2, new byte[] {1, 2, 3, 4}, 1000L);
        frames.add(text("{\"type\":\"audio_stream_end\"}"), 1000L);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
        assertEquals(1, voice.accepted.size());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, voice.accepted.get(0));
        assertEquals(1, voice.endOfSpeechCount);
    }

    @Test
    public void oddAndEmptyBinaryFramesDoNotReachTheVoice() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(0x2, new byte[] {1, 2, 3}, 1000L);
        frames.add(0x2, new byte[0], 1000L);
        frames.add(0x2, new byte[] {9, 8}, 1000L);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
        assertEquals(1, voice.accepted.size());
        assertArrayEquals(new byte[] {9, 8}, voice.accepted.get(0));
    }

    @Test
    public void aPingGetsAPong() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(0x9, "ping".getBytes(StandardCharsets.UTF_8), 1000L);
        frames.add(0x8, new byte[0], 0L);
        List<byte[]> pongs = new ArrayList<>();
        assertEquals("Voice session closed", pumpPong(voice, frames, new boolean[1], pongs));
        assertEquals(1, pongs.size());
        assertArrayEquals("ping".getBytes(StandardCharsets.UTF_8), pongs.get(0));
    }

    @Test
    public void aStopFrameStopsTheLoop() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(text("{\"type\":\"stop\"}"), 1000L);
        assertEquals("Stopped by user", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void aCloseFrameStopsTheLoop() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(0x8, new byte[0], 1000L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void aNullFrameStopsTheLoop() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(null, 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void badJsonIsIgnored() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(text("not json"), 1000L);
        frames.add(0x8, new byte[0], 1000L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
        assertEquals(0, voice.accepted.size());
        assertEquals(0, voice.endOfSpeechCount);
    }

    @Test
    public void theTenMinuteLimit() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(CloudVoiceWebSocket.MAX_SESSION_MS);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("10 minute voice limit reached", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void theTwoMinuteLimit() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session became inactive", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void noInactivityWhileBusy() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        voice.busy = true;
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void audioKeepsTheSessionActive() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS - 1000);
        frames.add(0x2, new byte[] {1, 2}, 500);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS - 1000);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
        assertEquals(1, voice.accepted.size());
    }

    @Test
    public void textDoesNotKeepTheSessionActive() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS - 1000);
        frames.add(text("not json"), 500);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS - 1000);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session became inactive", pump(voice, frames, new boolean[1]));
        assertEquals(0, voice.accepted.size());
    }

    @Test
    public void justBeforeTheLimits() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(CloudVoiceWebSocket.AUDIO_IDLE_MS - 1);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void anIdleReadGoesOn() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.addIdle(1000L);
        frames.add(0x8, new byte[0], 0L);
        assertEquals("Voice session closed", pump(voice, frames, new boolean[1]));
    }

    @Test
    public void stoppedGivesNull() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        long[] clock = new long[1];
        FrameQueue frames = new FrameQueue(clock);
        frames.add(0x8, new byte[0], 0L);
        assertNull(pump(voice, frames, new boolean[] {true}));
    }

    @Test
    public void aStopThenNullGivesNull() throws Exception {
        VoiceRecorder voice = new VoiceRecorder();
        boolean[] stopped = {false};
        int[] calls = {0};
        CloudVoiceWebSocket.FrameSource source = () -> {
            if (calls[0]++ == 0) stopped[0] = true;
            return null;
        };
        assertNull(pump(voice, source, stopped, new long[1]));
    }

    // ── the routing ─────────────────────────────────────────────────────────────

    @Test
    public void handles() {
        assertTrue(CloudVoiceWebSocket.handles(true, "far", null));
        assertTrue(CloudVoiceWebSocket.handles(true, "far", " "));
        assertFalse(CloudVoiceWebSocket.handles(true, "near", null));
        assertFalse(CloudVoiceWebSocket.handles(true, null, null));
        assertFalse(CloudVoiceWebSocket.handles(true, "far", "x"));
        assertFalse(CloudVoiceWebSocket.handles(false, "far", null));
    }

    @Test
    public void theSessionOpensWithoutAListeningState() throws Exception {
        String source = readSource("src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java",
                "app/src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java");
        int live = source.indexOf(".put(\"type\", \"live\")");
        int pump = source.indexOf("String reason = pump(");
        assertTrue("live message not found in the source", live >= 0);
        assertTrue("pump call not found in the source", pump >= 0);
        String opening = source.substring(live, pump);
        assertFalse("the session must not send a listening state right after live: " + opening,
                opening.contains("\"listening\""));
    }

    @Test
    public void repliesUseOneFormOnly() throws Exception {
        String source = readSource("src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java",
                "app/src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java");
        int note = source.indexOf("CLOUD_NOTE =");
        int active = source.indexOf("ACTIVE =");
        int rule = source.indexOf("Never give two forms of a word side by side");
        assertTrue("CLOUD_NOTE not found in the source", note >= 0);
        assertTrue("one-form rule not in CLOUD_NOTE", rule > note);
        assertTrue("one-form rule after CLOUD_NOTE", rule < active);
    }

    @Test
    public void theCloudNoteOffersTheWeatherAndKeepsTheSharingSwitches() throws Exception {
        String source = readSource("src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java",
                "app/src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java");
        int note = source.indexOf("CLOUD_NOTE =");
        int active = source.indexOf("ACTIVE =");
        assertTrue("CLOUD_NOTE not found in the source", note >= 0);
        assertTrue("the note must name the context tool",
                source.indexOf("GenAiContext.REALTIME_TOOL_NAME", note) > note
                        && source.indexOf("GenAiContext.REALTIME_TOOL_NAME", note) < active);
        assertTrue("the note must name the weather mode",
                source.indexOf("GenAiContext.WEATHER", note) > note);
        int tools = source.indexOf("static String toolsNote(");
        assertTrue("the limits moved into toolsNote", tools > note);
        assertTrue("the limits must still say there is no web search",
                source.indexOf("no web search", tools) > tools);
        assertTrue("the limits must say there is no vehicle data tool, not no vehicle data",
                source.indexOf("no other vehicle data tool", tools) > tools);
        int create = source.indexOf("conversation = CloudVoiceConversation.create(");
        assertTrue("the create call not found", create > 0);
        int createEnd = source.indexOf("events);", create);
        int vehicleSwitch = source.indexOf("voice.shareVehicleState,", create);
        int locationSwitch = source.indexOf("voice.shareLocationWithAi,", create);
        assertTrue("voice.shareVehicleState must reach create",
                vehicleSwitch > create && vehicleSwitch < createEnd);
        assertTrue("voice.shareLocationWithAi must reach create",
                locationSwitch > vehicleSwitch && locationSwitch < createEnd);
    }

    @Test
    public void withoutASearchTheToolsNoteSaysThereIsNone() {
        String note = CloudVoiceWebSocket.toolsNote(false);
        assertTrue(note.contains("no web search"));
        assertFalse(note.contains(GenAiWebSearch.TOOL_NAME));
        assertTrue(note.contains("no other vehicle data tool"));
    }

    @Test
    public void withASearchTheToolsNoteSaysHowToUseIt() {
        String note = CloudVoiceWebSocket.toolsNote(true);
        assertTrue(note.contains(GenAiWebSearch.TOOL_NAME));
        assertFalse(note.contains("no web search"));
        assertTrue(note.contains("no other vehicle data tool"));
    }

    @Test
    public void speaksAsNotePicksTheGenderWording() {
        String male = CloudVoiceWebSocket.speaksAsNote("male");
        assertTrue(male.contains("male assistant"));
        assertTrue(male.contains("a man uses"));
        String female = CloudVoiceWebSocket.speaksAsNote("female");
        assertTrue(female.contains("female assistant"));
        assertTrue(female.contains("a woman uses"));
        for (String value : new String[] {"unspecified", "", null}) {
            String note = CloudVoiceWebSocket.speaksAsNote(value);
            assertTrue(note.contains("no gender was chosen"));
        }
    }

    @Test
    public void theSpeaksAsNoteFollowsTheCloudNote() throws Exception {
        String source = readSource("src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java",
                "app/src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java");
        int build = source.indexOf("String instructions =");
        int note = source.indexOf("+ CLOUD_NOTE", build);
        int speaksAs = source.indexOf("speaksAsNote(voice.speaksAs)", build);
        assertTrue("instructions build not found", build >= 0);
        assertTrue("CLOUD_NOTE not in the instructions", note > build);
        assertTrue("speaksAsNote not after CLOUD_NOTE", speaksAs > note);
        // The gender rule moved out of CLOUD_NOTE into the speaksAs note.
        assertFalse("CLOUD_NOTE still forces the masculine form", source.contains("the masculine one"));
    }

    @Test
    public void repliesAreAsLongAsTheQuestionNeeds() throws Exception {
        String source = readSource("src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java",
                "app/src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java");
        assertTrue("the reply-length note is missing",
                source.contains("LENGTH OF REPLIES in this session"));
        int build = source.indexOf("String instructions =");
        int note = source.indexOf("+ CLOUD_NOTE", build);
        int length = source.indexOf("+ REPLY_LENGTH_NOTE", build);
        int snapshot = source.indexOf("+ snapshot", build);
        assertTrue("instructions build not found", build >= 0);
        assertTrue("CLOUD_NOTE not in the instructions", note > build);
        assertTrue("reply-length note not after CLOUD_NOTE", length > note);
        assertTrue("reply-length note not before the snapshot", snapshot > length);
    }

    @Test
    public void theSpokenTurnRulesAreInTheInstructions() throws Exception {
        String source = readSource("src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java",
                "app/src/main/java/com/overdrive/app/server/CloudVoiceWebSocket.java");
        assertTrue(source.contains("NUMBERS: write every number"));
        assertTrue(source.contains("STRAY WORDS:"));
        assertTrue(source.contains("ENDING: when the driver is clearly finished"));
        int build = source.indexOf("String instructions =");
        int length = source.indexOf("+ REPLY_LENGTH_NOTE", build);
        int spoken = source.indexOf("+ SPOKEN_TURN_NOTE", build);
        int snapshot = source.indexOf("+ snapshot", build);
        assertTrue("spoken-turn note after the reply-length note", spoken > length);
        assertTrue("spoken-turn note before the snapshot", snapshot > spoken);
        // The tool name in the note is the one VoiceChat declares.
        String voiceChat = readSource("src/main/java/com/overdrive/app/genai/voice/VoiceChat.java",
                "app/src/main/java/com/overdrive/app/genai/voice/VoiceChat.java");
        assertTrue(voiceChat.contains("END_TOOL_NAME = \"end_conversation\""));
        assertTrue(source.contains("end_conversation"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    /** One scripted inbound frame; the clock moves by {@code advanceMs} when it is read. */
    private static final class ScriptedFrame {
        final Frame frame;
        final long advanceMs;
        final boolean idle;

        ScriptedFrame(Frame frame, long advanceMs, boolean idle) {
            this.frame = frame;
            this.advanceMs = advanceMs;
            this.idle = idle;
        }
    }

    /**
     * A scripted {@link CloudVoiceWebSocket.FrameSource}; each read moves the clock and an idle
     * entry reads as {@link IdleReadTimeout}.
     */
    private static final class FrameQueue implements CloudVoiceWebSocket.FrameSource {
        private final long[] clock;
        private final List<ScriptedFrame> scripted = new ArrayList<>();

        FrameQueue(long[] clock) {
            this.clock = clock;
        }

        long[] clock() {
            return clock;
        }

        void add(int opcode, byte[] payload, long advanceMs) {
            scripted.add(new ScriptedFrame(new Frame(opcode, payload), advanceMs, false));
        }

        void add(Frame frame, long advanceMs) {
            scripted.add(new ScriptedFrame(frame, advanceMs, false));
        }

        void addIdle(long advanceMs) {
            scripted.add(new ScriptedFrame(null, advanceMs, true));
        }

        @Override
        public Frame next() throws IOException {
            if (scripted.isEmpty()) throw new IdleReadTimeout();
            ScriptedFrame next = scripted.remove(0);
            clock[0] += next.advanceMs;
            if (next.idle) throw new IdleReadTimeout();
            return next.frame;
        }
    }

    /** The conversation's input side, as the loop sees it; records what it is told. */
    private static final class VoiceRecorder implements CloudVoiceWebSocket.Voice {
        final List<byte[]> accepted = new ArrayList<>();
        int endOfSpeechCount;
        boolean busy;

        @Override
        public void accept(byte[] pcm) {
            accepted.add(pcm);
        }

        @Override
        public void endOfSpeech() {
            endOfSpeechCount++;
        }

        @Override
        public boolean busy() {
            return busy;
        }
    }

    /** The sink the events write to; records every message and audio chunk in order. */
    private static final class Recording implements CloudVoiceWebSocket.Sink {
        final List<String> sequence = new ArrayList<>();
        int brokenCount;
        boolean jsonFails;

        @Override
        public void json(JSONObject message) throws IOException {
            if (jsonFails) throw new IOException("write failed");
            sequence.add("json:" + stableString(message));
        }

        @Override
        public void audio(byte[] pcm) {
            sequence.add("audio:" + pcm.length);
        }

        @Override
        public void fail(String code, String userMessage) {
            sequence.add("fail:" + code + ":" + userMessage);
        }

        @Override
        public void broken(IOException error) {
            brokenCount++;
            sequence.add("broken");
        }

        List<String> sequence() {
            return sequence;
        }
    }

    /** A stable string for a message; the key order of {@code toString()} is not guaranteed. */
    private static String stableString(JSONObject message) {
        List<String> keys = new ArrayList<>();
        for (java.util.Iterator<String> it = message.keys(); it.hasNext();) keys.add(it.next());
        Collections.sort(keys);
        StringBuilder out = new StringBuilder("{");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) out.append(',');
            String key = keys.get(i);
            out.append('"').append(key).append("\":");
            Object value = message.opt(key);
            if (value instanceof String) {
                out.append('"').append(value).append('"');
            } else {
                out.append(value);
            }
        }
        return out.append('}').toString();
    }

    private static Frame text(String payload) {
        return new Frame(0x1, payload.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Reads a project source file; the unit tests run with the working directory app/ or the
     * project root, so both spellings are tried.
     */
    private static String readSource(String fromApp, String fromRoot) throws Exception {
        for (String candidate : new String[] {fromApp, fromRoot}) {
            Path path = Paths.get(candidate);
            if (Files.exists(path)) {
                return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
            }
        }
        assertNotNull("neither source path exists: " + fromApp + " / " + fromRoot, null);
        throw new IllegalStateException("source not found: " + fromApp);
    }

    /** Runs the loop with a throwing-away pong; the scripted frames move the clock. */
    private static String pump(VoiceRecorder voice, FrameQueue frames, boolean[] stopped)
            throws Exception {
        return pump(voice, (CloudVoiceWebSocket.FrameSource) frames, stopped, frames.clock());
    }

    private static String pump(VoiceRecorder voice, CloudVoiceWebSocket.FrameSource frames,
            boolean[] stopped, long[] clock) throws Exception {
        return CloudVoiceWebSocket.pump(frames, voice, payload -> {
        }, () -> stopped[0], () -> clock[0]);
    }

    /** Runs the loop with a pong recorder; the scripted frames move the clock. */
    private static String pumpPong(VoiceRecorder voice, FrameQueue frames, boolean[] stopped,
            List<byte[]> pongs) throws Exception {
        return CloudVoiceWebSocket.pump(frames, voice, payload -> pongs.add(payload),
                () -> stopped[0], () -> frames.clock()[0]);
    }
}
