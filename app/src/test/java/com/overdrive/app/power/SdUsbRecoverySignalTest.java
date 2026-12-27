package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SdUsbRecoverySignalTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void requestIsConsumedOnceAndAcknowledged() throws Exception {
        File request = new File(tmp.getRoot(), "request");
        File ack = new File(tmp.getRoot(), "ack");
        assertTrue(SdUsbRecoverySignal.writeRequest(request, ack, 1234L));
        assertEquals(1234L, SdUsbRecoverySignal.consumeRequest(request, ack, 1235L, 30_000L));
        assertEquals(-1L, SdUsbRecoverySignal.consumeRequest(request, ack, 1235L, 30_000L));
        assertTrue(SdUsbRecoverySignal.acknowledge(ack, 1234L, true));
        assertEquals("OK", SdUsbRecoverySignal.readAcknowledgement(ack, 1234L));
        assertNull(SdUsbRecoverySignal.readAcknowledgement(ack, 1235L));
    }

    @Test
    public void prepareRequestIsConsumedOnceAndAcknowledgedReady() throws Exception {
        File request = new File(tmp.getRoot(), "prepare-request");
        File ack = new File(tmp.getRoot(), "prepare-ack");
        assertTrue(SdUsbRecoverySignal.writeRequest(request, ack, 1234L));
        assertEquals(1234L, SdUsbRecoverySignal.consumeRequest(request, ack, 1235L, 30_000L));
        assertEquals(-1L, SdUsbRecoverySignal.consumeRequest(request, ack, 1235L, 30_000L));
        assertTrue(SdUsbRecoverySignal.acknowledge(ack, 1234L, "READY"));
        assertEquals("READY", SdUsbRecoverySignal.readAcknowledgement(ack, 1234L));
    }

    @Test
    public void staleRequestsAreDiscarded() throws Exception {
        File request = new File(tmp.getRoot(), "request");
        File ack = new File(tmp.getRoot(), "ack");
        Files.write(request.toPath(), "1234".getBytes(StandardCharsets.US_ASCII));
        assertEquals(-1L, SdUsbRecoverySignal.consumeRequest(request, ack, 40_000L, 30_000L));
        assertFalse(request.exists());
    }
}
