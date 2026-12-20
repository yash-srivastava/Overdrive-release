package com.overdrive.app.mcp;

import com.overdrive.app.mcp.tools.CameraTools;
import com.overdrive.app.mcp.tools.ControlTools;
import com.overdrive.app.mcp.tools.NavigationTools;
import com.overdrive.app.mcp.tools.ReadTools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Every tool an agent can call: an explicit allowlist. Nothing outside these lists is reachable through
 * {@code /mcp}. A read-only token sees and may call only {@link McpScope#READ} tools. A control token also
 * sees the control tools; calling one still needs "Allow vehicle control" on the car.
 */
public final class McpToolRegistry {

    private static volatile Map<String, McpTool> byName;

    private McpToolRegistry() {}

    public static List<McpTool> all() {
        return Collections.unmodifiableList(new ArrayList<>(map().values()));
    }

    public static McpTool find(String name) {
        return name == null ? null : map().get(name);
    }

    /** What {@code tools/list} shows a token with {@code scope}. */
    public static List<McpTool> visibleTo(McpScope scope) {
        List<McpTool> out = new ArrayList<>();
        for (McpTool t : map().values()) {
            if (t.scope() == McpScope.READ || scope == McpScope.CONTROL) out.add(t);
        }
        return out;
    }

    private static Map<String, McpTool> map() {
        Map<String, McpTool> m = byName;
        if (m == null) {
            synchronized (McpToolRegistry.class) {
                m = byName;
                if (m == null) {
                    List<McpTool> tools = new ArrayList<>();
                    tools.addAll(ReadTools.all());
                    tools.addAll(CameraTools.all());
                    tools.addAll(ControlTools.all());
                    tools.addAll(NavigationTools.all());
                    m = index(tools);
                    byName = m;
                }
            }
        }
        return m;
    }

    static Map<String, McpTool> index(List<McpTool> tools) {
        Map<String, McpTool> m = new LinkedHashMap<>();
        for (McpTool t : tools) {
            if (!t.name().matches("^[a-z][a-z0-9_]{2,47}$")) {
                throw new IllegalStateException("bad tool name " + t.name());
            }
            if (m.put(t.name(), t) != null) throw new IllegalStateException("duplicate tool " + t.name());
        }
        return Collections.unmodifiableMap(m);
    }

    /** Tests only: replace the tool set (null restores the real one). */
    public static void setForTest(List<McpTool> tools) {
        byName = tools == null ? null : index(tools);
    }
}
