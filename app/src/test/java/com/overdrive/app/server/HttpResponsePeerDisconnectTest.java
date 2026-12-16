package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public class HttpResponsePeerDisconnectTest {

    private static final byte[] RESPONSE =
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static OutputStream failingTransport(IOException failure, boolean failOnFlush) {
        return new OutputStream() {
            @Override public void write(int b) throws IOException {
                if (!failOnFlush) throw failure;
            }

            @Override public void flush() throws IOException {
                if (failOnFlush) throw failure;
            }
        };
    }

    @Test
    public void bufferedResponseWriteRecognizesTheObservedBrokenPipe() throws IOException {
        IOException failure = new IOException("Broken pipe");
        GrowingBufferedOutputStream buffer =
                new GrowingBufferedOutputStream(failingTransport(failure, false));
        MarkerHeaderOutputStream response = new MarkerHeaderOutputStream(buffer);
        response.write(RESPONSE);
        try {
            response.flush();
            fail("Expected the response transport to throw");
        } catch (IOException e) {
            assertSame(failure, e);
            assertTrue(buffer.isPeerDisconnect(e));
            assertFalse(buffer.isPeerDisconnect(new IOException("Broken pipe")));
        }
    }

    @Test
    public void largeResponseWriteRecognizesConnectionReset() throws IOException {
        IOException failure = new SocketException("Connection reset");
        GrowingBufferedOutputStream buffer =
                new GrowingBufferedOutputStream(failingTransport(failure, false));
        try {
            buffer.write(new byte[GrowingBufferedOutputStream.CAPACITY]);
            fail("Expected the direct transport write to throw");
        } catch (IOException e) {
            assertSame(failure, e);
            assertTrue(buffer.isPeerDisconnect(e));
        }
    }

    @Test
    public void underlyingFlushRecognizesResetByPeer() throws IOException {
        IOException failure = new SocketException("Connection reset by peer");
        GrowingBufferedOutputStream buffer =
                new GrowingBufferedOutputStream(failingTransport(failure, true));
        buffer.write(1);
        try {
            buffer.flush();
            fail("Expected the transport flush to throw");
        } catch (IOException e) {
            assertSame(failure, e);
            assertTrue(buffer.isPeerDisconnect(e));
        }
    }

    @Test
    public void unrelatedAndUnrecognizedFailuresAreNotClassifiedAsPeerDisconnects() {
        IOException failure = new SocketException("Socket closed");
        GrowingBufferedOutputStream buffer =
                new GrowingBufferedOutputStream(failingTransport(failure, false));
        assertFalse(buffer.isPeerDisconnect(new IOException("Broken pipe")));
        assertFalse(buffer.isPeerDisconnect(null));
        try {
            buffer.write(new byte[GrowingBufferedOutputStream.CAPACITY]);
            fail("Expected the transport failure");
        } catch (IOException e) {
            assertSame(failure, e);
            assertFalse(buffer.isPeerDisconnect(e));
        }
    }
}
