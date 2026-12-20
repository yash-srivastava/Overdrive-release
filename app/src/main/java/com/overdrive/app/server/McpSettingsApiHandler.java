package com.overdrive.app.server;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.mcp.McpAudit;
import com.overdrive.app.mcp.McpLinks;
import com.overdrive.app.mcp.McpRateLimiter;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpStore;
import com.overdrive.app.mcp.McpTool;
import com.overdrive.app.mcp.McpToolRegistry;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;

/**
 * The owner's agent (Muse) settings for the web page. HttpServer lets only a real browser session in, and
 * changes only from this site's own pages.
 * <pre>
 *   GET  /api/mcp/status             switches, links, endpoint, tokens (never their values), limits
 *   POST /api/mcp/settings           {enabled?, allowControl?}, answers with the status
 *   GET  /api/mcp/tools              what an agent can call
 *   POST /api/mcp/tokens             {label, scope: read|control, expiresInDays: 0|7|30|90|365}: the token, once
 *   POST /api/mcp/tokens/revoke      {id}
 *   POST /api/mcp/tokens/scope       {id, scope: read|control}: the same token, read-only or with control
 *   POST /api/mcp/tokens/revoke-all
 *   GET  /api/mcp/audit?limit=N      newest first (1..500, default 200)
 *   POST /api/mcp/audit/clear
 * </pre>
 * Turning agent access or vehicle control on, creating a token and giving a token control ask for the Face ID /
 * fingerprint step-up while that lock is on; turning off, making a token read-only and signing agents out never ask.
 */
public final class McpSettingsApiHandler {

    public static final String GUIDE_URL = "https://overdrive-5lc.pages.dev/guide/muse/";
    /** The step-up gate id the confirm sheet sees. */
    static final String GATE = "muse";
    static final int DEFAULT_AUDIT_LIMIT = 200;
    private static final int[] EXPIRY_DAYS = {0, 7, 30, 90, 365};
    private static final long DAY_SEC = 24L * 60L * 60L;

    private McpSettingsApiHandler() {}

    /** False when {@code path} (query allowed) isn't one of the routes above; then nothing was written. */
    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        if (method == null || path == null) return false;
        int q = path.indexOf('?');
        String route = q >= 0 ? path.substring(0, q) : path;
        String query = q >= 0 ? path.substring(q + 1) : "";
        switch (route) {
            case "/api/mcp/status":
                if (only("GET", method, out)) send(out, 200, status());
                return true;
            case "/api/mcp/settings":
                if (only("POST", method, out)) settings(body, out);
                return true;
            case "/api/mcp/tools":
                if (only("GET", method, out)) tools(out);
                return true;
            case "/api/mcp/tokens":
                if (only("POST", method, out)) createToken(body, out);
                return true;
            case "/api/mcp/tokens/revoke":
                if (only("POST", method, out)) revoke(body, out);
                return true;
            case "/api/mcp/tokens/scope":
                if (only("POST", method, out)) setTokenScope(body, out);
                return true;
            case "/api/mcp/tokens/revoke-all":
                if (only("POST", method, out)) revokeAll(out);
                return true;
            case "/api/mcp/audit":
                if (only("GET", method, out)) {
                    send(out, 200, new JSONObject().put("success", true)
                            .put("entries", McpAudit.list(auditLimit(query))));
                }
                return true;
            case "/api/mcp/audit/clear":
                if (only("POST", method, out)) {
                    if (McpAudit.clear()) {
                        log("Cleared the agent activity log");
                        send(out, 200, new JSONObject().put("success", true));
                    } else {
                        error(out, 503, "mcp.audit_clear_failed");
                    }
                }
                return true;
            default:
                return false;
        }
    }

    /** {@code GET /api/mcp/status}. */
    static JSONObject status() throws Exception {
        long now = System.currentTimeMillis() / 1000L;
        McpLinks.Snapshot links = McpLinks.current();
        JSONArray tokens = new JSONArray();
        for (McpStore.TokenInfo t : McpStore.list(now)) tokens.put(t.toJson());
        return new JSONObject()
                .put("success", true)
                .put("enabled", McpStore.isEnabled())
                .put("allowControl", McpStore.isControlAllowed())
                .put("lockOn", lockOn())
                .put("endpoint", links.endpointJson())
                .put("links", links.linksJson())
                .put("tokens", tokens)
                .put("maxTokens", McpStore.MAX_TOKENS)
                .put("limits", new JSONObject()
                        .put("readPerMin", McpRateLimiter.perMinute(McpRateLimiter.BUCKET_READ))
                        .put("controlPerMin", McpRateLimiter.perMinute(McpRateLimiter.BUCKET_CONTROL))
                        .put("cameraPerMin", McpRateLimiter.perMinute(McpRateLimiter.BUCKET_CAMERA)))
                .put("guideUrl", GUIDE_URL);
    }

    private static void settings(String body, OutputStream out) throws Exception {
        JSONObject req = parse(body);
        Object en = req == null ? null : req.opt("enabled");
        Object ctl = req == null ? null : req.opt("allowControl");
        if (req == null || !(en == null || en instanceof Boolean) || !(ctl == null || ctl instanceof Boolean)) {
            error(out, 400, "mcp.invalid_request");
            return;
        }
        Boolean enabled = (Boolean) en;
        Boolean allow = (Boolean) ctl;
        // Every "on" asks, whatever the switch reads now: a check-then-set could otherwise turn back on, unasked,
        // what the owner has just turned off. (The page sends true only when the owner turns a switch on.)
        if (Boolean.TRUE.equals(enabled) || Boolean.TRUE.equals(allow)) {
            // Access on while control stays allowed lets agents control the car: the confirm says so.
            boolean controlAfter = allow != null ? allow : McpStore.isControlAllowed();
            String what = Messages.get(controlAfter ? "stepup.allow_agent_control" : "stepup.turn_on_agent_access");
            if (!StepUpGate.requireWhenEnabled(GATE, what, out)) return;
        }
        // Off before on, so a change that half fails never leaves more switched on than was asked.
        boolean ok = true;
        if (Boolean.FALSE.equals(enabled)) ok &= McpStore.setEnabled(false);
        if (Boolean.FALSE.equals(allow)) ok &= McpStore.setControlAllowed(false);
        if (Boolean.TRUE.equals(enabled)) ok &= McpStore.setEnabled(true);
        if (Boolean.TRUE.equals(allow)) ok &= McpStore.setControlAllowed(true);
        if (!ok) {
            error(out, 503, "mcp.save_failed");
            return;
        }
        send(out, 200, status());
    }

    private static void tools(OutputStream out) throws Exception {
        JSONArray list = new JSONArray();
        try {
            for (McpTool t : McpToolRegistry.all()) {
                list.put(new JSONObject()
                        .put("name", t.name())
                        .put("title", t.title())
                        .put("scope", t.scope().wire)
                        .put("description", t.description()));
            }
        } catch (Throwable e) {
            log("Agent tool list unavailable: " + e.getClass().getSimpleName());
            error(out, 503, "mcp.tools_unavailable");
            return;
        }
        send(out, 200, new JSONObject().put("success", true).put("tools", list));
    }

    private static void createToken(String body, OutputStream out) throws Exception {
        JSONObject req = parse(body);
        if (req == null) {
            error(out, 400, "mcp.invalid_request");
            return;
        }
        Object rawLabel = req.opt("label");
        if (rawLabel != null && rawLabel != JSONObject.NULL && !(rawLabel instanceof String)) {
            error(out, 400, "mcp.invalid_request");
            return;
        }
        Object rawScope = req.opt("scope");
        McpScope scope = rawScope instanceof String ? McpScope.fromWire((String) rawScope) : null;
        if (scope == null) {
            error(out, 400, "mcp.invalid_scope");
            return;
        }
        int days = expiryDays(req.opt("expiresInDays"));
        if (days < 0) {
            error(out, 400, "mcp.invalid_expiry");
            return;
        }
        long now = System.currentTimeMillis() / 1000L;
        long expires = days == 0 ? 0L : now + days * DAY_SEC;
        // Full, or the clock is behind: say so before asking for Face ID / fingerprint.
        if (McpStore.list(now).size() >= McpStore.MAX_TOKENS) {
            error(out, 409, "mcp.token_limit", McpStore.MAX_TOKENS);
            return;
        }
        if (clockBehind(expires)) {
            error(out, 422, "mcp.clock_behind");
            return;
        }
        if (!StepUpGate.requireWhenEnabled(GATE, Messages.get("stepup.create_an_agent_token"), out)) return;
        // No label stays empty: the page shows its default name in the app language.
        String label = rawLabel instanceof String ? (String) rawLabel : "";
        McpStore.Created created = McpStore.create(label, scope, expires);
        if (created == null) {
            if (McpStore.list(now).size() >= McpStore.MAX_TOKENS) {
                error(out, 409, "mcp.token_limit", McpStore.MAX_TOKENS);
            } else if (clockBehind(expires)) {
                error(out, 422, "mcp.clock_behind");
            } else {
                error(out, 503, "mcp.token_unavailable");
            }
            return;
        }
        send(out, 200, new JSONObject()
                .put("success", true)
                .put("token", created.token)
                .put("info", created.info.toJson())
                .put("endpoint", McpLinks.current().endpointJson()));
    }

    private static void revoke(String body, OutputStream out) throws Exception {
        JSONObject req = parse(body);
        Object id = req == null ? null : req.opt("id");
        if (!(id instanceof String)) {
            error(out, 400, "mcp.invalid_request");
            return;
        }
        // An earlier sign-out still unsaved makes this its retry: 200 once it is written, never a 404. Over an
        // unreadable file the token can't be confirmed gone (it is kept out until the file reads again): 503.
        if (McpStore.revoke((String) id)) {
            send(out, 200, new JSONObject().put("success", true));
        } else if (McpStore.isUnreadable()) {
            error(out, 503, "mcp.storage_unavailable");
        } else if (McpStore.hasUnsavedChanges()) {
            error(out, 503, "mcp.revoke_not_saved");
        } else {
            error(out, 404, "mcp.token_not_found");
        }
    }

    private static void setTokenScope(String body, OutputStream out) throws Exception {
        JSONObject req = parse(body);
        String problem = scopeRequestProblem(req);
        if (problem != null) {
            error(out, 400, problem);
            return;
        }
        String id = (String) req.opt("id");
        McpScope scope = McpScope.fromWire((String) req.opt("scope"));
        long now = System.currentTimeMillis() / 1000L;
        if (scope == McpScope.CONTROL) {
            // Not listed: say so before asking for Face ID / fingerprint.
            boolean listed = false;
            for (McpStore.TokenInfo t : McpStore.list(now)) listed |= t.id.equals(id);
            if (!listed) {
                McpStore.ScopeChange.Outcome why = McpStore.isUnreadable()
                        ? McpStore.ScopeChange.Outcome.UNAVAILABLE : McpStore.ScopeChange.Outcome.NOT_FOUND;
                error(out, scopeStatus(why), scopeErrorKey(why));
                return;
            }
            // Control asks every time, like a new token; read-only never asks.
            if (!StepUpGate.requireWhenEnabled(GATE, Messages.get("stepup.allow_token_control"), out)) return;
        }
        McpStore.ScopeChange change = McpStore.setScope(id, scope, now);
        if (change.info != null) {
            boolean saved = change.outcome == McpStore.ScopeChange.Outcome.OK;
            McpAudit.record(change.info.id, change.info.label, "settings", null, saved, saved ? null : "not_saved",
                    0L, null, scope == McpScope.CONTROL ? "access set to read + control" : "access set to read-only");
        }
        int status = scopeStatus(change.outcome);
        if (status == 200) {
            send(out, 200, new JSONObject().put("success", true).put("info", change.info.toJson()));
        } else {
            error(out, status, scopeErrorKey(change.outcome));
        }
    }

    /** The 400 error key of a scope request, or null when it is one: {@code {id: string, scope: "read"|"control"}}. */
    public static String scopeRequestProblem(JSONObject req) {
        if (req == null || !(req.opt("id") instanceof String)) return "mcp.invalid_request";
        Object scope = req.opt("scope");
        return scope instanceof String && McpScope.fromWire((String) scope) != null ? null : "mcp.invalid_scope";
    }

    /**
     * The HTTP status for a scope change: 200, 404 when the token isn't live, else 503 (unavailable; not saved, so
     * read-only for now or still read-only).
     */
    public static int scopeStatus(McpStore.ScopeChange.Outcome outcome) {
        switch (outcome) {
            case OK: return 200;
            case NOT_FOUND: return 404;
            default: return 503;
        }
    }

    /** The error's Messages key, saying what holds now. */
    public static String scopeErrorKey(McpStore.ScopeChange.Outcome outcome) {
        switch (outcome) {
            case NOT_FOUND: return "mcp.token_not_found";
            case PENDING: return "mcp.scope_not_saved";
            case NOT_SAVED: return "mcp.scope_control_not_saved";
            default: return "mcp.scope_unavailable";
        }
    }

    private static void revokeAll(OutputStream out) throws Exception {
        int revoked = McpStore.revokeAll();
        if (revoked < 0) {
            error(out, 503, "mcp.revoke_not_saved");
            return;
        }
        send(out, 200, new JSONObject().put("success", true).put("revoked", revoked));
    }

    /** An expiring token at {@code expires} would already be over: the car's clock is behind a time it saw. */
    private static boolean clockBehind(long expires) {
        return expires != 0L && expires <= McpStore.latestSeenSec();
    }

    /** {@code expiresInDays}: 0, 7, 30, 90 or 365 (a JSON number or a string of digits), else -1. */
    public static int expiryDays(Object raw) {
        long days;
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || d != Math.rint(d) || Math.abs(d) > 1_000_000d) return -1;
            days = (long) d;
        } else if (raw instanceof String && ((String) raw).trim().matches("[0-9]{1,4}")) {
            days = Long.parseLong(((String) raw).trim());
        } else {
            return -1;
        }
        for (int allowed : EXPIRY_DAYS) {
            if (allowed == days) return allowed;
        }
        return -1;
    }

    /** {@code limit} from a query string, 1..500; 200 when absent or not a number. */
    public static int auditLimit(String query) {
        if (query == null) return DEFAULT_AUDIT_LIMIT;
        for (String pair : query.split("&")) {
            if (!pair.startsWith("limit=")) continue;
            String v = pair.substring("limit=".length()).trim();
            if (!v.matches("[0-9]{1,6}")) return DEFAULT_AUDIT_LIMIT;
            return Math.max(1, Math.min(McpAudit.CAPACITY, Integer.parseInt(v)));
        }
        return DEFAULT_AUDIT_LIMIT;
    }

    /** An empty body is {}; anything but a JSON object is null. */
    private static JSONObject parse(String body) {
        if (body == null || body.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean lockOn() {
        try {
            return StepUpGate.isEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean only(String want, String method, OutputStream out) throws Exception {
        if (want.equals(method)) return true;
        error(out, 405, "mcp.method_not_allowed");
        return false;
    }

    private static void send(OutputStream out, int status, JSONObject json) throws Exception {
        HttpResponse.sendJsonNoCors(out, status, json.toString());
    }

    private static void error(OutputStream out, int status, String key, Object... args) throws Exception {
        send(out, status, new JSONObject().put("success", false).put("error", Messages.get(key, args)));
    }

    private static void log(String message) {
        CameraDaemon.log("MCP: " + message);
    }
}
