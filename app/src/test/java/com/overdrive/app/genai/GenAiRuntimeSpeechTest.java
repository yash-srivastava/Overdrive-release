package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.RequestBody;

/**
 * The transcription and speech calls, against a loopback server that records the request
 * and answers with a canned response. The package-private overloads take the config, so no
 * stored settings are read.
 */
public class GenAiRuntimeSpeechTest {

    @Test
    public void mainTargetSendsTheMainKeyAndCustomHeader() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            JSONObject headers = new JSONObject().put("X-Test", "v");
            GenAiConfig base = base(r.url(), "main-key", headers, voice("", "", "", ""));
            runtime.postTranscription(base, bytes(3), null);
            assertEquals("Bearer main-key", r.headers.get("authorization"));
            assertEquals("v", r.headers.get("x-test"));
            assertEquals("/v1/audio/transcriptions", r.path());
        }
    }

    @Test
    public void ownUrlSendsOnlyItsOwnKeyAndNoCustomHeader() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            JSONObject headers = new JSONObject().put("X-Test", "v");
            GenAiConfig base = base(r.url(), "main-key", headers,
                    voice(r.url(), "own-key", "", ""));
            runtime.postTranscription(base, bytes(3), null);
            assertEquals("Bearer own-key", r.headers.get("authorization"));
            assertFalse("the main custom header must not cross to the other host",
                    r.headers.containsKey("x-test"));
            assertEquals("/v1/audio/transcriptions", r.path());
        }
    }

    @Test
    public void ownUrlWithoutAKeySendsNoAuthorization() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            GenAiConfig base = base(r.url(), "main-key", null,
                    voice(r.url(), "", "", ""));
            runtime.postTranscription(base, bytes(3), null);
            assertFalse(r.headers.containsKey("authorization"));
        }
    }

    @Test
    public void aBaseEndingInV1DoesNotDoubleThePath() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            GenAiConfig base = base(r.url() + "/v1", "main-key", null,
                    voice("", "", "", ""));
            runtime.postTranscription(base, bytes(3), null);
            assertEquals("/v1/audio/transcriptions", r.path());
        }
    }

    @Test
    public void anErrorStatusIsARefusal() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.status = 401;
            r.response = "{\"error\":{\"message\":\"bad key\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            GenAiConfig base = base(r.url(), "main-key", null, voice("", "", "", ""));
            try {
                runtime.postTranscription(base, bytes(3), null);
                fail("Expected a provider refusal");
            } catch (GenAiRuntime.GenAiException e) {
                assertEquals(401, e.status);
                assertEquals("provider_error", e.code);
            }
        }
    }

    @Test
    public void jsonAnsweredInsteadOfAudioIsAnError() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.contentType = "application/json";
            r.response = "{\"error\":\"no audio\"}".getBytes(StandardCharsets.UTF_8);
            GenAiConfig base = base(r.url(), "main-key", null, voice("", "", "", ""));
            try {
                runtime.postSpeech(base, speechBody(), null);
                fail("Expected a JSON reply to be rejected as audio");
            } catch (GenAiRuntime.GenAiException e) {
                assertEquals(503, e.status);
                assertEquals("provider_error", e.code);
            }
        }
    }

    @Test
    public void aReplyOverTheLimitIsAnError() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = new byte[GenAiRuntime.MAX_STT_REPLY_BYTES + 1];
            GenAiConfig base = base(r.url(), "main-key", null, voice("", "", "", ""));
            try {
                runtime.postTranscription(base, bytes(3), null);
                fail("Expected an oversized reply to be refused");
            } catch (GenAiRuntime.GenAiException e) {
                assertEquals(503, e.status);
                assertEquals("provider_response_too_large", e.code);
            }
        }
    }

    @Test
    public void cancellationStopsTheCall() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.holdMs = 2_000;
            GenAiConfig base = base(r.url(), "main-key", null, voice("", "", "", ""));
            GenAiRuntime.Cancellation cancellation = new GenAiRuntime.Cancellation();
            Thread canceller = new Thread(() -> {
                try {
                    TimeUnit.MILLISECONDS.sleep(150);
                } catch (InterruptedException ignored) {
                }
                cancellation.cancel();
            });
            canceller.setDaemon(true);
            canceller.start();
            try {
                runtime.postSpeech(base, speechBody(), cancellation);
                fail("Expected the call to be cancelled");
            } catch (GenAiRuntime.GenAiException e) {
                assertEquals(409, e.status);
                assertEquals("request_cancelled", e.code);
            } finally {
                canceller.join(3_000);
            }
        }
    }

    @Test
    public void chatGoesToTheMainProviderEvenWithSeparateSpeechServers() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            GenAiConfig base = base(r.url(), "main-key", null,
                    voice("http://127.0.0.1:1", "own-key",
                            "http://127.0.0.1:1", "own-key"));
            JSONObject reply = runtime.postChat(base,
                    new JSONObject().put("model", "text-model"), null);
            assertEquals("hi", reply.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"));
            assertEquals("Bearer main-key", r.headers.get("authorization"));
            assertEquals("/v1/chat/completions", r.path());
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private static GenAiRuntime runtime() {
        return new GenAiRuntime(() -> true);
    }

    private static RequestBody bytes(int length) {
        byte[] data = new byte[length];
        return RequestBody.create(data, null);
    }

    private static JSONObject speechBody() throws Exception {
        return new JSONObject()
                .put("model", "tts-model")
                .put("input", "hi")
                .put("voice", "Nova")
                .put("response_format", "wav");
    }

    private static GenAiConfig base(String baseUrl, String mainKey,
            JSONObject headers, CloudVoiceSettings voice) {
        return new GenAiConfig(true, GenAiConfig.PROVIDER_OPENAI_COMPATIBLE, baseUrl,
                "text-model", "", mainKey, 4096,
                GenAiConfig.INSIGHT_SCHEDULE_OFF, GenAiConfig.DEFAULT_INSIGHT_HOUR,
                GenAiConfig.DEFAULT_INSIGHT_MINUTE, GenAiConfig.DEFAULT_INSIGHT_DAY,
                GenAiConfig.DEFAULT_INSIGHT_MODE,
                false, false, false, "", headers, "", voice);
    }

    private static CloudVoiceSettings voice(String sttUrl, String sttKey,
            String ttsUrl, String ttsKey) {
        return new CloudVoiceSettings("stt-model", sttUrl, sttKey,
                "tts-model", "Nova", ttsUrl, ttsKey, "", null);
    }

    /**
     * One loopback connection: record the request, answer with a canned response. The
     * server thread starts on construction and is joined on close.
     */
    private static final class Recorder implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        volatile String requestLine = "";
        volatile Map<String, String> headers = new LinkedHashMap<>();
        volatile byte[] body = new byte[0];
        int status = 200;
        String contentType = "application/json";
        byte[] response = new byte[0];
        long holdMs = 0;

        Recorder() throws Exception {
            server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(this::serveOne);
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        String url() {
            return "http://127.0.0.1:" + port();
        }

        String path() {
            String[] parts = requestLine.split(" ");
            return parts.length >= 2 ? parts[1] : requestLine;
        }

        private void serveOne() {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(5_000);
                InputStream in = socket.getInputStream();
                requestLine = readLine(in);
                Map<String, String> headers = new LinkedHashMap<>();
                String line;
                while ((line = readLine(in)).length() > 0) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                                line.substring(colon + 1).trim());
                    }
                }
                int contentLength = Integer.parseInt(
                        headers.getOrDefault("content-length", "0"));
                byte[] body = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int n = in.read(body, off, contentLength - off);
                    if (n < 0) break;
                    off += n;
                }
                this.headers = headers;
                this.body = body;
                if (holdMs > 0) Thread.sleep(holdMs);
                OutputStream out = socket.getOutputStream();
                String head = "HTTP/1.1 " + status + " "
                        + (status == 200 ? "OK" : "Error") + "\r\n"
                        + "Content-Type: " + contentType + "\r\n"
                        + "Content-Length: " + response.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.write(response);
                out.flush();
            } catch (Exception ignored) {
                // The client may cancel and close the socket first.
            }
        }

        private static String readLine(InputStream in) throws Exception {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') sb.append((char) b);
            }
            return sb.toString();
        }

        @Override
        public void close() throws Exception {
            server.close();
            thread.join(3_000);
        }
    }
}
