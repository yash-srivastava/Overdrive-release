package com.overdrive.app.remoteaccess;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class PreheatSessionClaimTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final String boot = UUID.randomUUID().toString();

    @Test public void transportsShareOneDecisionAndRestartCannotReclaim() throws Exception {
        Path ledger = folder.getRoot().toPath().resolve("ledger");
        PreheatSessionClaim localThenCloud = new PreheatSessionClaim();
        assertTrue(localThenCloud.reserve(ledger, boot, 11));
        assertTrue(localThenCloud.reserve(ledger, boot, 11));
        assertFalse(new PreheatSessionClaim().reserve(ledger, boot, 11));
        assertTrue(new PreheatSessionClaim().reserve(ledger, boot, 12));
        assertFalse(new PreheatSessionClaim().reserve(ledger, boot, 11));
        assertTrue(new PreheatSessionClaim().reserve(ledger, UUID.randomUUID().toString(), 11));
    }

    @Test public void concurrentDecisionsHaveExactlyOneOwner() throws Exception {
        Path ledger = folder.getRoot().toPath().resolve("ledger");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                start.await();
                return new PreheatSessionClaim().reserve(ledger, boot, 11);
            };
            Future<Boolean> first = workers.submit(attempt), second = workers.submit(attempt);
            start.countDown();
            assertNotEquals(first.get(), second.get());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test public void corruptLedgerBlocksAndAnInterruptedReplacementCannotErasePriorClaim() throws Exception {
        Path ledger = folder.getRoot().toPath().resolve("ledger");
        assertTrue(new PreheatSessionClaim().reserve(ledger, boot, 42));
        Files.write(ledger.resolveSibling("ledger.next"), "partial".getBytes(StandardCharsets.US_ASCII));
        assertFalse(new PreheatSessionClaim().reserve(ledger, boot, 42));
        Files.write(ledger, "partial".getBytes(StandardCharsets.US_ASCII));
        assertFalse(new PreheatSessionClaim().reserve(ledger, boot, 43));
    }
}
