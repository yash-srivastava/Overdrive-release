package com.overdrive.app.mcp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Small builder for tool input schemas (JSON Schema, object with {@code additionalProperties: false}).
 * Pure JVM. Example: {@code McpSchema.object().integer("percent", "Charge limit", 50, 100).required("percent").build()}.
 */
public final class McpSchema {

    private final JSONObject props = new JSONObject();
    private final JSONArray required = new JSONArray();

    private McpSchema() {}

    public static McpSchema object() {
        return new McpSchema();
    }

    /** A tool with no arguments. */
    public static JSONObject empty() {
        return object().build();
    }

    public McpSchema string(String name, String description, int maxLength) {
        return put(name, base("string", description).putOpt("maxLength", maxLength));
    }

    public McpSchema enumeration(String name, String description, String... values) {
        JSONArray e = new JSONArray();
        for (String v : values) e.put(v);
        return put(name, base("string", description).putOpt("enum", e));
    }

    public McpSchema integer(String name, String description, int min, int max) {
        return put(name, base("integer", description).putOpt("minimum", min).putOpt("maximum", max));
    }

    public McpSchema number(String name, String description, double min, double max) {
        return put(name, base("number", description).putOpt("minimum", min).putOpt("maximum", max));
    }

    public McpSchema bool(String name, String description) {
        return put(name, base("boolean", description));
    }

    /** Adds a regex {@code pattern} to a string property declared above. */
    public McpSchema pattern(String name, String regex) {
        JSONObject p = props.optJSONObject(name);
        if (p == null) throw new IllegalStateException("pattern() before string() for " + name);
        try {
            p.put("pattern", regex);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return this;
    }

    public McpSchema required(String... names) {
        for (String n : names) required.put(n);
        return this;
    }

    public JSONObject build() {
        try {
            JSONObject o = new JSONObject().put("type", "object").put("properties", props)
                    .put("additionalProperties", false);
            if (required.length() > 0) o.put("required", required);
            return o;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private McpSchema put(String name, JSONObject schema) {
        try {
            props.put(name, schema);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return this;
    }

    private static Builder base(String type, String description) {
        return new Builder(type, description);
    }

    /** JSONObject with a non-throwing putOpt, to keep the builders above one-liners. */
    private static final class Builder extends JSONObject {
        Builder(String type, String description) {
            putOpt("type", type);
            if (description != null) putOpt("description", description);
        }

        // Covariant return: Android's JSONObject.putOpt declares a checked JSONException, so every
        // chained call must stay on this override.
        @Override
        public Builder putOpt(String key, Object value) {
            try {
                super.putOpt(key, value);
                return this;
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }
}
