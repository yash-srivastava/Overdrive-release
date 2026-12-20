package com.overdrive.app.mcp;

import com.overdrive.app.server.DaemonsApiHandler;
import com.overdrive.app.server.Messages;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The car's tunnel links as an agent would use them, and the MCP endpoint to give it. Stable means the address
 * stays the same after a restart: a reserved zrok share, a named Cloudflare tunnel, or Tailscale HTTPS (tailnet
 * only). Quick tunnels and zrok public shares are listed but never the endpoint. The endpoint prefers zrok, then
 * Cloudflare, then Tailscale. Never carries a token or a secret.
 */
public final class McpLinks {

    public static final String MCP_PATH = "/mcp";

    static final String NOTE_TAILNET = "mcp.link_note_tailnet";
    static final String NOTE_QUICK_TUNNEL = "mcp.link_note_quick_tunnel";
    static final String NOTE_ZROK_PUBLIC = "mcp.link_note_zrok_public";
    static final String NOTE_TAILSCALE_HTTP = "mcp.link_note_tailscale_http";
    static final String NOTE_NOT_HTTPS = "mcp.link_note_not_https";
    static final String NOTE_CHECKING = "mcp.link_note_checking";
    static final String NOTE_WAITING = "mcp.link_note_waiting";
    static final String NOTE_RECONNECTING = "mcp.link_note_reconnecting";
    static final String NOTE_HIDDEN = "mcp.link_note_hidden";
    static final String ENDPOINT_NO_TUNNEL = "mcp.endpoint_note_no_tunnel";
    static final String ENDPOINT_NO_STABLE = "mcp.endpoint_note_no_stable";
    static final String ENDPOINT_CHECKING = "mcp.endpoint_note_checking";

    /** Endpoint preference. */
    private static final String[] KINDS = {
            McpCallContext.LINK_ZROK, McpCallContext.LINK_CLOUDFLARED, McpCallContext.LINK_TAILSCALE
    };
    private static final Pattern URL = Pattern.compile(
            "https?://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*|\\[[0-9a-f:.]+\\])"
                    + "(?::[0-9]{1,5})?/?");
    private static final long STABLE_WAIT_MS = 1_500L;
    private static final long STABLE_POLL_MS = 100L;
    private static final long STABLE_REWAIT_MS = 60_000L;

    /** Whether {@code host} is a running tunnel's fixed address: TRUE, FALSE, or null while unknown. */
    interface StableHosts {
        Boolean state(String host);
    }

    /** User-facing text for a key. */
    interface Text {
        String get(String key);
    }

    /** One running tunnel. */
    public static final class Link {
        /** {@code McpCallContext.LINK_ZROK|LINK_CLOUDFLARED|LINK_TAILSCALE}. */
        public final String kind;
        /** Its address without a path, or null while unknown. */
        public final String url;
        public final boolean running;
        public final boolean stable;
        /** Why it isn't stable, or what to know about it; "" when nothing. */
        public final String note;
        final boolean checking;

        Link(String kind, String url, boolean running, boolean stable, boolean checking, String note) {
            this.kind = kind;
            this.url = url;
            this.running = running;
            this.stable = stable;
            this.checking = checking;
            this.note = note == null ? "" : note;
        }

        /** {@code {kind, url, stable, note}}. */
        public JSONObject toJson() {
            try {
                return new JSONObject().put("kind", kind).put("url", url == null ? JSONObject.NULL : url)
                        .put("stable", stable).put("note", note);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    /** The links and the endpoint chosen from them. */
    public static final class Snapshot {
        public final List<Link> links;
        /** {@code <stable url>/mcp}, or null when no link is stable. */
        public final String endpointUrl;
        public final String endpointKind;
        public final String endpointNote;

        Snapshot(List<Link> links, String endpointUrl, String endpointKind, String endpointNote) {
            this.links = Collections.unmodifiableList(links);
            this.endpointUrl = endpointUrl;
            this.endpointKind = endpointKind;
            this.endpointNote = endpointNote == null ? "" : endpointNote;
        }

        /** {@code {url|null, kind|null, stable, note}}. */
        public JSONObject endpointJson() {
            try {
                return new JSONObject()
                        .put("url", endpointUrl == null ? JSONObject.NULL : endpointUrl)
                        .put("kind", endpointKind == null ? JSONObject.NULL : endpointKind)
                        .put("stable", endpointUrl != null)
                        .put("note", endpointNote);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        public JSONArray linksJson() {
            JSONArray out = new JSONArray();
            for (Link l : links) out.put(l.toJson());
            return out;
        }
    }

    private static volatile String waitedInVainFor;
    private static volatile long waitedInVainAtMs;

    private McpLinks() {}

    /**
     * The running tunnels now, read the way the daemons page reads them; daemon side, may take a few seconds on
     * a cold cache. Never throws.
     */
    public static Snapshot current() {
        JSONObject daemons = null;
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (DaemonsApiHandler.handle("GET", "/api/daemons", null, buf)) daemons = jsonBody(buf.toByteArray());
        } catch (Throwable ignored) {
            // No tunnel information: reported as no links.
        }
        return from(daemons, McpLinks::stableHostState, key -> Messages.get(key));
    }

    /** {@code daemons} is a {@code GET /api/daemons} reply ({@code tunnels: [{type, running, url}]}), or null. */
    static Snapshot from(JSONObject daemons, StableHosts hosts, Text text) {
        JSONArray tunnels = daemons == null ? null : daemons.optJSONArray("tunnels");
        boolean hidden = daemons != null && daemons.optBoolean("urlsHidden", false);
        List<Link> links = new ArrayList<>();
        for (String kind : KINDS) {
            JSONObject t = tunnel(tunnels, kind);
            if (t != null) links.add(link(kind, t, hidden, hosts, text));
        }
        for (Link l : links) {
            if (l.stable) return new Snapshot(links, l.url + MCP_PATH, l.kind, l.note);
        }
        boolean checking = false;
        boolean anyUrl = false;
        for (Link l : links) {
            checking |= l.checking;
            anyUrl |= l.url != null;
        }
        String note;
        if (links.isEmpty()) {
            note = ENDPOINT_NO_TUNNEL;
        } else if (checking) {
            note = ENDPOINT_CHECKING;
        } else if (hidden && !anyUrl) {
            note = NOTE_HIDDEN;
        } else {
            note = ENDPOINT_NO_STABLE;
        }
        return new Snapshot(links, null, links.isEmpty() ? null : links.get(0).kind, text.get(note));
    }

    private static JSONObject tunnel(JSONArray tunnels, String kind) {
        for (int i = 0; tunnels != null && i < tunnels.length(); i++) {
            JSONObject t = tunnels.optJSONObject(i);
            if (t != null && kind.equals(t.opt("type"))) return t;
        }
        return null;
    }

    private static Link link(String kind, JSONObject t, boolean hidden, StableHosts hosts, Text text) {
        if (!Boolean.TRUE.equals(t.opt("running"))) {
            return new Link(kind, null, false, false, false, text.get(NOTE_RECONNECTING));
        }
        String url = cleanUrl(t.opt("url"));
        if (url == null) {
            return new Link(kind, null, true, false, false, text.get(hidden ? NOTE_HIDDEN : NOTE_WAITING));
        }
        boolean https = url.startsWith("https://");
        String host = hostOf(url);
        if (McpCallContext.LINK_CLOUDFLARED.equals(kind)) {
            // A named tunnel shows its own hostname; a quick tunnel a new trycloudflare.com name each start.
            if (host.endsWith(".trycloudflare.com")) {
                return new Link(kind, url, true, false, false, text.get(NOTE_QUICK_TUNNEL));
            }
            return https ? new Link(kind, url, true, true, false, "")
                    : new Link(kind, url, true, false, false, text.get(NOTE_NOT_HTTPS));
        }
        if (McpCallContext.LINK_TAILSCALE.equals(kind)) {
            // https:// only while Tailscale's HTTPS Serve is on; otherwise the plain-http tailnet address.
            return https ? new Link(kind, url, true, true, false, text.get(NOTE_TAILNET))
                    : new Link(kind, url, true, false, false, text.get(NOTE_TAILSCALE_HTTP));
        }
        // zrok: a reserved share and a public one look alike; the daemon's stable-host check tells them apart.
        if (!https) return new Link(kind, url, true, false, false, text.get(NOTE_NOT_HTTPS));
        Boolean stable = hosts.state(host);
        if (Boolean.TRUE.equals(stable)) return new Link(kind, url, true, true, false, "");
        if (stable == null) return new Link(kind, url, true, false, true, text.get(NOTE_CHECKING));
        return new Link(kind, url, true, false, false, text.get(NOTE_ZROK_PUBLIC));
    }

    /** A bare http(s) origin, lower-case, without a trailing slash; null for anything else. */
    static String cleanUrl(Object raw) {
        if (!(raw instanceof String)) return null;
        String url = ((String) raw).trim().toLowerCase(Locale.ROOT);
        if (url.length() > 300 || !URL.matcher(url).matches()) return null;
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    static String hostOf(String url) {
        String rest = url.substring(url.indexOf("://") + 3);
        if (rest.startsWith("[")) return rest.substring(0, rest.indexOf(']') + 1);
        int colon = rest.indexOf(':');
        return colon >= 0 ? rest.substring(0, colon) : rest;
    }

    /** The JSON body of a raw HTTP response, or null. */
    static JSONObject jsonBody(byte[] response) {
        String raw = new String(response, StandardCharsets.UTF_8);
        int split = raw.indexOf("\r\n\r\n");
        if (split < 0) return null;
        try {
            return new JSONObject(raw.substring(split + 4));
        } catch (Throwable t) {
            return null;
        }
    }

    // The daemon answers from a cache it refreshes in the background, so the first ask after a start is
    // "unknown": wait briefly for it, but not again for the same host within a minute.
    private static Boolean stableHostState(String host) {
        Boolean state = probe(host);
        if (state != null) return state;
        long now = System.nanoTime() / 1_000_000L;
        if (host.equals(waitedInVainFor) && now - waitedInVainAtMs < STABLE_REWAIT_MS) return null;
        long deadline = now + STABLE_WAIT_MS;
        while (state == null && System.nanoTime() / 1_000_000L < deadline) {
            try {
                Thread.sleep(STABLE_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            state = probe(host);
        }
        if (state == null) {
            waitedInVainFor = host;
            waitedInVainAtMs = System.nanoTime() / 1_000_000L;
        }
        return state;
    }

    private static Boolean probe(String host) {
        try {
            return DaemonsApiHandler.stablePublicHostState(host);
        } catch (Throwable t) {
            return null;
        }
    }
}
