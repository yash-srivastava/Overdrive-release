package com.overdrive.app.mcp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * JSON-RPC 2.0 for {@code POST /mcp} in stateless JSON mode: one message in, at most one response out, no
 * sessions, no batches. Pure JVM. The HTTP handler has already checked the socket, origin, kill switch, token
 * and the car-wide rate limit; this class checks every tool call's scope, "Allow vehicle control" and the
 * token's rate limit before the tool runs, and records initialize and every tool call in the activity log.
 */
public final class McpDispatcher {

    /** Newest first: {@code initialize} answers with the client's version when it is here, else the first. */
    public static final List<String> PROTOCOL_VERSIONS = Collections.unmodifiableList(Arrays.asList(
            "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"));

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;
    /** A refusal at the HTTP level with no more specific code; the HTTP status says which. */
    public static final int SERVER_ERROR = -32000;
    /** Agent access is switched off on the car. */
    public static final int DISABLED = -32001;

    /** What the dispatcher needs from the car. The HTTP handler passes the live one; tests pass fakes. */
    public interface Env {
        /** "Allow vehicle control" is on in the car's Muse settings. */
        boolean controlAllowed();

        /** A hidden Service Mode visit is on ({@code ServiceVisit.isHidden()}): control tools pause, reads go on. */
        boolean serviceVisitActive();

        /** {@code McpRateLimiter.acquire}: 0 = go ahead, else milliseconds until a retry can succeed. */
        long acquire(String key, String bucket, long nowMs);

        /** {@code McpAudit.record}. */
        void audit(String tokenId, String label, String method, String tool, boolean ok, String code,
                   long latencyMs, String link, String summary);

        /** {@code McpEvents.controlDone}. */
        void controlDone(String tokenLabel, String toolTitle, String summary);

        /**
         * This thread's HTTP caller is the agent's request, so StepUpGate sees a remote caller. False means a
         * tool would run as an in-process caller, which the lock exempts: then no tool runs.
         */
        boolean callerBound();

        /** A monotonic clock in milliseconds. */
        long nowMs();

        /** One daemon log line: never a token, an argument value or exception text. */
        void log(String line);
    }

    /** The HTTP answer: 200 with a response, 202 with nothing (a notification or a client's response), or 400. */
    public static final class Reply {
        public final int status;
        /** Null for 202. */
        public final JSONObject body;

        Reply(int status, JSONObject body) {
            this.status = status;
            this.body = body;
        }
    }

    private static final Reply ACCEPTED = new Reply(202, null);
    private static final String INTERNAL_MESSAGE =
            "Something went wrong on the car. Try again later; if it keeps happening, tell the owner.";

    private final String serverVersion;
    private final Env env;

    public McpDispatcher(String serverVersion, Env env) {
        this.serverVersion = serverVersion == null || serverVersion.isEmpty() ? "unknown" : serverVersion;
        this.env = env;
    }

    /** One POST body; {@code protocolHeader} is its MCP-Protocol-Version header or null. Never throws. */
    public Reply handle(String body, McpCallContext ctx, String protocolHeader) {
        long started = env.nowMs();
        Object parsed;
        try {
            parsed = parse(body);
        } catch (Throwable notJson) {
            return new Reply(400, error(null, PARSE_ERROR, "Parse error: send one JSON-RPC 2.0 object per POST."));
        }
        if (parsed instanceof JSONArray) {
            return new Reply(400, error(null, INVALID_REQUEST,
                    "Batches are not supported: send one JSON-RPC message per POST."));
        }
        if (!(parsed instanceof JSONObject)) {
            return new Reply(400, error(null, INVALID_REQUEST, "Invalid request: expected a JSON-RPC 2.0 object."));
        }
        JSONObject msg = (JSONObject) parsed;
        boolean hasId = msg.has("id");
        Object rawId = msg.opt("id");
        Object id = rawId instanceof String || rawId instanceof Number ? rawId : null;
        if (!"2.0".equals(msg.opt("jsonrpc"))) {
            return new Reply(400, error(id, INVALID_REQUEST, "Invalid request: \"jsonrpc\" must be \"2.0\"."));
        }
        Object methodValue = msg.opt("method");
        if (methodValue == null) {
            // A client's answer to a server request; this server never sends one, so there is nothing to do.
            if (hasId && (msg.has("result") || msg.has("error"))) return ACCEPTED;
            return new Reply(400, error(id, INVALID_REQUEST, "Invalid request: \"method\" is missing."));
        }
        if (!(methodValue instanceof String) || ((String) methodValue).isEmpty()) {
            return new Reply(400, error(id, INVALID_REQUEST, "Invalid request: \"method\" must be a string."));
        }
        String method = (String) methodValue;
        if (hasId && id == null) {
            return new Reply(400, error(null, INVALID_REQUEST,
                    "Invalid request: \"id\" must be a string or a number."));
        }
        if (!"initialize".equals(method) && protocolHeader != null
                && !PROTOCOL_VERSIONS.contains(protocolHeader.trim())) {
            return new Reply(400, error(id, INVALID_REQUEST, "Unsupported MCP-Protocol-Version. Supported: "
                    + String.join(", ", PROTOCOL_VERSIONS) + "."));
        }
        // A notification (initialized, cancelled, progress...): nothing to answer.
        if (!hasId) return ACCEPTED;

        Object paramsValue = msg.opt("params");
        JSONObject params;
        if (paramsValue == null || paramsValue == JSONObject.NULL) {
            params = new JSONObject();
        } else if (paramsValue instanceof JSONObject) {
            params = (JSONObject) paramsValue;
        } else {
            return new Reply(200, error(id, INVALID_PARAMS, "Invalid params: \"params\" must be an object."));
        }
        try {
            switch (method) {
                case "initialize":
                    return new Reply(200, result(id, initialize(params, ctx, started)));
                case "ping":
                    return new Reply(200, result(id, new JSONObject()));
                case "tools/list":
                    return new Reply(200, result(id, listTools(ctx)));
                case "tools/call":
                    return callTool(id, params, ctx, started);
                default:
                    return new Reply(200, error(id, METHOD_NOT_FOUND, "Method not found: " + printable(method, 64)
                            + ". This server offers initialize, ping, tools/list and tools/call."));
            }
        } catch (Throwable t) {
            log("MCP: " + printable(method, 64) + " failed: " + t.getClass().getName());
            return new Reply(200, error(id, INTERNAL_ERROR, INTERNAL_MESSAGE));
        }
    }

    private JSONObject initialize(JSONObject params, McpCallContext ctx, long started) throws JSONException {
        Object asked = params.opt("protocolVersion");
        String version = asked instanceof String && PROTOCOL_VERSIONS.contains(asked)
                ? (String) asked : PROTOCOL_VERSIONS.get(0);
        JSONObject result = new JSONObject()
                .put("protocolVersion", version)
                .put("capabilities", new JSONObject().put("tools", new JSONObject().put("listChanged", false)))
                .put("serverInfo", new JSONObject()
                        .put("name", "overdrive")
                        .put("title", "OverDrive")
                        .put("version", serverVersion))
                .put("instructions", McpInstructions.TEXT + "\n\n" + accessNote(ctx.tokenScope, controlAllowed()));
        audit(ctx, "initialize", null, true, null, started, clientSummary(params, version));
        return result;
    }

    /**
     * This token's own access, after the fixed setup note: an agent can't tell "read-only token" from "control
     * switched off" by itself, and the owner may change either later on the car's Muse page.
     */
    static String accessNote(McpScope scope, boolean controlAllowed) {
        String now;
        if (scope != McpScope.CONTROL) {
            now = "This token is read-only, so tools/list shows only the read tools. The owner can switch this same"
                    + " token to Read + control on the car's Muse page; no new token is needed.";
        } else if (controlAllowed) {
            now = "This token is Read + control and vehicle control is on, so the control tools can run (the owner's"
                    + " Face ID / fingerprint lock or a service visit can still refuse some).";
        } else {
            now = "This token is Read + control, but vehicle control is switched off on the car, so the control"
                    + " tools answer control_disabled until the owner turns on \"Allow vehicle control\".";
        }
        return now + " If the owner changes this token's access or that switch, call tools/list again.";
    }

    private JSONObject listTools(McpCallContext ctx) throws JSONException {
        JSONArray tools = new JSONArray();
        for (McpTool tool : McpToolRegistry.visibleTo(ctx.tokenScope)) {
            try {
                tools.put(describe(tool));
            } catch (Throwable t) {
                log("MCP: left a tool out of tools/list: " + t.getClass().getName());
            }
        }
        return new JSONObject().put("tools", tools);
    }

    /** One {@code tools/list} entry. */
    static JSONObject describe(McpTool tool) throws JSONException {
        String title = tool.title();
        JSONObject schema = tool.inputSchema();
        return new JSONObject()
                .put("name", tool.name())
                .put("title", title)
                .put("description", tool.description())
                .put("inputSchema", schema != null ? schema : McpSchema.empty())
                .put("annotations", new JSONObject()
                        .put("title", title)
                        .put("readOnlyHint", tool.readOnly())
                        .put("destructiveHint", tool.destructive())
                        .put("idempotentHint", tool.idempotent())
                        .put("openWorldHint", false));
    }

    private Reply callTool(Object id, JSONObject params, McpCallContext ctx, long started) {
        Object nameValue = params.opt("name");
        if (!(nameValue instanceof String) || ((String) nameValue).isEmpty()) {
            return new Reply(200, error(id, INVALID_PARAMS,
                    "Invalid params: tools/call needs \"name\", the tool's name."));
        }
        String name = (String) nameValue;
        McpTool tool = McpToolRegistry.find(name);
        if (tool == null) {
            audit(ctx, "tools/call", printable(name, 48), false, McpErrors.NOT_FOUND, started, null);
            return new Reply(200, error(id, INVALID_PARAMS, "Unknown tool: " + printable(name, 48)
                    + ". Call tools/list for the tools this token can use."));
        }
        McpToolResult result;
        JSONObject callResult;
        try {
            result = refusal(tool, ctx);
            if (result == null) result = run(tool, params.opt("arguments"), ctx);
            callResult = result.toCallToolResult();
        } catch (Throwable t) {
            log("MCP: " + name + " failed: " + t.getClass().getName());
            result = internal();
            callResult = result.toCallToolResult();
        }
        boolean ok = !result.isError();
        if (ok && isControl(tool)) {
            try {
                env.controlDone(ctx.tokenLabel, tool.title(), result.auditSummary());
            } catch (Throwable t) {
                log("MCP: the control notice for " + name + " failed: " + t.getClass().getName());
            }
        }
        audit(ctx, "tools/call", name, ok, result.errorCode(), started, result.auditSummary());
        log("MCP: " + name + " for token " + printable(ctx.tokenId, 24) + " -> "
                + (ok ? "ok" : result.errorCode()) + " (" + Math.max(0, env.nowMs() - started) + " ms)");
        return new Reply(200, result(id, callResult));
    }

    /** Scope, "Allow vehicle control", a service visit, then the token's rate limit: null when the tool may run. */
    private McpToolResult refusal(McpTool tool, McpCallContext ctx) {
        boolean control = isControl(tool);
        if (control && ctx.tokenScope != McpScope.CONTROL) {
            return McpToolResult.error(McpErrors.SCOPE_DENIED, "This token is read-only, so it can't run vehicle"
                    + " controls. The owner can switch this same token to Read + control on the car's Muse page (no"
                    + " new token needed); then call tools/list again.");
        }
        if (control && !controlAllowed()) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED, "Vehicle control is switched off for agents"
                    + " on this car (\"Allow vehicle control\" in OverDrive). Only the owner can turn it on.");
        }
        if (control && serviceVisit()) {
            return McpToolResult.error(McpErrors.CONTROL_DISABLED,
                    "Vehicle control for agents is paused during a service visit.");
        }
        long waitMs = acquire(ctx.tokenId, bucketOf(tool), env.nowMs());
        if (waitMs > 0) {
            int retryAfterSec = retryAfterSec(waitMs);
            return McpToolResult.error(McpErrors.RATE_LIMITED, "Too many calls of this kind from this token. Try"
                    + " again in " + retryAfterSec + " s.", retryDetails(retryAfterSec));
        }
        return null;
    }

    private McpToolResult run(McpTool tool, Object arguments, McpCallContext ctx) {
        JSONObject args;
        if (arguments == null || arguments == JSONObject.NULL) {
            args = new JSONObject();
        } else if (arguments instanceof JSONObject) {
            args = (JSONObject) arguments;
        } else {
            return McpToolResult.error(McpErrors.INVALID_ARGUMENT, "\"arguments\" must be a JSON object.");
        }
        if (!callerBound()) {
            log("MCP: refused to run " + tool.name() + ": no agent request is bound to this thread");
            return internal();
        }
        try {
            McpToolResult result = tool.call(args, ctx);
            if (result != null) return result;
            log("MCP: " + tool.name() + " returned no result");
        } catch (McpArgs.Invalid invalid) {
            String message = invalid.getMessage();
            return McpToolResult.error(McpErrors.INVALID_ARGUMENT,
                    message == null || message.isEmpty() ? "Invalid arguments." : message);
        } catch (Throwable t) {
            if (t instanceof InterruptedException) Thread.currentThread().interrupt();
            // The class only: an exception's text can carry car data or a path.
            log("MCP: " + tool.name() + " failed: " + t.getClass().getName());
        }
        return internal();
    }

    private static McpToolResult internal() {
        return McpToolResult.error(McpErrors.INTERNAL, INTERNAL_MESSAGE);
    }

    private static boolean isControl(McpTool tool) {
        return tool.scope() != McpScope.READ;
    }

    private static String bucketOf(McpTool tool) {
        String bucket = tool.rateBucket();
        if (bucket != null && !bucket.isEmpty()) return bucket;
        return isControl(tool) ? McpRateLimiter.BUCKET_CONTROL : McpRateLimiter.BUCKET_READ;
    }

    /** Whole seconds, at least 1, for a wait of {@code waitMs}. */
    public static int retryAfterSec(long waitMs) {
        long seconds = (waitMs + 999L) / 1000L;
        return (int) Math.max(1L, Math.min(seconds, 3600L));
    }

    private static JSONObject retryDetails(int retryAfterSec) {
        try {
            return new JSONObject().put("retryAfterSec", retryAfterSec);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // Each failure of the car's own state reads here fails safe: control off or paused, rate limit not applied,
    // caller unbound.
    private boolean controlAllowed() {
        try {
            return env.controlAllowed();
        } catch (Throwable t) {
            log("MCP: vehicle control setting unreadable, treated as off: " + t.getClass().getName());
            return false;
        }
    }

    private boolean serviceVisit() {
        try {
            return env.serviceVisitActive();
        } catch (Throwable t) {
            log("MCP: service visit state unreadable, control paused: " + t.getClass().getName());
            return true;
        }
    }

    private long acquire(String key, String bucket, long nowMs) {
        try {
            return env.acquire(key, bucket, nowMs);
        } catch (Throwable t) {
            log("MCP: rate limiter failed, call allowed: " + t.getClass().getName());
            return 0L;
        }
    }

    private boolean callerBound() {
        try {
            return env.callerBound();
        } catch (Throwable t) {
            return false;
        }
    }

    private void audit(McpCallContext ctx, String method, String tool, boolean ok, String code, long started,
                       String summary) {
        try {
            env.audit(ctx.tokenId, ctx.tokenLabel, method, tool, ok, code, Math.max(0L, env.nowMs() - started),
                    ctx.link, summary);
        } catch (Throwable t) {
            log("MCP: activity log write failed: " + t.getClass().getName());
        }
    }

    private void log(String line) {
        try {
            env.log(line);
        } catch (Throwable ignored) {
            // Logging never fails a request.
        }
    }

    /** "Client Muse 1.0, protocol 2025-06-18" from initialize's clientInfo, in safe characters. */
    static String clientSummary(JSONObject params, String version) {
        JSONObject info = params.optJSONObject("clientInfo");
        String name = info == null ? "" : printable(info.optString("name", ""), 40);
        String clientVersion = info == null ? "" : printable(info.optString("version", ""), 24);
        String client = name.isEmpty() ? "" : "Client " + name + (clientVersion.isEmpty() ? "" : " " + clientVersion)
                + ", ";
        return client + "protocol " + version;
    }

    /** Agent text for a log line or an error message: letters, digits and a few marks, at most {@code max}. */
    static String printable(String s, int max) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(Math.min(s.length(), max));
        for (int i = 0; i < s.length() && out.length() < max; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == ' ' || c == '_' || c == '-' || c == '.' || c == '/' || c == ':' || c == '(' || c == ')'
                    || c == '+';
            out.append(ok ? c : '?');
        }
        return out.toString().trim();
    }

    /** One JSON value and nothing after it; a byte-order mark is skipped. */
    static Object parse(String body) throws JSONException {
        if (body == null) throw new JSONException("empty body");
        String text = body.startsWith("\uFEFF") ? body.substring(1) : body;
        JSONTokener tokener = new JSONTokener(text);
        Object value = tokener.nextValue();
        if (tokener.nextClean() != 0) throw new JSONException("data after the message");
        return value;
    }

    /** A JSON-RPC error response; {@code id} null when the request's id is unknown or unusable. */
    public static JSONObject error(Object id, int code, String message) {
        try {
            return new JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id == null ? JSONObject.NULL : id)
                    .put("error", new JSONObject().put("code", code).put("message", message));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static JSONObject result(Object id, JSONObject result) {
        try {
            return new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
