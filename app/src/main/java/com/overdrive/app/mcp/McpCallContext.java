package com.overdrive.app.mcp;

import com.overdrive.app.server.StepUpGate;

/**
 * Who is calling a tool and what the car allows them. Built by the {@code /mcp} handler once the
 * token is verified; tools read it and use the gate helpers on the request thread.
 */
public final class McpCallContext {

    /** How the request reached the car (activity log only; never a security decision). */
    public static final String LINK_ZROK = "zrok";
    public static final String LINK_CLOUDFLARED = "cloudflared";
    public static final String LINK_TAILSCALE = "tailscale";
    public static final String LINK_LOCAL = "local";

    public final String tokenId;
    public final String tokenLabel;
    public final McpScope tokenScope;
    public final String link;
    public final long startedAtMs;

    public McpCallContext(String tokenId, String tokenLabel, McpScope tokenScope, String link,
                          long startedAtMs) {
        this.tokenId = tokenId;
        this.tokenLabel = tokenLabel;
        this.tokenScope = tokenScope;
        this.link = link;
        this.startedAtMs = startedAtMs;
    }

    /** "Allow vehicle control" in the car's Muse settings. */
    public boolean controlAllowed() {
        return McpStore.isControlAllowed();
    }

    /**
     * Null when the owner's Face ID / fingerprint lock lets a remote caller do {@code action}
     * ({@code StepUpGate.UNLOCK|TRUNK_OPEN|POWER_OFF|POWER_ON}); otherwise the error to return.
     * An agent can never answer the lock, so a gated action is refused, never asked. Request thread only.
     */
    public McpToolResult stepUpBlock(String action, String what) {
        if (StepUpGate.isGated(action) && !agentExempt()) {
            return lockedError(what);
        }
        return null;
    }

    /**
     * As {@link #stepUpBlock} for a route behind {@code StepUpGate.requireBundle} (Sentry off, running an
     * automation, settings), which asks whenever any lock action is on.
     */
    public McpToolResult stepUpBundleBlock(String what) {
        if (StepUpGate.anyGated() && !agentExempt()) {
            return lockedError(what);
        }
        return null;
    }

    /**
     * StepUpGate treats a thread with no HTTP caller as in-process and exempt. A tool always runs on the
     * agent's request thread, so a missing caller here means a wrong thread: fail closed.
     */
    private static boolean agentExempt() {
        if (com.overdrive.app.server.HttpServer.callerFacts() == null) return false;
        return StepUpGate.callerExempt();
    }

    private static McpToolResult lockedError(String what) {
        return McpToolResult.error(McpErrors.STEPUP_REQUIRED,
                "The car's Face ID / fingerprint lock covers " + what
                        + ", and an agent can't answer it. Do it from the OverDrive app or the car.");
    }
}
