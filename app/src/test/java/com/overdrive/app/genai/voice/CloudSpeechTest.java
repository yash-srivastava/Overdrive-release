package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.genai.CloudVoiceSettings;
import com.overdrive.app.genai.GenAiRuntime;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import okio.Buffer;

public class CloudSpeechTest {

    private static final CloudVoiceSettings SETTINGS = settings();

    private static CloudVoiceSettings settings() {
        try {
            return CloudVoiceSettings.fromSection(
                    new JSONObject()
                            .put("sttModel", "stt-model")
                            .put("ttsModel", "tts-model")
                            .put("ttsVoice", "Nova"),
                    s -> s);
        } catch (JSONException e) {
            throw new AssertionError(e);
        }
    }

    private static CloudSpeech speech(FakeCalls calls, String language) {
        return new CloudSpeech(calls, SETTINGS, language);
    }

    @Test
    public void silenceSendsNothing() throws Exception {
        FakeCalls calls = new FakeCalls();
        short[] silent = new short[16_000]; // all zero
        assertEquals("", speech(calls, "en-GB").transcribe(silent, null));
        assertFalse("a silent turn must not reach the provider", calls.transcribeCalled);
    }

    @Test
    public void transcribeCleansTheTextAndSendsWav() throws Exception {
        FakeCalls calls = new FakeCalls();
        calls.transcribeReply = "{\"text\":\"  hello   world \"}".getBytes("UTF-8");
        assertEquals("hello world",
                speech(calls, "en-GB").transcribe(loud(), null));
        assertTrue(calls.transcribeCalled);
    }

    @Test
    public void transcribeMissingTextIsEmpty() throws Exception {
        FakeCalls calls = new FakeCalls();
        calls.transcribeReply = "{}".getBytes("UTF-8");
        assertEquals("", speech(calls, "en").transcribe(loud(), null));
    }

    @Test
    public void transcribeNonJsonIsAnError() throws Exception {
        FakeCalls calls = new FakeCalls();
        calls.transcribeReply = "not json".getBytes("UTF-8");
        try {
            speech(calls, "en").transcribe(loud(), null);
            fail("Expected a non-JSON reply to be an error");
        } catch (GenAiRuntime.GenAiException e) {
            assertEquals(503, e.status);
            assertEquals("stt_invalid_reply", e.code);
        }
    }

    @Test
    public void languageHintKeepsBareShortCodes() {
        assertEquals("en", CloudSpeech.languageHint("en-GB"));
        assertEquals("th", CloudSpeech.languageHint("th-TH"));
        assertEquals("zh", CloudSpeech.languageHint("zh_CN"));
        assertEquals("eng", CloudSpeech.languageHint("eng-US"));
        assertEquals("no", CloudSpeech.languageHint("nb"));
        assertEquals("no", CloudSpeech.languageHint("nn-NO"));
        assertEquals("", CloudSpeech.languageHint("thai"));
        assertEquals("", CloudSpeech.languageHint("t1"));
        assertEquals("", CloudSpeech.languageHint(null));
    }

    @Test
    public void cleanCollapsesWhitespaceAndTrims() {
        assertEquals("a b c", CloudSpeech.clean("  a \n\t b  c  "));
        assertEquals("", CloudSpeech.clean(null));
        assertEquals("", CloudSpeech.clean("   "));
    }

    @Test
    public void formCarriesFileModelAndOptionalLanguage() throws Exception {
        Buffer with = new Buffer();
        CloudSpeech.form(new byte[]{1}, "stt-model", "en-GB").writeTo(with);
        String body = with.readUtf8();
        assertTrue(body.contains("name=\"file\""));
        assertTrue(body.contains("filename=\"speech.wav\""));
        assertTrue(body.contains("audio/wav"));
        assertTrue(body.contains("name=\"model\""));
        assertTrue(body.contains("stt-model"));
        assertTrue(body.contains("response_format"));
        assertTrue(body.contains("name=\"language\""));

        Buffer without = new Buffer();
        CloudSpeech.form(new byte[]{1}, "stt-model", "thai").writeTo(without);
        assertFalse(without.readUtf8().contains("name=\"language\""));
    }

    @Test
    public void speechBodyCarriesModelInputVoiceAndFormat() throws Exception {
        JSONObject body = CloudSpeech.speechBody("tts-model", "hello", "Nova", "");
        assertEquals("tts-model", body.getString("model"));
        assertEquals("hello", body.getString("input"));
        assertEquals("Nova", body.getString("voice"));
        assertEquals("wav", body.getString("response_format"));
    }

    @Test
    public void blankOrNullInstructionsLeaveTheBodyUnchanged() throws Exception {
        String expected = new JSONObject()
                .put("model", "m")
                .put("input", "hi")
                .put("voice", "v")
                .put("response_format", "wav")
                .toString();
        JSONObject empty = CloudSpeech.speechBody("m", "hi", "v", "");
        assertEquals(expected, empty.toString());
        assertFalse(empty.has("instructions"));
        JSONObject nul = CloudSpeech.speechBody("m", "hi", "v", null);
        assertEquals(expected, nul.toString());
        assertFalse(nul.has("instructions"));
    }

    @Test
    public void instructionsAreCarriedWithTheOtherFourKeysUnchanged() throws Exception {
        JSONObject body = CloudSpeech.speechBody("m", "hi", "v", "calm and slow");
        assertEquals("calm and slow", body.getString("instructions"));
        assertEquals("m", body.getString("model"));
        assertEquals("hi", body.getString("input"));
        assertEquals("v", body.getString("voice"));
        assertEquals("wav", body.getString("response_format"));
        assertEquals(5, body.length());
    }

    @Test
    public void speakBlankReturnsEmptyWithoutARequest() throws Exception {
        FakeCalls calls = new FakeCalls();
        assertArrayEquals(new byte[0], speech(calls, "en").speak("   ", null));
        assertFalse(calls.speakCalled);
    }

    @Test
    public void speakResamples44100StereoTo24000Mono() throws Exception {
        FakeCalls calls = new FakeCalls();
        calls.speakReply = stereoWav(4_410, 44_100);
        byte[] pcm = speech(calls, "en").speak("hello", null);
        assertTrue(calls.speakCalled);
        // 4410 frames at 44100 Hz -> 2400 samples at 24000 Hz -> 4800 bytes of PCM16.
        assertEquals(2_400 * 2, pcm.length);
        assertEquals("tts-model", calls.speakBody.getString("model"));
        assertEquals("hello", calls.speakBody.getString("input"));
    }

    @Test
    public void speakKeepsToneAndLevelWhenResampling() throws Exception {
        FakeCalls calls = new FakeCalls();
        calls.speakReply = sineWav(4_800, 48_000, 1_000, 16_000);
        byte[] pcm = speech(calls, "en").speak("hello", null);
        assertTrue(calls.speakCalled);
        // 4800 frames at 48000 Hz -> 2400 samples at 24000 Hz -> 4800 bytes of PCM16.
        assertEquals(2_400 * 2, pcm.length);
        short[] samples = new short[2_400];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
        }
        int peak = 0;
        int crossings = 0;
        for (int i = 200; i < 2_200; i++) {
            int abs = Math.abs(samples[i]);
            if (abs > peak) peak = abs;
            if (samples[i - 1] < 0 && samples[i] >= 0) crossings++;
        }
        assertTrue("peak " + peak + " must stay near the 16000 amplitude",
                peak >= 15_000 && peak <= 17_000);
        // 1 kHz over 2000 samples at 24000 Hz is 83.3 periods.
        assertTrue("crossings " + crossings + " must be near 83.3 periods",
                crossings >= 82 && crossings <= 85);
    }

    @Test
    public void cutStopsAtASentenceEndWithinTheWindow() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4_005; i++) sb.append('a');
        sb.setCharAt(3_990, '.');
        String cut = CloudSpeech.cut(sb.toString());
        assertEquals(3_991, cut.length());
        assertEquals('.', cut.charAt(cut.length() - 1));
    }

    @Test
    public void cutStopsAtAFullWidthSentenceEnd() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4_005; i++) sb.append('a');
        sb.setCharAt(3_990, '\u3002'); // full-width period, near the limit
        String cut = CloudSpeech.cut(sb.toString());
        assertEquals(3_991, cut.length());
        assertEquals('\u3002', cut.charAt(cut.length() - 1));
    }

    @Test
    public void cutNeverSplitsASurrogatePair() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3_999; i++) sb.append('a');
        sb.appendCodePoint(0x1F600); // a pair at 3999..4000, straddling the 4000 limit
        sb.append('a');
        String cut = CloudSpeech.cut(sb.toString());
        assertEquals(3_999, cut.length());
        assertFalse(cut.contains("\uD83D"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private static short[] loud() {
        short[] pcm = new short[16_000];
        for (int i = 0; i < pcm.length; i++) pcm[i] = 10_000;
        return pcm;
    }

    /** A stereo WAV of a sine tone; the same sample in both channels. */
    private static byte[] sineWav(int frames, int rate, int freq, int amplitude) {
        short[] interleaved = new short[frames * 2];
        for (int f = 0; f < frames; f++) {
            short sample = (short) Math.round(amplitude * Math.sin(2 * Math.PI * freq * f / rate));
            interleaved[f * 2] = sample;
            interleaved[f * 2 + 1] = sample;
        }
        return stereoWav(interleaved, rate);
    }

    private static byte[] stereoWav(int frames, int rate) {
        short[] interleaved = new short[frames * 2];
        for (int i = 0; i < interleaved.length; i++) interleaved[i] = 1_000;
        return stereoWav(interleaved, rate);
    }

    private static byte[] stereoWav(short[] interleaved, int rate) {
        int dataLen = interleaved.length * 2;
        byte[] out = new byte[44 + dataLen];
        putAscii(out, 0, "RIFF");
        putU32(out, 4, 36L + dataLen);
        putAscii(out, 8, "WAVE");
        putAscii(out, 12, "fmt ");
        putU32(out, 16, 16L);
        putU16(out, 20, 1);
        putU16(out, 22, 2);
        putU32(out, 24, rate);
        putU32(out, 28, (long) rate * 4);
        putU16(out, 32, 4);
        putU16(out, 34, 16);
        putAscii(out, 36, "data");
        putU32(out, 40, dataLen);
        for (int i = 0; i < interleaved.length; i++) {
            out[44 + i * 2] = (byte) (interleaved[i] & 0xFF);
            out[44 + i * 2 + 1] = (byte) (interleaved[i] >> 8);
        }
        return out;
    }

    private static void putAscii(byte[] out, int off, String s) {
        for (int i = 0; i < s.length(); i++) out[off + i] = (byte) s.charAt(i);
    }

    private static void putU16(byte[] out, int off, int v) {
        out[off] = (byte) (v & 0xFF);
        out[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32(byte[] out, int off, long v) {
        out[off] = (byte) (v & 0xFF);
        out[off + 1] = (byte) ((v >>> 8) & 0xFF);
        out[off + 2] = (byte) ((v >>> 16) & 0xFF);
        out[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    /** A stand-in for the provider calls; records what it was asked to send. */
    private static final class FakeCalls implements CloudSpeech.Calls {
        boolean transcribeCalled;
        boolean speakCalled;
        JSONObject speakBody;
        byte[] transcribeReply = new byte[0];
        byte[] speakReply = new byte[0];

        @Override
        public byte[] transcribe(okhttp3.RequestBody body,
                GenAiRuntime.Cancellation c) {
            transcribeCalled = true;
            return transcribeReply;
        }

        @Override
        public byte[] speak(JSONObject body, GenAiRuntime.Cancellation c) {
            speakCalled = true;
            speakBody = body;
            return speakReply;
        }
    }
}
