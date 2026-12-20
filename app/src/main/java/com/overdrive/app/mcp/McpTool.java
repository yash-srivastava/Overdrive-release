package com.overdrive.app.mcp;

import org.json.JSONObject;

/**
 * One tool an agent can call through {@code POST /mcp}. Implementations are stateless singletons.
 *
 * <p>{@link #call} runs on the HTTP worker thread of the {@code /mcp} request, so {@code StepUpGate}
 * and {@code HttpServer.callerFacts()} see that (remote) request. Check every gate there, before
 * handing work to another thread. Arguments come from the agent: validate them with {@link McpArgs};
 * never put an agent string into a route path or a shell command.
 */
public interface McpTool {

    /** {@code ^[a-z][a-z0-9_]{2,47}$}; never renamed once shipped. */
    String name();

    /** Short human title ({@code annotations.title}). */
    String title();

    /** Model-facing English: what it does, when to use it, what it returns, its limits. */
    String description();

    /** JSON Schema of the arguments: type object, {@code additionalProperties: false}. */
    JSONObject inputSchema();

    McpScope scope();

    /** Rate-limit bucket ({@code McpRateLimiter.BUCKET_*}). */
    default String rateBucket() {
        return scope() == McpScope.CONTROL ? "control" : "read";
    }

    /** {@code annotations.readOnlyHint}. */
    default boolean readOnly() {
        return scope() == McpScope.READ;
    }

    /** {@code annotations.destructiveHint}: it changes something on the car that isn't trivially undone. */
    default boolean destructive() {
        return false;
    }

    /** {@code annotations.idempotentHint}. */
    default boolean idempotent() {
        return readOnly();
    }

    McpToolResult call(JSONObject args, McpCallContext ctx) throws Exception;
}
