package com.overdrive.app.server;

import com.overdrive.app.mcp.McpAudit;
import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpDispatcher;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpEvents;
import com.overdrive.app.mcp.McpRateLimiter;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpStore;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * {@code /mcp}: an agent (Muse) on the owner's HTTPS tunnel, MCP Streamable HTTP in stateless JSON mode. Checked
 * in this order: the car's own plain-HTTP networks, body size, Origin, method, the kill switch, the agent token
 * ({@code Authorization: Bearer} only, never a session, cookie or the loopback tier) and the car-wide rate limit.
 * Then the caller is bound, so StepUpGate sees this remote request, and {@link McpDispatcher} takes the message.
 * A token value is never logged.
 */
final class McpHttpHandler {

    static final String PATH = "/mcp";
    static final int MAX_BODY_BYTES = 64 * 1024;
    static final String DISABLED_MESSAGE = "Agent access is switched off on the car";
    static final String WWW_AUTHENTICATE = "Bearer realm=\"OverDrive\", error=\"invalid_token\"";

    /** Activity-log codes of the refusals made here (also McpErrors.DISABLED and McpErrors.RATE_LIMITED). */
    static final String REFUSED_OFF_LINK = "off_link";
    static final String REFUSED_TOO_LARGE = "too_large";
    static final String REFUSED_ORIGIN = "origin";
    static final String REFUSED_TOKEN = "invalid_token";

    private static final long REFUSAL_LOG_INTERVAL_MS = 60_000L;
    private static final long AUTH_WINDOW_MS = 60_000L;
    private static final long BURST_ALERT_INTERVAL_MS = 10 * 60_000L;

    /** The request as HttpServer read its head. */
    static final class Request {
        final String method;
        final boolean socketLoopback;
        /** The declared Content-Length; -1 for a chunked body. */
        final long contentLength;
        /** Raw header values, null when absent. */
        final String authorization;
        final String origin;
        final String host;
        final String forwardedHost;
        final String protocolVersion;
        /** A PROXY v1 preamble (Tailscale serve) and Cf-Ray / Cf-Connecting-Ip: for the activity log only. */
        final boolean proxyProtocol;
        final boolean cloudflare;

        Request(String method, boolean socketLoopback, long contentLength, String authorization, String origin,
                String host, String forwardedHost, String protocolVersion, boolean proxyProtocol,
                boolean cloudflare) {
            this.method = method;
            this.socketLoopback = socketLoopback;
            this.contentLength = contentLength;
            this.authorization = authorization;
            this.origin = origin;
            this.host = host;
            this.forwardedHost = forwardedHost;
            this.protocolVersion = protocolVersion;
            this.proxyProtocol = proxyProtocol;
            this.cloudflare = cloudflare;
        }
    }

    /** Reads the body once, at most {@code maxBytes}; a chunked body past it throws HeadException 413. */
    interface BodyReader {
        String read(int maxBytes) throws IOException;
    }

    /** A token McpStore accepted. */
    static final class Agent {
        final String id;
        final String label;
        final McpScope scope;

        Agent(String id, String label, McpScope scope) {
            this.id = id;
            this.label = label;
            this.scope = scope;
        }
    }

    /** The car behind the checks; tests pass a fake. */
    interface Env extends McpDispatcher.Env {
        boolean enabled();

        /** McpStore.authenticate: null refuses. */
        Agent authenticate(String bearer, String link, long nowSec);

        void authFailureBurst(int count);

        long wallMs();

        String serverVersion();
    }

    private final Env env;
    private final McpDispatcher dispatcher;
    private final Throttle refusals = new Throttle(REFUSAL_LOG_INTERVAL_MS);
    private final Object authLock = new Object();
    private long authWindowStartMs;
    private int authWindowFailures;
    private boolean burstAlerted;
    private long burstAlertedAtMs;

    McpHttpHandler(Env env) {
        this.env = env;
        this.dispatcher = new McpDispatcher(env.serverVersion(), env);
    }

    private static volatile McpHttpHandler live;

    static McpHttpHandler live() {
        McpHttpHandler h = live;
        if (h == null) {
            synchronized (McpHttpHandler.class) {
                h = live;
                if (h == null) live = h = new McpHttpHandler(new LiveEnv());
            }
        }
        return h;
    }

    /** Tests only: the handler HttpServer uses (null restores the daemon's own). */
    static void setLiveForTest(McpHttpHandler handler) {
        live = handler;
    }

    /** The target of a request line ("POST /mcp HTTP/1.1" gives "/mcp"), or null. */
    static String requestTarget(String requestLine) {
        if (requestLine == null) return null;
        int sp = requestLine.indexOf(' ');
        if (sp <= 0) return null;
        int end = requestLine.indexOf(' ', sp + 1);
        String target = end < 0 ? requestLine.substring(sp + 1) : requestLine.substring(sp + 1, end);
        return target.isEmpty() ? null : target;
    }

    /** The request is for /mcp (any method, any query). */
    static boolean isMcpRequestLine(String requestLine) {
        String target = requestTarget(requestLine);
        if (target == null) return false;
        int q = target.indexOf('?');
        return PATH.equals(q >= 0 ? target.substring(0, q) : target);
    }

    /**
     * Answers one request on {@code out}. {@code bindCaller} gets the body and binds the HTTP caller, after the
     * token is verified and before any tool runs. An IOException is the peer going away; nothing is written then.
     */
    void handle(Request r, BodyReader reader, OutputStream out, Consumer<String> bindCaller) throws IOException {
        Outcome o;
        try {
            o = decide(r, reader, bindCaller);
        } catch (HttpRequestHead.HeadException bad) {
            o = Outcome.rpc(bad.status, McpDispatcher.SERVER_ERROR, "The request body is incomplete or malformed.");
        } catch (IOException gone) {
            throw gone;
        } catch (Throwable t) {
            log("MCP: request failed: " + t.getClass().getName());
            o = Outcome.rpc(500, McpDispatcher.INTERNAL_ERROR, "Internal error on the car.");
        }
        write(out, o.status, o.json, o.headers, "HEAD".equals(r.method));
    }

    private Outcome decide(Request r, BodyReader reader, Consumer<String> bindCaller) throws IOException {
        long now = env.nowMs();
        String link = linkOf(r.proxyProtocol, r.cloudflare, r.host, r.forwardedHost);
        // Plain HTTP on the car's own Wi-Fi or hotspot: agents come through the owner's tunnel, over loopback.
        if (!r.socketLoopback) {
            refused(REFUSED_OFF_LINK, null, link, now, "a plain-HTTP request on the car's own network");
            return Outcome.rpc(403, McpDispatcher.SERVER_ERROR,
                    "Plain HTTP on the car's own network is refused. Use the car's HTTPS link.");
        }
        if (r.contentLength > MAX_BODY_BYTES) {
            refused(REFUSED_TOO_LARGE, null, link, now, "a body over 64 KB");
            return tooLarge();
        }
        String body;
        try {
            body = reader.read(MAX_BODY_BYTES);
        } catch (HttpRequestHead.HeadException bad) {
            if (bad.status != 413) throw bad;
            refused(REFUSED_TOO_LARGE, null, link, now, "a body over 64 KB");
            return tooLarge();
        }
        if (!GenAiRequestSecurity.isAllowedOrigin(r.origin, r.host, r.forwardedHost)) {
            refused(REFUSED_ORIGIN, null, link, now, "a web page's request");
            return Outcome.rpc(403, McpDispatcher.SERVER_ERROR, "Requests from web pages are refused.");
        }
        if (!"POST".equals(r.method)) {
            return Outcome.rpc(405, McpDispatcher.SERVER_ERROR,
                    "Use POST: this server answers in JSON, with no event stream and no sessions.")
                    .header("Allow: POST");
        }
        if (!enabled()) {
            refused(McpErrors.DISABLED, null, link, now, "a request while agent access is switched off");
            return Outcome.rpc(403, McpDispatcher.DISABLED, DISABLED_MESSAGE);
        }
        String bearer = bearerToken(r.authorization);
        Agent agent = bearer == null ? null : authenticate(bearer, link);
        if (agent == null) return refuseToken(link, now);
        long waitMs = acquire(McpRateLimiter.KEY_CAR, McpRateLimiter.BUCKET_CAR, now);
        if (waitMs > 0) {
            refused(McpErrors.RATE_LIMITED, agent, link, now, "a request over the car's rate limit");
            int retryAfterSec = McpDispatcher.retryAfterSec(waitMs);
            return Outcome.rpc(429, McpDispatcher.SERVER_ERROR,
                    "Too many requests to this car. Retry after " + retryAfterSec + " s.")
                    .header("Retry-After: " + retryAfterSec);
        }
        // Bound before any tool can run: StepUpGate treats a thread without a caller as exempt.
        bindCaller.accept(body);
        McpCallContext ctx = new McpCallContext(agent.id, agent.label, agent.scope, link, env.wallMs());
        McpDispatcher.Reply reply = dispatcher.handle(body, ctx, r.protocolVersion);
        return new Outcome(reply.status, reply.body == null ? null : reply.body.toString());
    }

    private static Outcome tooLarge() {
        return Outcome.rpc(413, McpDispatcher.SERVER_ERROR, "The request body is over 64 KB.");
    }

    /** 401, or 429 while failed checks are over the car's auth_fail budget; the owner hears about a burst. */
    private Outcome refuseToken(String link, long now) {
        long waitMs = acquire(McpRateLimiter.KEY_CAR, McpRateLimiter.BUCKET_AUTH_FAIL, now);
        int recent;
        boolean alert = false;
        synchronized (authLock) {
            if (authWindowFailures == 0 || now - authWindowStartMs >= AUTH_WINDOW_MS) {
                authWindowStartMs = now;
                authWindowFailures = 0;
            }
            recent = ++authWindowFailures;
            if (waitMs > 0 && (!burstAlerted || now - burstAlertedAtMs >= BURST_ALERT_INTERVAL_MS)) {
                burstAlerted = true;
                burstAlertedAtMs = now;
                alert = true;
            }
        }
        if (alert) {
            try {
                env.authFailureBurst(recent);
            } catch (Throwable t) {
                log("MCP: the failed-token alert failed: " + t.getClass().getName());
            }
        }
        refused(REFUSED_TOKEN, null, link, now, "a missing, invalid, expired or revoked token");
        if (waitMs > 0) {
            int retryAfterSec = McpDispatcher.retryAfterSec(waitMs);
            return Outcome.rpc(429, McpDispatcher.SERVER_ERROR,
                    "Too many requests with a bad token. Retry after " + retryAfterSec + " s.")
                    .header("Retry-After: " + retryAfterSec);
        }
        return Outcome.rpc(401, McpDispatcher.SERVER_ERROR,
                "Missing, invalid, expired or revoked token. Ask the car's owner for a new agent token.")
                .header("WWW-Authenticate: " + WWW_AUTHENTICATE);
    }

    /** One log line and one activity entry per kind (and token) a minute, counting the ones left out. */
    private void refused(String code, Agent agent, String link, long now, String what) {
        int dropped = refusals.pass(code + (agent == null ? "" : "|" + agent.id), now);
        if (dropped < 0) return;
        String more = dropped > 0 ? " (+" + dropped + " more)" : "";
        log("MCP: refused " + what + " via " + link + more);
        try {
            env.audit(agent == null ? null : agent.id, agent == null ? null : agent.label, "http", null, false,
                    code, 0L, link, "Refused " + what + more);
        } catch (Throwable t) {
            log("MCP: activity log write failed: " + t.getClass().getName());
        }
    }

    // The car's own state read here fails safe: switched off, token refused, rate limit not applied.
    private boolean enabled() {
        try {
            return env.enabled();
        } catch (Throwable t) {
            log("MCP: agent access setting unreadable, treated as off: " + t.getClass().getName());
            return false;
        }
    }

    private Agent authenticate(String bearer, String link) {
        try {
            Agent agent = env.authenticate(bearer, link, env.wallMs() / 1000L);
            return agent == null || agent.id == null || agent.scope == null ? null : agent;
        } catch (Throwable t) {
            log("MCP: token check failed: " + t.getClass().getName());
            return null;
        }
    }

    private long acquire(String key, String bucket, long nowMs) {
        try {
            return env.acquire(key, bucket, nowMs);
        } catch (Throwable t) {
            log("MCP: rate limiter failed, request allowed: " + t.getClass().getName());
            return 0L;
        }
    }

    private void log(String line) {
        try {
            env.log(line);
        } catch (Throwable ignored) {
            // Logging never fails a request.
        }
    }

    /** The credential of {@code Authorization: Bearer <token>} (the scheme in any case), or null. */
    static String bearerToken(String authorization) {
        if (authorization == null) return null;
        String a = authorization.trim();
        if (a.length() < 8 || !a.regionMatches(true, 0, "Bearer", 0, 6)) return null;
        char sep = a.charAt(6);
        if (sep != ' ' && sep != '\t') return null;
        String token = a.substring(7).trim();
        if (token.isEmpty() || token.length() > 256) return null;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~' || c == '+' || c == '/' || c == '=';
            if (!ok) return null;
        }
        return token;
    }

    /** How the request reached the car, for the activity log only: never a security decision. */
    static String linkOf(boolean proxyProtocol, boolean cloudflare, String host, String forwardedHost) {
        if (proxyProtocol) return McpCallContext.LINK_TAILSCALE;
        if (cloudflare) return McpCallContext.LINK_CLOUDFLARED;
        String forwarded = bareHost(forwardedHost);
        String direct = bareHost(host);
        if (forwarded.endsWith(".share.zrok.io") || direct.endsWith(".share.zrok.io")) {
            return McpCallContext.LINK_ZROK;
        }
        if (forwarded.endsWith(".ts.net") || direct.endsWith(".ts.net")) return McpCallContext.LINK_TAILSCALE;
        return McpCallContext.LINK_LOCAL;
    }

    /** Lower-case host without port, first of a list, no trailing dot; "" when absent. */
    static String bareHost(String host) {
        if (host == null) return "";
        String h = host.trim().toLowerCase(Locale.ROOT);
        int comma = h.indexOf(',');
        if (comma >= 0) h = h.substring(0, comma).trim();
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(1, end) : "";
        }
        int colon = h.indexOf(':');
        if (colon >= 0) h = h.substring(0, colon);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h;
    }

    /** One response; the stream above stamps X-OverDrive: 1. No CORS: a web page gets nothing here. */
    static void write(OutputStream out, int status, String json, String extraHeaders, boolean headOnly)
            throws IOException {
        byte[] body = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder(384)
                .append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        if (json != null) head.append("Content-Type: application/json\r\n");
        head.append("Cache-Control: no-store\r\n").append(HttpResponse.SECURITY_HEADERS);
        if (extraHeaders != null) head.append(extraHeaders);
        head.append("Content-Length: ").append(body.length).append("\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        if (!headOnly) out.write(body);
        out.flush();
    }

    static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            default: return "Error";
        }
    }

    private static final class Outcome {
        final int status;
        /** Null for an empty body. */
        final String json;
        String headers;

        Outcome(int status, String json) {
            this.status = status;
            this.json = json;
        }

        static Outcome rpc(int status, int code, String message) {
            return new Outcome(status, McpDispatcher.error(null, code, message).toString());
        }

        Outcome header(String line) {
            headers = (headers == null ? "" : headers) + line + "\r\n";
            return this;
        }
    }

    /** At most one event per key per interval; counts the ones it drops. */
    static final class Throttle {
        private final long intervalMs;
        private final Map<String, long[]> seen = new HashMap<>();

        Throttle(long intervalMs) {
            this.intervalMs = intervalMs;
        }

        /** -1 to drop this event, else how many were dropped since the last one let through. */
        synchronized int pass(String key, long nowMs) {
            long[] s = seen.get(key);
            if (s != null && nowMs - s[0] < intervalMs) {
                s[1]++;
                return -1;
            }
            if (s == null && seen.size() >= 64) seen.clear();
            int dropped = s == null ? 0 : (int) Math.min(Integer.MAX_VALUE, s[1]);
            seen.put(key, new long[] {nowMs, 0L});
            return dropped;
        }
    }

    /** The daemon's own store, limiter, activity log and notices. */
    private static final class LiveEnv implements Env {
        @Override public boolean enabled() {
            return McpStore.isEnabled();
        }

        @Override public Agent authenticate(String bearer, String link, long nowSec) {
            McpStore.TokenInfo info = McpStore.authenticate(bearer, link, nowSec);
            return info == null ? null : new Agent(info.id, info.label, info.scope);
        }

        @Override public void authFailureBurst(int count) {
            McpEvents.authFailureBurst(count);
        }

        @Override public long wallMs() {
            return System.currentTimeMillis();
        }

        @Override public String serverVersion() {
            return com.overdrive.app.BuildConfig.VERSION_NAME;
        }

        @Override public boolean controlAllowed() {
            return McpStore.isControlAllowed();
        }

        @Override public boolean serviceVisitActive() {
            // The same state VehicleControlApiHandler.refusedDuringServiceVisit reads.
            return com.overdrive.app.config.ServiceVisit.isHidden();
        }

        @Override public long acquire(String key, String bucket, long nowMs) {
            return McpRateLimiter.acquire(key, bucket, nowMs);
        }

        @Override public void audit(String tokenId, String label, String method, String tool, boolean ok,
                                    String code, long latencyMs, String link, String summary) {
            McpAudit.record(tokenId, label, method, tool, ok, code, latencyMs, link, summary);
        }

        @Override public void controlDone(String tokenLabel, String toolTitle, String summary) {
            McpEvents.controlDone(tokenLabel, toolTitle, summary);
        }

        @Override public boolean callerBound() {
            return HttpServer.mcpCallerBound();
        }

        @Override public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }

        @Override public void log(String line) {
            com.overdrive.app.daemon.CameraDaemon.log(line);
        }
    }
}
