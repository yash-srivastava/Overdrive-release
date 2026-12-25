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

    @Test public void sharedCooldownFollowsGrowingItemRetryWithoutHoldingOrdinaryNetworkErrors() {
        DestError unavailable = DestError.destinationUnavailable("SFTP: no route", 30_000L);
        assertEquals(30_000L, Engine.destinationNetworkBackoffMs(unavailable, 10_000L));
        assertEquals(30_000L, Engine.destinationNetworkBackoffMs(unavailable, 20_000L));
        assertEquals(40_000L, Engine.destinationNetworkBackoffMs(unavailable, 40_000L));
        assertEquals(600_000L, Engine.destinationNetworkBackoffMs(unavailable, 600_000L));
        assertEquals(0L, Engine.destinationNetworkBackoffMs(
                DestError.network(new java.io.IOException()), 600_000L));
    }

    @Test public void cooldownHoldsOtherItemsWithoutShorteningAnExistingHold() {
        Ledger.DestState state = new Ledger.DestState();
        assertTrue(Engine.extendNetworkBackoff(state, 40_000L, 10_000L, "NETWORK"));
        assertEquals("backoff", Engine.destHold(state, 10_000L));
        assertFalse(Engine.extendNetworkBackoff(state, 30_000L, 10_000L, "NETWORK"));
        assertEquals(40_000L, state.backoffUntil);
        assertNull(Engine.destHold(state, 40_000L));
    }

    @Test public void waitReasonExplainsOnlyAnOwnedActiveNetworkCooldown() {
        Ledger.DestState state = new Ledger.DestState();
        String refused = Engine.networkWaitReason(DestError.destinationUnavailable(
                "SFTP: java.net.ConnectException: ECONNREFUSED (Connection refused)", 30_000L));
        assertEquals("connection_refused", refused);
        assertEquals("connection_refused", Engine.networkWaitReason(
                DestError.destinationUnavailable("Connection refused", 30_000L)));
        assertEquals("NETWORK", Engine.networkWaitReason(
                DestError.destinationUnavailable("SFTP: connection timed out", 30_000L)));
        assertEquals("NETWORK", Engine.networkWaitReason(
                DestError.destinationUnavailable(null, 30_000L)));

        assertTrue(Engine.extendNetworkBackoff(state, 40_000L, 10_000L, refused));
        assertEquals("backoff", Engine.destHold(state, 10_000L));
        assertEquals(refused, Engine.destWaitReason(state, 10_000L));
        assertNull(Engine.destWaitReason(state, 40_000L));
        Engine.rateLimitBackoff(state, 50_000L);
        assertEquals("backoff", Engine.destWaitReason(state, 10_000L));
        assertFalse(Engine.extendNetworkBackoff(state, 60_000L, 10_000L, refused));
        assertTrue(Engine.extendNetworkBackoff(state, 70_000L, 50_000L, "NETWORK"));
        assertEquals("NETWORK", Engine.destWaitReason(state, 50_000L));
        assertTrue(Engine.clearNetworkBackoff(state));
        assertNull(Engine.destWaitReason(state, 50_000L));
        state.backoffUntil = 80_000L;
        assertEquals("backoff", Engine.destWaitReason(state, 50_000L));
        state.state = "needs_auth";
        assertEquals("dest_needs_auth", Engine.destWaitReason(state, 50_000L));
    }

    @Test public void networkFailureCannotReplaceAuthenticationOrQuotaState() {
        for (String value : new String[]{"needs_auth", "quota_full"}) {
            Ledger.DestState state = new Ledger.DestState();
            state.state = value;
            state.backoffUntil = 12_000L;
            assertFalse(Engine.extendNetworkBackoff(state, 40_000L, 10_000L, "NETWORK"));
            assertEquals(value, state.state);
            assertEquals(12_000L, state.backoffUntil);
        }
    }

    @Test public void routeChangeReleasesOnlyOwnedNetworkHold() {
        Ledger.DestState network = new Ledger.DestState();
        Ledger.DestState limited = new Ledger.DestState();
        assertTrue(Engine.extendNetworkBackoff(network, 600_000L, 1_000L, "NETWORK"));
        assertTrue(Engine.extendNetworkBackoff(limited, 600_000L, 1_000L, "NETWORK"));
        // Even a rate limit with the exact same deadline replaces network ownership.
        Engine.rateLimitBackoff(limited, 600_000L);
        assertFalse(Engine.extendNetworkBackoff(limited, 700_000L, 2_000L, "NETWORK"));
        assertTrue(Engine.clearNetworkBackoff(network));
        assertNull(Engine.destHold(network, 2_000L));
        assertFalse(Engine.clearNetworkBackoff(limited));
        assertEquals("backoff", Engine.destHold(limited, 2_000L));
        assertEquals(600_000L, limited.backoffUntil);
    }

    @Test public void changedStateOrDeadlineAndUnknownPersistedHoldsAreNotCleared() {
        Ledger.DestState state = new Ledger.DestState();
        assertTrue(Engine.extendNetworkBackoff(state, 40_000L, 1_000L, "NETWORK"));
        state.backoffUntil = 50_000L;
        assertFalse(Engine.clearNetworkBackoff(state));
        assertEquals(50_000L, state.backoffUntil);
        assertFalse(Engine.extendNetworkBackoff(state, 60_000L, 2_000L, "NETWORK"));
        assertTrue(Engine.extendNetworkBackoff(state, 70_000L, 50_000L, "NETWORK"));
        state.state = "quota_full";
        assertFalse(Engine.clearNetworkBackoff(state));
        assertEquals(70_000L, state.backoffUntil);
    }

    @Test public void manualRequestCanReleaseNetworkHoldButNotRateLimit() {
        Ledger.DestState state = new Ledger.DestState();
        assertTrue(Engine.extendNetworkBackoff(state, 600_000L, 1_000L, "NETWORK"));
        assertTrue(Engine.clearNetworkBackoff(state));
        // A later failure is still free to establish a new network hold.
        assertTrue(Engine.extendNetworkBackoff(state, 700_000L, 2_000L, "NETWORK"));
        Engine.rateLimitBackoff(state, 800_000L);
        assertFalse(Engine.clearNetworkBackoff(state));
        assertEquals(800_000L, state.backoffUntil);
    }

    @Test public void routeRecoveryMakesLoneNetworkRetryEligibleWithoutResettingAttempts() {
        Ledger ledger = new Ledger("jdbc:h2:mem:networkBackoff");
        assertTrue(ledger.open());
        try {
            long network = deferred(ledger, "nas", "network", "NETWORK", 600_000L);
            long limited = deferred(ledger, "nas", "limited", "rate_limited", 600_000L);
            long other = deferred(ledger, "other", "network", "NETWORK", 600_000L);
            long later = deferred(ledger, "nas", "later", "NETWORK", 700_000L);
            long failed = deferred(ledger, "nas", "failed", "NETWORK", 600_000L);
            ledger.markState(failed, Ledger.FAILED, "NETWORK", "failed");
            assertEquals(1, ledger.undeferNetworkRetries("nas", 600_000L));
            Ledger.Item released = ledger.get(network);
            assertEquals(0L, released.nextAttemptAt);
            assertEquals(1, released.attempts);
            assertEquals(1, released.totalAttempts);
            assertEquals("NETWORK", released.attemptClass);
            assertEquals(600_000L, ledger.get(limited).nextAttemptAt);
            assertEquals(600_000L, ledger.get(other).nextAttemptAt);
            assertEquals(700_000L, ledger.get(later).nextAttemptAt);
            assertEquals(Ledger.FAILED, ledger.get(failed).state);
            assertEquals(600_000L, ledger.get(failed).nextAttemptAt);
        } finally {
            ledger.close();
        }
    }

    private static long deferred(Ledger ledger, String dest, String key, String error, long deadline) {
        Ledger.Item item = new Ledger.Item();
        item.destId = dest;
        item.lane = "archive";
        item.kind = "DVR_CLIP";
        item.logicalKey = key;
        item.remotePath = key;
        long id = ledger.insertIfAbsent(item);
        assertTrue(id > 0);
        ledger.markRetry(id, error, "failure", deadline, true);
        return id;
    }
}
