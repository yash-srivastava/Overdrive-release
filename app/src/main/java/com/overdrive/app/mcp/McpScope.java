package com.overdrive.app.mcp;

/** What an agent token may do: read the car, or read it and run the allowlisted controls. */
public enum McpScope {
    READ("read"),
    CONTROL("control");

    public final String wire;

    McpScope(String wire) {
        this.wire = wire;
    }

    /** The scope for its stored/wire name, or null. */
    public static McpScope fromWire(String s) {
        if (s == null) return null;
        for (McpScope v : values()) {
            if (v.wire.equals(s)) return v;
        }
        return null;
    }
}
