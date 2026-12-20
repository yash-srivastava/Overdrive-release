package com.overdrive.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** JSON-RPC over POST /mcp: versions, ids, notifications, refusals, and the checks before a tool runs. */
public class McpDispatcherTest {

    interface Body {
        McpToolResult run(JSONObject args, McpCallContext ctx) throws Exception;
    }

    static final class FakeTool implements McpTool {
        final String name;
        final McpScope scope;
        final String bucket;
        Body body = (args, ctx) -> McpToolResult.ok(new JSONObject().put("done", true)).audit("did it");
        int calls;
        JSONObject lastArgs;
        boolean boundWhenCalled;
        FakeEnv env;

        FakeTool(String name, McpScope scope, String bucket) {
            this.name = name;
            this.scope = scope;
            this.bucket = bucket;
        }

        @Override public String name() {
            return name;
        }

        @Override public String title() {
            return "Title of " + name;
        }

        @Override public String description() {
            return "Does " + name + ".";
        }

        @Override public JSONObject inputSchema() {
            return McpSchema.object().integer("level", "Level", 0, 3).build();
        }

        @Override public McpScope scope() {
            return scope;
        }

        @Override public String rateBucket() {
            return bucket != null ? bucket : McpTool.super.rateBucket();
        }

        @Override public McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception {
            calls++;
            lastArgs = args;
            boundWhenCalled = env != null && env.bound;
            return body.run(args, ctx);
        }
    }

    static final class FakeEnv implements McpDispatcher.Env {
        boolean controlAllowed = true;
        boolean serviceVisit;
        boolean visitUnreadable;
        long waitMs;
        boolean bound = true;
        long now = 1_000_000L;
        final List<String> acquired = new ArrayList<>();
        final List<Object[]> audits = new ArrayList<>();
        final List<String[]> controls = new ArrayList<>();
        final List<String> logs = new ArrayList<>();

        @Override public boolean controlAllowed() {
            return controlAllowed;
        }

        @Override public boolean serviceVisitActive() {
            if (visitUnreadable) throw new IllegalStateException("visit state unreadable");
            return serviceVisit;
        }

        @Override public long acquire(String key, String bucket, long nowMs) {
            acquired.add(key + "|" + bucket);
            return waitMs;
        }

        @Override public void audit(String tokenId, String label, String method, String tool, boolean ok,
                                    String code, long latencyMs, String link, String summary) {
            audits.add(new Object[] {tokenId, label, method, tool, ok, code, latencyMs, link, summary});
        }

        @Override public void controlDone(String tokenLabel, String toolTitle, String summary) {
            controls.add(new String[] {tokenLabel, toolTitle, summary});
        }

        @Override public boolean callerBound() {
            return bound;
        }

        @Override public long nowMs() {
            return now;
        }

        @Override public void log(String line) {
            logs.add(line);
        }
    }

    private final FakeEnv env = new FakeEnv();
    private final McpDispatcher dispatcher = new McpDispatcher("9.9-test", env);
    private final FakeTool readTool = new FakeTool("read_thing", McpScope.READ, null);
    private final FakeTool cameraTool = new FakeTool("camera_thing", McpScope.READ, "camera");
    private final FakeTool controlTool = new FakeTool("control_thing", McpScope.CONTROL, null);
    private final McpCallContext readToken = new McpCallContext("tokread", "Muse read", McpScope.READ, "zrok", 0L);
    private final McpCallContext controlToken =
            new McpCallContext("tokctl", "Muse", McpScope.CONTROL, "cloudflared", 0L);

    @Before public void installTools() {
        readTool.env = env;
        cameraTool.env = env;
        controlTool.env = env;
        McpToolRegistry.setForTest(Arrays.<McpTool>asList(readTool, cameraTool, controlTool));
    }

    @After public void restoreTools() {
        McpToolRegistry.setForTest(null);
    }

    private static String rpc(Object id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\""
                + (params == null ? "" : ",\"params\":" + params) + "}";
    }

    private McpDispatcher.Reply send(McpCallContext ctx, String body) {
        return dispatcher.handle(body, ctx, null);
    }

    private JSONObject callResult(McpCallContext ctx, String tool, String args) throws Exception {
        McpDispatcher.Reply reply = send(ctx, rpc(3, "tools/call",
                "{\"name\":\"" + tool + "\"" + (args == null ? "" : ",\"arguments\":" + args) + "}"));
        assertEquals(200, reply.status);
        return reply.body.getJSONObject("result");
    }

    private static String errorCode(JSONObject callResult) throws Exception {
        assertTrue(callResult.getBoolean("isError"));
        return callResult.getJSONObject("structuredContent").getJSONObject("error").getString("code");
    }

    @Test public void initializeEchoesASupportedVersionAndOtherwiseAnswersTheNewest() throws Exception {
        for (String version : McpDispatcher.PROTOCOL_VERSIONS) {
            McpDispatcher.Reply reply = send(readToken, rpc(1, "initialize",
                    "{\"protocolVersion\":\"" + version + "\",\"capabilities\":{},"
                            + "\"clientInfo\":{\"name\":\"Muse\",\"version\":\"1.0\"}}"));
            assertEquals(200, reply.status);
            assertEquals(version, reply.body.getJSONObject("result").getString("protocolVersion"));
        }
        assertEquals("2025-11-25", send(readToken, rpc(1, "initialize", "{\"protocolVersion\":\"1999-01-01\"}"))
                .body.getJSONObject("result").getString("protocolVersion"));
        assertEquals("2025-11-25", send(readToken, rpc(1, "initialize", null))
                .body.getJSONObject("result").getString("protocolVersion"));
        assertEquals(Arrays.asList("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"),
                McpDispatcher.PROTOCOL_VERSIONS);
    }

    @Test public void initializeTellsTheAgentItsOwnAccess() throws Exception {
        String read = send(readToken, rpc(1, "initialize", null)).body.getJSONObject("result").getString("instructions");
        assertTrue(read.startsWith(McpInstructions.TEXT));
        assertTrue(read, read.contains("This token is read-only"));
        assertTrue(read, read.contains("no new token is needed"));
        assertTrue(read, read.contains("call tools/list again"));
        String on = send(controlToken, rpc(2, "initialize", null)).body.getJSONObject("result").getString("instructions");
        assertTrue(on, on.contains("This token is Read + control and vehicle control is on"));
        env.controlAllowed = false;
        String off = send(controlToken, rpc(3, "initialize", null)).body.getJSONObject("result").getString("instructions");
        assertTrue(off, off.contains("vehicle control is switched off on the car"));
        assertTrue(off, off.contains("control_disabled"));
        for (String note : new String[] {McpDispatcher.accessNote(McpScope.READ, true),
                McpDispatcher.accessNote(McpScope.CONTROL, true), McpDispatcher.accessNote(McpScope.CONTROL, false)}) {
            assertTrue("short enough to sit after the setup note: " + note.length(), note.length() < 400);
        }
    }

    @Test public void initializeDescribesTheServerAndIsAudited() throws Exception {
        JSONObject reply = send(controlToken, rpc(1, "initialize",
                "{\"protocolVersion\":\"2025-06-18\",\"clientInfo\":{\"name\":\"Muse\",\"version\":\"2.1\"}}")).body;
        assertEquals("2.0", reply.getString("jsonrpc"));
        assertEquals(1, reply.getInt("id"));
        JSONObject result = reply.getJSONObject("result");
        assertFalse(result.getJSONObject("capabilities").getJSONObject("tools").getBoolean("listChanged"));
        JSONObject server = result.getJSONObject("serverInfo");
        assertEquals("overdrive", server.getString("name"));
        assertEquals("OverDrive", server.getString("title"));
        assertEquals("9.9-test", server.getString("version"));
        assertEquals(McpInstructions.TEXT + "\n\n" + McpDispatcher.accessNote(McpScope.CONTROL, true),
                result.getString("instructions"));

        assertEquals(1, env.audits.size());
        Object[] audit = env.audits.get(0);
        assertEquals("tokctl", audit[0]);
        assertEquals("Muse", audit[1]);
        assertEquals("initialize", audit[2]);
        assertNull(audit[3]);
        assertEquals(Boolean.TRUE, audit[4]);
        assertEquals("cloudflared", audit[7]);
        assertTrue(String.valueOf(audit[8]), String.valueOf(audit[8]).contains("Muse 2.1"));
        assertTrue(String.valueOf(audit[8]).contains("2025-06-18"));
    }

    @Test public void idsAreEchoedExactly() throws Exception {
        assertEquals("abc-1", send(readToken, rpc("\"abc-1\"", "ping", null)).body.getString("id"));
        assertEquals(7, send(readToken, rpc(7, "ping", null)).body.getInt("id"));
        assertEquals(1234567890123L, send(readToken, rpc(1234567890123L, "ping", null)).body.getLong("id"));
        assertEquals(0, send(readToken, rpc(1, "ping", null)).body.getJSONObject("result").length());
    }

    @Test public void nullObjectArrayAndBooleanIdsAreInvalidRequests() throws Exception {
        for (String id : new String[] {"null", "{}", "[1]", "true"}) {
            McpDispatcher.Reply reply = send(readToken, rpc(id, "ping", null));
            assertEquals(id, 400, reply.status);
            assertEquals(id, McpDispatcher.INVALID_REQUEST, reply.body.getJSONObject("error").getInt("code"));
            assertTrue(id, reply.body.isNull("id"));
        }
    }

    @Test public void unknownMethodsAreMethodNotFoundWithTheirId() throws Exception {
        McpDispatcher.Reply reply = send(readToken, rpc(9, "resources/list", null));
        assertEquals(200, reply.status);
        assertEquals(9, reply.body.getInt("id"));
        assertEquals(McpDispatcher.METHOD_NOT_FOUND, reply.body.getJSONObject("error").getInt("code"));
        assertTrue(env.audits.isEmpty());
    }

    @Test public void notificationsAndClientResponsesGetNoResponse() {
        for (String body : new String[] {
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"control_thing\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"result\":{}}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"error\":{\"code\":-1,\"message\":\"no\"}}"}) {
            McpDispatcher.Reply reply = send(controlToken, body);
            assertEquals(body, 202, reply.status);
            assertNull(body, reply.body);
        }
        assertEquals("a notification never runs a tool", 0, controlTool.calls);
        assertTrue(env.audits.isEmpty());
    }

    @Test public void batchesAreRefused() throws Exception {
        McpDispatcher.Reply reply = send(readToken, "[" + rpc(1, "ping", null) + "]");
        assertEquals(400, reply.status);
        assertEquals(McpDispatcher.INVALID_REQUEST, reply.body.getJSONObject("error").getInt("code"));
        assertTrue(reply.body.isNull("id"));
    }

    @Test public void unparseableBodiesAreParseErrors() throws Exception {
        for (String body : new String[] {null, "", "   ", "{not json", rpc(1, "ping", null) + " {}"}) {
            McpDispatcher.Reply reply = send(readToken, body);
            assertEquals(String.valueOf(body), 400, reply.status);
            assertEquals(String.valueOf(body), McpDispatcher.PARSE_ERROR,
                    reply.body.getJSONObject("error").getInt("code"));
        }
        McpDispatcher.Reply scalar = send(readToken, "\"just text\"");
        assertEquals(400, scalar.status);
        assertEquals(McpDispatcher.INVALID_REQUEST, scalar.body.getJSONObject("error").getInt("code"));
        assertEquals("a byte-order mark is skipped", 200,
                send(readToken, "\uFEFF" + rpc(1, "ping", null)).status);
    }

    @Test public void theJsonRpcVersionAndAMethodAreRequired() throws Exception {
        McpDispatcher.Reply noVersion = send(readToken, "{\"id\":4,\"method\":\"ping\"}");
        assertEquals(400, noVersion.status);
        assertEquals(4, noVersion.body.getInt("id"));
        assertEquals(McpDispatcher.INVALID_REQUEST, noVersion.body.getJSONObject("error").getInt("code"));
        assertEquals(400, send(readToken, "{\"jsonrpc\":\"2.0\",\"id\":4}").status);
        assertEquals(400, send(readToken, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":12}").status);
        McpDispatcher.Reply arrayParams = send(readToken, rpc(4, "tools/list", "[1]"));
        assertEquals(200, arrayParams.status);
        assertEquals(McpDispatcher.INVALID_PARAMS, arrayParams.body.getJSONObject("error").getInt("code"));
    }

    @Test public void anUnsupportedProtocolHeaderIs400ExceptOnInitialize() throws Exception {
        McpDispatcher.Reply later = dispatcher.handle(rpc(2, "tools/list", null), readToken, "1999-01-01");
        assertEquals(400, later.status);
        assertEquals(2, later.body.getInt("id"));
        assertEquals(400, dispatcher.handle(rpc(2, "tools/list", null), readToken, "").status);
        assertEquals(200, dispatcher.handle(rpc(1, "initialize", null), readToken, "1999-01-01").status);
        assertEquals(200, dispatcher.handle(rpc(2, "tools/list", null), readToken, "2025-06-18").status);
        assertEquals(200, dispatcher.handle(rpc(2, "tools/list", null), readToken, " 2025-03-26 ").status);
        assertEquals(200, dispatcher.handle(rpc(2, "tools/list", null), readToken, null).status);
    }

    @Test public void toolsListShowsAReadTokenOnlyTheReadTools() throws Exception {
        JSONArray read = send(readToken, rpc(1, "tools/list", null)).body.getJSONObject("result")
                .getJSONArray("tools");
        assertEquals(Arrays.asList("read_thing", "camera_thing"), names(read));
        JSONArray control = send(controlToken, rpc(1, "tools/list", "{\"cursor\":\"x\"}")).body
                .getJSONObject("result").getJSONArray("tools");
        assertEquals(Arrays.asList("read_thing", "camera_thing", "control_thing"), names(control));
        assertFalse("no pagination", send(controlToken, rpc(1, "tools/list", null)).body
                .getJSONObject("result").has("nextCursor"));
    }

    @Test public void toolsListCarriesTitlesSchemasAndAnnotations() throws Exception {
        JSONArray tools = send(controlToken, rpc(1, "tools/list", null)).body.getJSONObject("result")
                .getJSONArray("tools");
        JSONObject read = tools.getJSONObject(0);
        assertEquals("Title of read_thing", read.getString("title"));
        assertEquals("Does read_thing.", read.getString("description"));
        assertEquals("object", read.getJSONObject("inputSchema").getString("type"));
        assertFalse(read.getJSONObject("inputSchema").getBoolean("additionalProperties"));
        JSONObject readHints = read.getJSONObject("annotations");
        assertEquals("Title of read_thing", readHints.getString("title"));
        assertTrue(readHints.getBoolean("readOnlyHint"));
        assertFalse(readHints.getBoolean("destructiveHint"));
        assertTrue(readHints.getBoolean("idempotentHint"));
        assertFalse(readHints.getBoolean("openWorldHint"));
        JSONObject controlHints = tools.getJSONObject(2).getJSONObject("annotations");
        assertFalse(controlHints.getBoolean("readOnlyHint"));
        assertFalse(controlHints.getBoolean("idempotentHint"));
        assertFalse(controlHints.getBoolean("openWorldHint"));
    }

    @Test public void anUnknownToolIsInvalidParamsAndAudited() throws Exception {
        McpDispatcher.Reply reply = send(readToken, rpc(5, "tools/call", "{\"name\":\"no_such_tool\"}"));
        assertEquals(200, reply.status);
        assertEquals(5, reply.body.getInt("id"));
        assertEquals(McpDispatcher.INVALID_PARAMS, reply.body.getJSONObject("error").getInt("code"));
        assertEquals(McpErrors.NOT_FOUND, env.audits.get(0)[5]);
        assertEquals(McpDispatcher.INVALID_PARAMS, send(readToken, rpc(5, "tools/call", "{}"))
                .body.getJSONObject("error").getInt("code"));
    }

    @Test public void aReadTokenGetsScopeDeniedForAControlToolBeforeAnythingElse() throws Exception {
        env.waitMs = 5_000L;
        env.controlAllowed = false;
        JSONObject result = callResult(readToken, "control_thing", "{}");
        assertEquals(McpErrors.SCOPE_DENIED, errorCode(result));
        assertEquals(0, controlTool.calls);
        assertTrue("no rate-limit token spent", env.acquired.isEmpty());
        assertTrue(env.controls.isEmpty());
        assertEquals(McpErrors.SCOPE_DENIED, env.audits.get(0)[5]);
        assertEquals("tools/call", env.audits.get(0)[2]);
        assertEquals("control_thing", env.audits.get(0)[3]);
    }

    @Test public void controlOffOnTheCarIsControlDisabled() throws Exception {
        env.controlAllowed = false;
        assertEquals(McpErrors.CONTROL_DISABLED, errorCode(callResult(controlToken, "control_thing", "{}")));
        assertEquals(0, controlTool.calls);
        assertTrue(env.acquired.isEmpty());
        // Read tools don't depend on the switch.
        assertFalse(callResult(controlToken, "read_thing", null).getBoolean("isError"));
    }

    @Test public void aServiceVisitPausesEveryControlToolButNotTheReads() throws Exception {
        env.serviceVisit = true;
        JSONObject paused = callResult(controlToken, "control_thing", "{}");
        assertEquals(McpErrors.CONTROL_DISABLED, errorCode(paused));
        assertEquals("Vehicle control for agents is paused during a service visit.",
                paused.getJSONObject("structuredContent").getJSONObject("error").getString("message"));
        assertEquals(0, controlTool.calls);
        assertTrue("no rate-limit token spent", env.acquired.isEmpty());
        assertTrue(env.controls.isEmpty());
        assertEquals(McpErrors.CONTROL_DISABLED, env.audits.get(0)[5]);

        assertFalse(callResult(controlToken, "read_thing", null).getBoolean("isError"));
        assertFalse(callResult(readToken, "camera_thing", null).getBoolean("isError"));
        assertEquals(1, readTool.calls);
        assertEquals("a read-only token is still told its scope", McpErrors.SCOPE_DENIED,
                errorCode(callResult(readToken, "control_thing", "{}")));

        env.serviceVisit = false;
        env.visitUnreadable = true;
        assertEquals("an unreadable visit state pauses control too", McpErrors.CONTROL_DISABLED,
                errorCode(callResult(controlToken, "control_thing", "{}")));
        assertEquals(0, controlTool.calls);
        assertFalse(callResult(controlToken, "read_thing", null).getBoolean("isError"));

        env.visitUnreadable = false;
        assertFalse("after the visit control works again",
                callResult(controlToken, "control_thing", "{}").getBoolean("isError"));
        assertEquals(1, controlTool.calls);
    }

    @Test public void theTokensRateLimitIsRateLimitedWithRetryAfter() throws Exception {
        env.waitMs = 1_500L;
        JSONObject result = callResult(controlToken, "control_thing", "{}");
        assertEquals(McpErrors.RATE_LIMITED, errorCode(result));
        assertEquals(2, result.getJSONObject("structuredContent").getJSONObject("error")
                .getJSONObject("details").getInt("retryAfterSec"));
        assertEquals(0, controlTool.calls);
        assertEquals(Arrays.asList("tokctl|control"), env.acquired);

        env.waitMs = 0L;
        callResult(readToken, "camera_thing", null);
        callResult(readToken, "read_thing", null);
        assertEquals(Arrays.asList("tokctl|control", "tokread|camera", "tokread|read"), env.acquired);
        assertEquals(1, McpDispatcher.retryAfterSec(1L));
        assertEquals(1, McpDispatcher.retryAfterSec(1_000L));
        assertEquals(2, McpDispatcher.retryAfterSec(1_001L));
    }

    @Test public void badArgumentsAreInvalidArgument() throws Exception {
        readTool.body = (args, ctx) -> {
            throw new McpArgs.Invalid("'level' must be between 0 and 3");
        };
        JSONObject result = callResult(readToken, "read_thing", "{\"level\":9}");
        assertEquals(McpErrors.INVALID_ARGUMENT, errorCode(result));
        assertEquals("'level' must be between 0 and 3", result.getJSONObject("structuredContent")
                .getJSONObject("error").getString("message"));
        assertEquals(9, readTool.lastArgs.getInt("level"));

        int before = readTool.calls;
        assertEquals(McpErrors.INVALID_ARGUMENT, errorCode(callResult(readToken, "read_thing", "\"level\"")));
        assertEquals("a non-object never reaches the tool", before, readTool.calls);
        callResult(readToken, "read_thing", "null");
        assertEquals("absent arguments are {}", 0, readTool.lastArgs.length());
    }

    @Test public void anyOtherFailureIsInternalAndHidesItsText() throws Exception {
        String secret = "detail " + System.nanoTime();
        readTool.body = (args, ctx) -> {
            throw new IllegalStateException(secret);
        };
        McpDispatcher.Reply reply = send(readToken, rpc(3, "tools/call", "{\"name\":\"read_thing\"}"));
        assertEquals(McpErrors.INTERNAL, errorCode(reply.body.getJSONObject("result")));
        assertFalse(reply.body.toString().contains(secret));
        assertFalse(reply.body.toString().contains("IllegalStateException"));
        assertTrue(String.join("\n", env.logs).contains("java.lang.IllegalStateException"));
        for (String line : env.logs) assertFalse(line, line.contains(secret));

        readTool.body = (args, ctx) -> null;
        assertEquals(McpErrors.INTERNAL, errorCode(callResult(readToken, "read_thing", null)));
        readTool.body = (args, ctx) -> {
            throw new StackOverflowError();
        };
        assertEquals(McpErrors.INTERNAL, errorCode(callResult(readToken, "read_thing", null)));
    }

    @Test public void aSuccessfulControlToolTellsTheOwnerAndAFailedOneDoesNot() throws Exception {
        JSONObject ok = callResult(controlToken, "control_thing", "{\"level\":2}");
        assertFalse(ok.getBoolean("isError"));
        assertTrue(ok.getJSONObject("structuredContent").getBoolean("done"));
        assertEquals(1, env.controls.size());
        assertEquals("Muse", env.controls.get(0)[0]);
        assertEquals("Title of control_thing", env.controls.get(0)[1]);
        assertEquals("did it", env.controls.get(0)[2]);
        Object[] audit = env.audits.get(0);
        assertEquals(Boolean.TRUE, audit[4]);
        assertNull(audit[5]);
        assertEquals("did it", audit[8]);

        controlTool.body = (args, ctx) -> McpToolResult.error(McpErrors.FAILED, "The car didn't confirm.");
        assertEquals(McpErrors.FAILED, errorCode(callResult(controlToken, "control_thing", "{}")));
        assertEquals(1, env.controls.size());
        callResult(readToken, "read_thing", null);
        assertEquals("read tools send no control notice", 1, env.controls.size());
    }

    @Test public void noToolRunsUnlessTheAgentsRequestIsBoundToTheThread() throws Exception {
        callResult(controlToken, "control_thing", "{}");
        assertTrue("the tool ran with the caller bound", controlTool.boundWhenCalled);
        env.bound = false;
        int before = controlTool.calls;
        assertEquals(McpErrors.INTERNAL, errorCode(callResult(controlToken, "control_thing", "{}")));
        assertEquals(before, controlTool.calls);
        assertEquals(McpErrors.INTERNAL, errorCode(callResult(readToken, "read_thing", null)));
        assertEquals(0, readTool.calls);
    }

    @Test public void everyToolCallIsAuditedOnce() throws Exception {
        callResult(readToken, "read_thing", null);
        callResult(readToken, "control_thing", null);
        env.waitMs = 10L;
        callResult(readToken, "camera_thing", null);
        send(readToken, rpc(1, "tools/list", null));
        send(readToken, rpc(1, "ping", null));
        assertEquals(3, env.audits.size());
        assertEquals(Boolean.TRUE, env.audits.get(0)[4]);
        assertEquals(McpErrors.SCOPE_DENIED, env.audits.get(1)[5]);
        assertEquals(McpErrors.RATE_LIMITED, env.audits.get(2)[5]);
        for (Object[] audit : env.audits) {
            assertEquals("tokread", audit[0]);
            assertEquals("zrok", audit[7]);
        }
    }

    @Test public void agentTextInErrorsIsSanitized() throws Exception {
        McpDispatcher.Reply reply = send(readToken, rpc(1, "tools/call",
                "{\"name\":\"<script>alert(1)</script>\"}"));
        String message = reply.body.getJSONObject("error").getString("message");
        assertFalse(message, message.contains("<"));
        assertNotNull(McpDispatcher.printable(null, 4));
        assertEquals("ab?c", McpDispatcher.printable("ab\nc", 10));
        assertEquals("abc", McpDispatcher.printable("abcdef", 3));
    }

    private static List<String> names(JSONArray tools) throws Exception {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < tools.length(); i++) out.add(tools.getJSONObject(i).getString("name"));
        return out;
    }
}
