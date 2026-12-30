package com.overdrive.app.mcp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Base64;

/**
 * One tool's answer, as an MCP {@code CallToolResult}: a text block for the model (the JSON itself, so
 * any client can read it), the same object as {@code structuredContent}, an optional image, and
 * {@code isError}. Errors carry {@code structuredContent.error = {code, message, details?}} with a code
 * from {@link McpErrors}. Pure JVM.
 */
public final class McpToolResult {

    private final JSONObject structured;
    private final String text;
    private final byte[] image;
    private final String imageMime;
    private final String errorCode;
    private String auditSummary;

    private McpToolResult(JSONObject structured, String text, byte[] image, String imageMime,
                          String errorCode) {
        this.structured = structured;
        this.text = text;
        this.image = image;
        this.imageMime = imageMime;
        this.errorCode = errorCode;
    }

    /** Success; the model reads {@code structured} as JSON text. */
    public static McpToolResult ok(JSONObject structured) {
        return new McpToolResult(structured, structured.toString(), null, null, null);
    }

    /** Success with a still (JPEG/PNG bytes) after the JSON. */
    public static McpToolResult image(JSONObject structured, byte[] bytes, String mimeType) {
        if (bytes == null || bytes.length == 0 || mimeType == null) {
            throw new IllegalArgumentException("image bytes and mimeType are required");
        }
        return new McpToolResult(structured, structured.toString(), bytes, mimeType, null);
    }

    public static McpToolResult error(String code, String message) {
        return error(code, message, null);
    }

    /** A tool error the model sees ({@code isError: true}); {@code message} is plain English. */
    public static McpToolResult error(String code, String message, JSONObject details) {
        JSONObject err = new JSONObject();
        try {
            err.put("code", code);
            err.put("message", message);
            if (details != null) err.put("details", details);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        JSONObject wrapped = new JSONObject();
        try {
            wrapped.put("error", err);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        // The text carries the whole error object too: hosts that pass only `content` to the model (and
        // pre-2025-06-18 clients, which have no structuredContent) still see the code and details.
        return new McpToolResult(wrapped, wrapped.toString(), null, null, code);
    }

    /**
     * A short line for the car's activity log (what was asked, never secrets, never coordinates).
     * Without one the log shows only the tool and the outcome.
     */
    public McpToolResult audit(String summary) {
        this.auditSummary = summary;
        return this;
    }

    public boolean isError() {
        return errorCode != null;
    }

    public String errorCode() {
        return errorCode;
    }

    public String auditSummary() {
        return auditSummary;
    }

    public JSONObject structured() {
        return structured;
    }

    public boolean hasImage() {
        return image != null;
    }

    /** The {@code result} member of a {@code tools/call} response. */
    public JSONObject toCallToolResult() {
        try {
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "text").put("text", text));
            if (image != null) {
                content.put(new JSONObject().put("type", "image")
                        .put("data", Base64.getEncoder().encodeToString(image))
                        .put("mimeType", imageMime));
            }
            JSONObject out = new JSONObject().put("content", content);
            if (structured != null) out.put("structuredContent", structured);
            out.put("isError", errorCode != null);
            return out;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
