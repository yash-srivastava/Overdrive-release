package com.overdrive.app.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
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

/**
 * The owner's own SearXNG server as the third web search provider: the request it receives
 * (on a loopback server that records it) and the spoken shape built from its reply.
 */
public class GenAiRuntimeSearxngTest {

    @Test
    public void theRequestIsAPlainGetWithTheQueryAndJsonFormat() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"results\":[{\"title\":\"T\",\"content\":\"C\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            String query = "อากาศ";
            runtime.searxngSearch(r.url(), query, null);

            String path = r.path();
            assertTrue(path, path.startsWith("/search?"));
            // The Thai query is percent-encoded, not sent raw.
            assertTrue(path, path.contains("q=" + percentEncode(query)));
            assertFalse(path, path.contains(query));
            assertTrue(path, path.contains("format=json"));
            assertEquals("application/json", r.headers.get("accept"));
            assertEquals("OverDrive/GenAI", r.headers.get("user-agent"));
        }
    }

    /** Every UTF-8 byte as %XX, the form OkHttp writes in a query. */
    private static String percentEncode(String text) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            out.append('%').append(String.format(Locale.ROOT, "%02X", b & 0xFF));
        }
        return out.toString();
    }

    @Test
    public void noKeyAndNoCustomHeaderCrossToTheSearchServer() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"results\":[]}".getBytes(StandardCharsets.UTF_8);
            runtime.searxngSearch(r.url(), "news", null);
            assertFalse("a search server needs no key",
                    r.headers.containsKey("authorization"));
            assertFalse(r.headers.containsKey("x-test"));
            for (String value : r.headers.values()) {
                assertFalse("no bearer token crosses", value.startsWith("Bearer "));
            }
        }
    }

    @Test
    public void aBaseUrlWithAPathAndATrailingSlashKeepsItsPath() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.response = "{\"results\":[]}".getBytes(StandardCharsets.UTF_8);
            runtime.searxngSearch(r.url() + "/searxng/", "news", null);
            String path = r.path();
            assertTrue(path, path.startsWith("/searxng/search?"));
            assertFalse("no doubled slash", path.contains("//search"));
        }
    }

    @Test
    public void aForbiddenReplySaysJsonIsTurnedOff() throws Exception {
        assertFailure(403, "{\"error\":\"forbidden\"}", 503, "search_server_json_off");
    }

    @Test
    public void aRateLimitedReplySaysTheServerIsBusy() throws Exception {
        assertFailure(429, "{\"error\":\"slow down\"}", 429, "search_server_busy");
    }

    @Test
    public void anyOtherErrorStatusIsAGenericServerError() throws Exception {
        assertFailure(500, "{\"error\":\"boom\"}", 503, "provider_error");
        assertFailure(404, "{}", 503, "provider_error");
    }

    @Test
    public void aBodyThatIsNotAJsonObjectIsAnInvalidResponse() throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.contentType = "text/html";
            r.response = "<html>search</html>".getBytes(StandardCharsets.UTF_8);
            try {
                runtime.searxngSearch(r.url(), "news", null);
                fail("Expected a non-JSON body to be refused");
            } catch (GenAiRuntime.GenAiException e) {
                assertEquals(503, e.status);
                assertEquals("invalid_provider_response", e.code);
            }
        }
    }

    @Test
    public void theResultCarriesTitleSiteTextAndDate() throws Exception {
        JSONObject reply = new JSONObject()
                .put("results", new JSONArray()
                        .put(new JSONObject()
                                .put("title", "  Opening   hours ")
                                .put("url", "https://www.example.org/shop")
                                .put("content", "  It  opens at 9. ")
                                .put("publishedDate", "2026-12-24T08:00:00"))
                        .put(new JSONObject()
                                .put("title", "No URL here")
                                .put("content", "Still useful.")));
        JSONObject result = GenAiRuntime.searxngResult(reply);
        assertEquals("ok", result.getString("status"));
        JSONArray results = result.getJSONArray("results");
        assertEquals(2, results.length());
        JSONObject first = results.getJSONObject(0);
        assertEquals("Opening hours", first.getString("title"));
        assertEquals("example.org", first.getString("site"));
        assertEquals("It opens at 9.", first.getString("text"));
        assertEquals("2026-12-24", first.getString("date"));
        JSONObject noSite = results.getJSONObject(1);
        assertFalse("an unreadable URL has no site", noSite.has("site"));
        assertFalse("a missing date is omitted", noSite.has("date"));
    }

    @Test
    public void limitsAreSixResultsAndBoundedTexts() throws Exception {
        JSONArray raw = new JSONArray();
        StringBuilder longTitle = new StringBuilder();
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 200; i++) longTitle.append('t');
        for (int i = 0; i < 500; i++) longText.append('x');
        for (int i = 0; i < 8; i++) {
            raw.put(new JSONObject().put("title", longTitle.toString())
                    .put("content", longText.toString()));
        }
        JSONObject result = GenAiRuntime.searxngResult(
                new JSONObject().put("results", raw));
        JSONArray results = result.getJSONArray("results");
        assertEquals(6, results.length());
        assertEquals(120, results.getJSONObject(0).getString("title").length());
        assertEquals(300, results.getJSONObject(0).getString("text").length());
    }

    @Test
    public void jsonNullAndEmptyFieldsNeverBecomeText() throws Exception {
        JSONObject result = GenAiRuntime.searxngResult(new JSONObject()
                .put("results", new JSONArray()
                        .put(new JSONObject().put("title", JSONObject.NULL)
                                .put("content", JSONObject.NULL))
                        .put(new JSONObject().put("title", "Kept")
                                .put("content", JSONObject.NULL)
                                .put("publishedDate", JSONObject.NULL))
                        .put("not an object")));
        JSONArray results = result.getJSONArray("results");
        assertEquals("the empty and non-object entries are dropped", 1, results.length());
        JSONObject kept = results.getJSONObject(0);
        assertEquals("Kept", kept.getString("title"));
        assertEquals("", kept.getString("text"));
        assertFalse(kept.toString().contains("null"));
    }

    @Test
    public void answersAreStringsOrObjectsAndAtMostTwo() throws Exception {
        JSONObject result = GenAiRuntime.searxngResult(new JSONObject()
                .put("results", new JSONArray().put(
                        new JSONObject().put("title", "T")))
                .put("answers", new JSONArray()
                        .put("First answer.")
                        .put(new JSONObject().put("answer", "Second   answer."))
                        .put("Third answer.")));
        JSONArray answers = result.getJSONArray("answers");
        assertEquals(2, answers.length());
        assertEquals("First answer.", answers.getString(0));
        assertEquals("Second answer.", answers.getString(1));
    }

    @Test
    public void answersAloneAreStillAResult() throws Exception {
        JSONObject result = GenAiRuntime.searxngResult(new JSONObject()
                .put("results", new JSONArray())
                .put("answers", new JSONArray().put("It opens at 9.")));
        assertEquals("ok", result.getString("status"));
        assertEquals(0, result.getJSONArray("results").length());
        assertEquals("It opens at 9.", result.getJSONArray("answers").getString(0));
        assertFalse(result.has("detail"));
    }

    @Test
    public void nothingUsableIsANoResult() throws Exception {
        JSONObject result = GenAiRuntime.searxngResult(new JSONObject()
                .put("results", new JSONArray())
                .put("answers", new JSONArray()));
        assertEquals("no_result", result.getString("status"));
        assertEquals("The search found nothing useful.", result.getString("detail"));
        assertFalse(result.has("results"));
    }

    @Test
    public void aSurrogatePairIsNeverCut() throws Exception {
        StringBuilder text = new StringBuilder("abc");
        for (int i = 0; i < 70; i++) text.append("\uD83D\uDE97");
        JSONObject result = GenAiRuntime.searxngResult(new JSONObject()
                .put("results", new JSONArray().put(
                        new JSONObject().put("title", text.toString()))));
        String title = result.getJSONArray("results").getJSONObject(0).getString("title");
        // A cut at 120 would end on the high half of a pair, so it drops to 119.
        assertEquals(119, title.length());
        assertFalse(Character.isHighSurrogate(title.charAt(title.length() - 1)));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private static GenAiRuntime runtime() {
        return new GenAiRuntime(() -> true);
    }

    private static void assertFailure(int serverStatus, String body,
            int expectedStatus, String expectedCode) throws Exception {
        try (Recorder r = new Recorder(); GenAiRuntime runtime = runtime()) {
            r.status = serverStatus;
            r.response = body.getBytes(StandardCharsets.UTF_8);
            try {
                runtime.searxngSearch(r.url(), "news", null);
                fail("Expected a refusal for HTTP " + serverStatus);
            } catch (GenAiRuntime.GenAiException e) {
                assertEquals(expectedStatus, e.status);
                assertEquals(expectedCode, e.code);
            }
        }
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
                // The client may close the socket first.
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
