package com.overdrive.app.server;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * How an agent tool reaches an existing route: in-process, on the {@code /mcp} request thread, so the route sees
 * the agent as its caller and applies its own StepUpGate checks. A call runs only when the tool's own allowlist
 * names it ({@code "METHOD /path"} exactly, or a {@code "METHOD /prefix*"} entry; the query is not matched) and
 * the hard denylist below doesn't refuse it.
 */
public final class McpInternalApi {

    /**
     * Path prefixes no agent tool reaches, whatever its allowlist says (matched lower-case, query ignored). Every
     * route handleClient keeps to a session, to this site's pages or to this head unit is refused as well
     * ({@link HttpServer#agentRouteRefused}).
     */
    static final String[] DENIED_PREFIXES = {
        "/api/debug", "/api/backup", "/api/update", "/api/auth", "/api/mcp", "/api/settings", "/api/stepup",
        "/api/remote-dev", "/api/dev-view", "/api/wireguard", "/api/telegram", "/api/logs", "/api/storage",
        "/api/recordings/batch-delete", "/api/recordings/delete-events", "/api/keymap", "/api/oem-dashcam",
        "/api/system",
    };

    /** A route's reply. */
    public static final class Response {
        public final int status;
        /** The Content-Type header, or null. */
        public final String contentType;
        /** Never null. */
        public final byte[] body;

        public Response(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body == null ? new byte[0] : body;
        }

        /** The body as a JSON object (whatever the Content-Type says), or null when it isn't one. */
        public JSONObject json() {
            String text = text().trim();
            if (!text.startsWith("{")) return null;
            try {
                return new JSONObject(text);
            } catch (Exception notJson) {
                return null;
            }
        }

        /** The body as UTF-8 text. */
        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /** A refusal or failure made here, not by the route: {@code {"success":false,"error":message}}. */
        static Response error(int status, String message) {
            String json;
            try {
                json = new JSONObject().put("success", false).put("error", message).toString();
            } catch (Exception impossible) {
                json = "{\"success\":false}";
            }
            return new Response(status, "application/json", json.getBytes(StandardCharsets.UTF_8));
        }

        /** The reply a handler wrote: status line, headers, then the body (up to Content-Length when given). */
        static Response parse(byte[] raw) {
            if (raw == null || raw.length == 0) return error(502, "The route wrote no reply");
            int split = indexOf(raw, new byte[] {'\r', '\n', '\r', '\n'});
            int gap = 4;
            if (split < 0) {
                split = indexOf(raw, new byte[] {'\n', '\n'});
                gap = 2;
            }
            if (split < 0) return error(502, "The route's reply is unreadable");
            String[] lines = new String(raw, 0, split, StandardCharsets.ISO_8859_1).split("\r?\n");
            int status = statusOf(lines[0]);
            if (status < 0) return error(502, "The route's reply is unreadable");
            String contentType = null;
            long contentLength = -1;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) continue;
                String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = lines[i].substring(colon + 1).trim();
                if (name.equals("content-type")) {
                    contentType = value;
                } else if (name.equals("content-length")) {
                    try {
                        contentLength = Long.parseLong(value);
                    } catch (NumberFormatException ignored) {
                        contentLength = -1;
                    }
                }
            }
            int start = split + gap;
            int length = raw.length - start;
            if (contentLength >= 0 && contentLength < length) length = (int) contentLength;
            return new Response(status, contentType, Arrays.copyOfRange(raw, start, start + length));
        }

        private static int statusOf(String statusLine) {
            if (statusLine == null || !statusLine.startsWith("HTTP/1.") || statusLine.length() < 12
                    || statusLine.charAt(8) != ' ') {
                return -1;
            }
            int code = 0;
            for (int i = 9; i < 12; i++) {
                char c = statusLine.charAt(i);
                if (c < '0' || c > '9') return -1;
                code = code * 10 + (c - '0');
            }
            return code;
        }

        private static int indexOf(byte[] data, byte[] needle) {
            outer:
            for (int i = 0; i + needle.length <= data.length; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (data[i + j] != needle[j]) continue outer;
                }
                return i;
            }
            return -1;
        }
    }

    /** Tests only: what serves an allowed call instead of HttpServer (the allow and deny checks still run). */
    interface Router {
        Response route(String method, String path, String body) throws Exception;
    }

    private static volatile Router routerForTest;
    private static volatile Consumer<String> logForTest;

    private McpInternalApi() {}

    /**
     * Runs {@code method path} in-process on this thread when {@code allowed} (the calling tool's own list) names
     * it and the denylist doesn't refuse it; a refusal is a 403 Response, and the route is never reached.
     */
    public static Response call(Set<String> allowed, String method, String path, String body) {
        String refusal = refusal(allowed, method, path);
        if (refusal != null) {
            log("MCP: an agent tool's route refused (" + refusal + "): " + printable(method) + " "
                    + printable(pathOnly(path)));
            return Response.error(403, "This route is not open to agents");
        }
        try {
            Router router = routerForTest;
            if (router != null) return router.route(method, path, body);
            HttpServer server = com.overdrive.app.daemon.CameraDaemon.getHttpServer();
            if (server == null) return Response.error(503, "The car's web server is not running");
            return server.mcpRoute(method, path, body);
        } catch (Throwable t) {
            log("MCP: route " + printable(method) + " " + printable(pathOnly(path)) + " failed: "
                    + t.getClass().getName());
            return Response.error(500, "The route failed");
        }
    }

    /** Null when an agent tool with {@code allowed} may make this call; otherwise why not. */
    static String refusal(Set<String> allowed, String method, String path) {
        String denied = hardRefusal(method, path);
        if (denied != null) return denied;
        if (allowed != null) {
            String key = method + " " + pathOnly(path);
            for (String entry : allowed) {
                if (entry == null || entry.isEmpty()) continue;
                boolean match = entry.endsWith("*")
                        ? key.startsWith(entry.substring(0, entry.length() - 1))
                        : key.equals(entry);
                if (match) return null;
            }
        }
        return "not on the tool's allowlist";
    }

    /**
     * The denylist and path hygiene alone (HttpServer.mcpRoute applies them too): null when they allow the call.
     * Any DELETE, the denied prefixes, a non-GET {@code /api/daemons}, what handleClient keeps to a session, to
     * this site's pages or to this head unit (and GET or HEAD writes), and a path with traversal, encoding or
     * characters a fixed route template never has.
     */
    static String hardRefusal(String method, String path) {
        if (method == null || !method.matches("[A-Z]{3,7}")) return "bad method";
        if (method.equals("DELETE")) return "DELETE";
        if (path == null || path.isEmpty() || path.length() > 2048 || path.charAt(0) != '/') return "bad path";
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '#' || c == '\\') return "bad path";
        }
        String pathOnly = pathOnly(path);
        if (pathOnly.contains("..") || pathOnly.contains("//") || pathOnly.indexOf('%') >= 0
                || pathOnly.indexOf(';') >= 0) {
            return "bad path";
        }
        String lower = pathOnly.toLowerCase(Locale.ROOT);
        for (String prefix : DENIED_PREFIXES) {
            if (lower.startsWith(prefix)) return "denied " + prefix;
        }
        if (lower.startsWith("/api/daemons") && !method.equals("GET")) return "denied non-GET /api/daemons";
        if (HttpServer.agentRouteRefused(method, path)
                || HttpServer.agentRouteRefused(method, path.toLowerCase(Locale.ROOT))) {
            return "a session-only, same-site or local-only route";
        }
        return null;
    }

    static String pathOnly(String path) {
        if (path == null) return "";
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    /** For a log line: printable ASCII, at most 120 characters. */
    static String printable(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(Math.min(s.length(), 120));
        for (int i = 0; i < s.length() && out.length() < 120; i++) {
            char c = s.charAt(i);
            out.append(c > 0x20 && c < 0x7f ? c : '?');
        }
        return out.toString();
    }

    /** Tests only: serve allowed calls with {@code router} and collect log lines (nulls restore both). */
    static void setForTest(Router router, Consumer<String> log) {
        routerForTest = router;
        logForTest = log;
    }

    private static void log(String line) {
        Consumer<String> sink = logForTest;
        try {
            if (sink != null) {
                sink.accept(line);
            } else {
                com.overdrive.app.daemon.CameraDaemon.log(line);
            }
        } catch (Throwable ignored) {
            // Logging never fails a call.
        }
    }
}
