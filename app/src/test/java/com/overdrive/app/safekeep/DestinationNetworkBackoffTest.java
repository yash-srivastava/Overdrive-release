package com.overdrive.app.safekeep;

import com.overdrive.app.safekeep.dest.DestError;
import org.junit.Test;

import static org.junit.Assert.*;

public class DestinationNetworkBackoffTest {
    @Test public void connectionFailureHintsAtSharedCooldownButKeepsNetworkClassification() {
        DestError error = DestError.destinationUnavailable("SFTP: connection timed out", 30_000L);
        assertEquals(DestError.Kind.NETWORK, error.kind);
        assertEquals(30_000L, error.destinationBackoffMs);
        assertEquals(0L, DestError.network(new java.io.IOException()).destinationBackoffMs);
        assertEquals(0L, new DestError(DestError.Kind.NETWORK, "other", 503, 60_000L).destinationBackoffMs);
    }

    @Test public void cooldownHoldsOtherItemsWithoutShorteningAnExistingHold() {
        Ledger.DestState state = new Ledger.DestState();
        assertTrue(Engine.extendNetworkBackoff(state, 40_000L));
        assertEquals("backoff", Engine.destHold(state, 10_000L));
        assertFalse(Engine.extendNetworkBackoff(state, 30_000L));
        assertEquals(40_000L, state.backoffUntil);
        assertNull(Engine.destHold(state, 40_000L));
    }

    @Test public void networkFailureCannotReplaceAuthenticationOrQuotaState() {
        for (String value : new String[]{"needs_auth", "quota_full"}) {
            Ledger.DestState state = new Ledger.DestState();
            state.state = value;
            state.backoffUntil = 12_000L;
            assertFalse(Engine.extendNetworkBackoff(state, 40_000L));
            assertEquals(value, state.state);
            assertEquals(12_000L, state.backoffUntil);
        }
    }
}
