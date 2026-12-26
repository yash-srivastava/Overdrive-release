package com.overdrive.app.genai.voice;

import com.overdrive.app.genai.CloudVoiceSettings;
import com.overdrive.app.genai.GenAiRuntime;
import com.overdrive.app.genai.GenAiText;
import com.overdrive.app.voice.audio.Resampler;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;

/**
 * Cloud speech for a voice session: transcribe one recorded turn and speak one reply,
 * both through the configured compatible provider.
 *
 * <p>The recording is trimmed, sent once as a WAV file, and the returned text is cleaned
 * for the turn. The reply is requested as WAV, resampled to {@link #OUTPUT_RATE}, and
 * returned as little-endian PCM16. Nothing heard, said or recorded is logged or echoed
 * into an error.
 */
final class CloudSpeech {

    /** The two provider calls; a test stands in for the network. */
    interface Calls {
        byte[] transcribe(RequestBody body, GenAiRuntime.Cancellation cancellation)
                throws GenAiRuntime.GenAiException;

        byte[] speak(JSONObject body, GenAiRuntime.Cancellation cancellation)
                throws GenAiRuntime.GenAiException;
    }

    /** The recording rate the on-car path captures at. */
    static final int SAMPLE_RATE = 16_000;
    /** Silence kept on each side of the trimmed turn. */
    static final int KEEP_MS = 500;
    /** The rate a spoken reply is resampled to. */
    static final int OUTPUT_RATE = 24_000;
    /** The most characters one spoken reply carries. */
    static final int MAX_CHARS = 4000;
    /** How far back a cut may look for a sentence end or a space. */
    private static final int CUT_WINDOW = 400;
    // Sentence ends across the app's languages: ASCII plus full-width and other common ones.
    private static final String SENTENCE_ENDS = ".!? \u3002\uff01\uff1f\u0964\u061f\u06d4";
    private static final MediaType WAV = MediaType.parse("audio/wav");

    private final Calls calls;
    private final CloudVoiceSettings settings;
    private final String language;

    CloudSpeech(GenAiRuntime runtime, CloudVoiceSettings settings, String language) {
        this(new Calls() {
            @Override
            public byte[] transcribe(RequestBody body, GenAiRuntime.Cancellation cancellation)
                    throws GenAiRuntime.GenAiException {
                return runtime.postTranscription(body, cancellation);
            }

            @Override
            public byte[] speak(JSONObject body, GenAiRuntime.Cancellation cancellation)
                    throws GenAiRuntime.GenAiException {
                return runtime.postSpeech(body, cancellation);
            }
        }, settings, language);
    }

    /** Built on a stand-in for the provider calls, so the tests need no server. */
    CloudSpeech(Calls calls, CloudVoiceSettings settings, String language) {
        this.calls = calls;
        this.settings = settings;
        this.language = language == null ? "" : language;
    }

    /** The transcript for one recorded turn; "" when there is nothing to send. */
    String transcribe(short[] pcm16k, GenAiRuntime.Cancellation cancellation)
            throws GenAiRuntime.GenAiException {
        short[] trimmed = SilenceTrimmer.trimSilence(pcm16k, SAMPLE_RATE, KEEP_MS);
        if (trimmed.length == 0) {
            return "";
        }
        byte[] wav = WavPcm.encode(trimmed, SAMPLE_RATE);
        byte[] reply = calls.transcribe(form(wav, settings.sttModel, language), cancellation);
        String raw = reply == null ? "" : new String(reply, StandardCharsets.UTF_8);
        JSONObject parsed;
        try {
            parsed = new JSONObject(raw);
        } catch (JSONException e) {
            throw failure(503, "stt_invalid_reply", "err_stt_invalid_reply",
                    "The transcription provider returned an unreadable reply.");
        }
        return clean(textOf(parsed));
    }

    /** Audio for {@code text} resampled to {@link #OUTPUT_RATE}; empty when there is none. */
    byte[] speak(String text, GenAiRuntime.Cancellation cancellation)
            throws GenAiRuntime.GenAiException {
        String spoken = text == null ? "" : text.trim();
        if (spoken.isEmpty()) {
            return new byte[0];
        }
        if (spoken.length() > MAX_CHARS) {
            spoken = cut(spoken);
        }
        JSONObject body;
        try {
            body = speechBody(settings.ttsModel, spoken, settings.ttsVoice,
                    settings.ttsInstructions);
        } catch (JSONException e) {
            throw failure(400, "tts_body_failed", "err_tts_body",
                    "Could not build the speech request.");
        }
        byte[] wav = calls.speak(body, cancellation);
        if (wav == null || wav.length == 0) {
            throw failure(503, "tts_empty_reply", "err_tts_empty_reply",
                    "The speech provider returned no audio.");
        }
        WavPcm.Decoded decoded;
        try {
            decoded = WavPcm.parse(wav);
        } catch (IllegalArgumentException bad) {
            throw failure(503, "tts_invalid_audio", "err_tts_invalid_audio",
                    "The speech provider returned unreadable audio.");
        }
        return WavPcm.toLittleEndian(atOutputRate(decoded));
    }

    /** The reply's samples at {@link #OUTPUT_RATE}. */
    private static short[] atOutputRate(WavPcm.Decoded decoded) {
        if (decoded.sampleRate == OUTPUT_RATE) return decoded.pcm;
        Resampler resampler = new Resampler(decoded.sampleRate, OUTPUT_RATE);
        short[] out = new short[resampler.maxOutput(decoded.pcm.length)];
        int count = resampler.process(decoded.pcm, 0, decoded.pcm.length, out, 0);
        return Arrays.copyOf(out, count);
    }

    /** The multipart request body; the language part is omitted when unknown. */
    static MultipartBody form(byte[] wav, String model, String language) {
        MultipartBody.Builder body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "speech.wav",
                        RequestBody.create(wav == null ? new byte[0] : wav, WAV))
                .addFormDataPart("model", model == null ? "" : model)
                .addFormDataPart("response_format", "json");
        String hint = languageHint(language);
        if (!hint.isEmpty()) {
            body.addFormDataPart("language", hint);
        }
        return body.build();
    }

    /** The bare ISO language code a provider expects; "" when it is not a short code. */
    static String languageHint(String tag) {
        if (tag == null) return "";
        String value = tag.trim().toLowerCase(Locale.US);
        int cut = value.indexOf('-');
        if (cut < 0) cut = value.indexOf('_');
        String base = cut < 0 ? value : value.substring(0, cut);
        if (base.length() < 2 || base.length() > 3) return "";
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 'a' || c > 'z') return "";
        }
        if ("nb".equals(base) || "nn".equals(base)) return "no";
        return base;
    }

    /** The "text" reply field; "" when it is missing or null. */
    static String textOf(JSONObject reply) {
        if (reply == null || !reply.has("text") || reply.isNull("text")) return "";
        return reply.optString("text", "");
    }

    /** Collapses runs of whitespace to one space and trims the ends. */
    static String clean(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length());
        boolean pendingSpace = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                pendingSpace = out.length() > 0;
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** {@link #cut(String, int)} with the speech limit. */
    static String cut(String text) {
        return cut(text, MAX_CHARS);
    }

    /**
     * At most {@code maxChars} characters: cut at the last sentence end or space within
     * {@link #CUT_WINDOW} of the limit, never inside a surrogate pair.
     */
    static String cut(String text, int maxChars) {
        int limit = Math.min(text.length(), maxChars);
        int from = Math.max(0, limit - CUT_WINDOW);
        int at = -1;
        for (int i = limit - 1; i >= from; i--) {
            if (SENTENCE_ENDS.indexOf(text.charAt(i)) >= 0) {
                at = i + 1;
                break;
            }
        }
        if (at < 0) at = limit;
        if (at > 0 && Character.isHighSurrogate(text.charAt(at - 1))) {
            at--;
        }
        return text.substring(0, at).trim();
    }

    /** The speech request body; the speaking style is omitted when it is blank. */
    static JSONObject speechBody(String model, String input, String voice,
            String instructions) throws JSONException {
        JSONObject body = new JSONObject()
                .put("model", model == null ? "" : model)
                .put("input", input == null ? "" : input)
                .put("voice", voice == null ? "" : voice)
                .put("response_format", "wav");
        if (instructions != null && !instructions.isEmpty()) {
            body.put("instructions", instructions);
        }
        return body;
    }

    /** An OverDrive failure whose text the client shows, from {@code genai.<key>}. */
    private static GenAiRuntime.GenAiException failure(int status, String code,
            String key, String english) {
        return new GenAiRuntime.GenAiException(status, code,
                GenAiText.get("genai." + key, english));
    }
}
