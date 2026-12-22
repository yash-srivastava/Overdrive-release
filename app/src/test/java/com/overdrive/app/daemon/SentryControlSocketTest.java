package com.overdrive.app.daemon;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class SentryControlSocketTest {
    private static final class ProbeSocket extends Socket {
        private final InputStream input;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private boolean closed;

        ProbeSocket(InputStream input) {
            this.input = input;
        }

        @Override public void setSoTimeout(int timeout) {}
        @Override public InputStream getInputStream() { return input; }
        @Override public OutputStream getOutputStream() { return output; }
        @Override public synchronized void close() { closed = true; }
    }

    @Test public void successfulProbeClosesSocket() {
        ProbeSocket socket = new ProbeSocket(new ByteArrayInputStream(
                "OK:PONG\n".getBytes(StandardCharsets.UTF_8)));
        assertTrue(SentryDaemon.pingControlSocket(socket));
        assertTrue(socket.closed);
        assertEquals("PING" + System.lineSeparator(), new String(socket.output.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test public void timeoutClosesProbeSocket() {
        ProbeSocket socket = new ProbeSocket(new InputStream() {
            @Override public int read() throws IOException { throw new SocketTimeoutException(); }
        });
        assertFalse(SentryDaemon.pingControlSocket(socket));
        assertTrue(socket.closed);
    }

    @Test public void unrelatedReplyIsNotAHealthyDaemon() {
        ProbeSocket socket = new ProbeSocket(new ByteArrayInputStream(
                "NOT PONG\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(SentryDaemon.pingControlSocket(socket));
        assertTrue(socket.closed);
    }

    @Test public void acceptedClientIsClosedOnEveryControlLoopPath() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/daemon/SentryDaemon.java";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String source = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        assertTrue(source.contains("try (java.net.Socket client = controlSocket.accept()) {"));
    }

    @Test public void singletonSocketIsClaimedBeforeContextInitialization() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/daemon/SentryDaemon.java";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String source = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        int mainStart = source.indexOf("public static void main(String[] args)");
        int mainEnd = source.indexOf("private static String uidToName", mainStart);
        assertTrue("SentryDaemon main method must be present", mainStart >= 0 && mainEnd > mainStart);

        String main = source.substring(mainStart, mainEnd);
        int socketClaim = main.indexOf("if (!startControlSocket())");
        assertTrue("The control socket must be claimed before daemon initialization", socketClaim >= 0);
        assertTrue("The PID must be written only after the socket is claimed",
                main.indexOf("writePidFile();") > socketClaim);
        assertTrue("The app context must be created only after the socket is claimed",
                main.indexOf("Context context = createAppContext()") > socketClaim);
        assertTrue("Device state must not change before the socket is claimed",
                main.indexOf("enableWifi();") > socketClaim);
    }

}
