package com.overdrive.app.remoteaccess;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class KeyFobPresenceRelayTest {
    @Test public void relayAcceptsOnlyTheMatchingGrantedReply() throws Exception {
        JSONObject search = new JSONObject().put("cleanupFailure", false);
        JSONObject reply = new JSONObject().put("command", "remoteAccessKeyFobSearchResponse")
                .put("requestId", "a").put("revision", 7).put("success", true).put("search", search);
        assertSame(search, KeyFobPresenceRelay.search(reply, "a", 7));
        try { KeyFobPresenceRelay.search(reply, "b", 7); fail(); } catch (SecurityException expected) { }
        try { KeyFobPresenceRelay.search(reply, "a", 8); fail(); } catch (SecurityException expected) { }
        reply.put("command", "remoteAccessKeyFobReceiverResponse");
        try { KeyFobPresenceRelay.search(reply, "a", 7); fail(); } catch (SecurityException expected) { }
        reply.put("command", "remoteAccessKeyFobSearchResponse").put("success", false);
        try { KeyFobPresenceRelay.search(reply, "a", 7); fail(); } catch (IllegalStateException expected) { }
    }

    @Test public void neverAskedMeansNoExchangeAndNoPresenceFields() throws Exception {
        KeyFobPresenceRelay relay = new KeyFobPresenceRelay(() -> false, () -> 7L, 5_000L);
        // Not allowed and never requested: tick must not reach the daemon (no transport in tests).
        relay.tick(1_000L, true, false);
        relay.close(false);
        JSONObject observation = relay.appendObservation(new JSONObject().put("scope", 1));
        assertFalse(observation.has("presenceObservationState"));
        assertFalse(relay.hasCleanupFailure());
        assertEquals(5_000L, relay.wakeInMs(1_000L));
        assertFalse(relay.runtime().getBoolean("active"));
        assertEquals("daemon", relay.runtime().getString("source"));
    }
}
