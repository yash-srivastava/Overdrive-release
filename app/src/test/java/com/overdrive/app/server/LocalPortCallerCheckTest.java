package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The camera daemon's command port (19876) runs every command for the main app and only
 * {@link TcpCommandServer#SHELL_COMMANDS} for the shell UID; its cabin-audio port (19878) takes only
 * the main app. Any other caller, or one whose UID cannot be read, is closed before anything is read
 * or the app's audio client is evicted.
 */
public class LocalPortCallerCheckTest {

    private static final int COMMAND_PORT = 19876;
    private final Map<Integer, String> rows = new LinkedHashMap<>();
    private File table;

    @Before public void fakes() throws Exception {
        OverDriveApps.setPackagesForTest(new LoopbackPeerAuthTest.FakePackages());
        table = File.createTempFile("tcp6", null);
        table.deleteOnExit();
        PeerUid.setTablesForTest(table.getPath());
    }

    @After public void restore() {
        PeerUid.setTablesForTest((String[]) null);
        OverDriveApps.setPackagesForTest(null);
        table.delete();
    }

    private static InetAddress loopback() throws Exception {
        return InetAddress.getByName("127.0.0.1");
    }

    /** The kernel's row for a loopback client at {@code peerPort} connected to {@code serverPort}; none for UNKNOWN. */
    private void own(int peerPort, int serverPort, int uid) throws Exception {
        if (uid == PeerUid.UNKNOWN) {
            rows.remove(peerPort);
        } else {
            rows.put(peerPort, String.format("%4d: 0000000000000000FFFF00000100007F:%04X"
                    + " 0000000000000000FFFF00000100007F:%04X 01 00000000:00000000 00:00000000 00000000 %5d"
                    + "        0 %d 1 0 20 4 30 10 -1\n", rows.size(), peerPort, serverPort, uid, 4242 + peerPort));
        }
        Files.write(table.toPath(), ("  sl  local_address remote_address st\n" + String.join("", rows.values()))
                .getBytes(StandardCharsets.US_ASCII));
    }

    // ---- 19876 ----

    /** handleClient's socket: the lines as input, the replies captured. */
    private static final class FakeSocket extends Socket {
        final ByteArrayInputStream in;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final int peerPort;
        boolean closed;

        FakeSocket(int peerPort, String lines) {
            this.peerPort = peerPort;
            this.in = new ByteArrayInputStream(lines.getBytes(StandardCharsets.UTF_8));
        }

        @Override public InputStream getInputStream() { return in; }
        @Override public OutputStream getOutputStream() { return out; }
        @Override public InetAddress getInetAddress() {
            try { return loopback(); } catch (Exception e) { throw new IllegalStateException(e); }
        }
        @Override public int getPort() { return peerPort; }
        @Override public InetAddress getLocalAddress() { return getInetAddress(); }
        @Override public int getLocalPort() { return COMMAND_PORT; }
        @Override public SocketAddress getRemoteSocketAddress() { return new InetSocketAddress(getInetAddress(), peerPort); }
        @Override public synchronized void close() { closed = true; }
        @Override public boolean isClosed() { return closed; }

        String[] replies() {
            String all = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            return all.isEmpty() ? new String[0] : all.split("\\R");
        }
    }

    private FakeSocket command(int uid, String lines) throws Exception {
        int peerPort = 50000 + rows.size();
        own(peerPort, COMMAND_PORT, uid);
        FakeSocket socket = new FakeSocket(peerPort, lines);
        Method handle = TcpCommandServer.class.getDeclaredMethod("handleClient", Socket.class);
        handle.setAccessible(true);
        handle.invoke(new TcpCommandServer(COMMAND_PORT), socket);
        assertTrue(socket.closed);
        return socket;
    }

    @Test public void otherCallersGetNoReplyAndNothingIsRead() throws Exception {
        String ping = "{\"cmd\":\"ping\"}\n";
        for (int uid : new int[]{LoopbackPeerAuthTest.OTHER_APP, LoopbackPeerAuthTest.LAUNCHER,
                LoopbackPeerAuthTest.IMPOSTOR, 0, 1000, PeerUid.UNKNOWN}) {
            FakeSocket socket = command(uid, ping);
            assertEquals("uid " + uid, 0, socket.replies().length);
            assertEquals("uid " + uid, ping.length(), socket.in.available());
        }
    }

    @Test public void theMainAppGetsEveryCommandButAnHttpRequestCloses() throws Exception {
        String[] replies = command(LoopbackPeerAuthTest.MAIN_APP,
                "{\"cmd\":\"ping\"}\n{\"cmd\":\"setOutput\"}\n").replies();
        assertEquals(2, replies.length);
        assertTrue(replies[0], replies[0].contains("pong"));
        assertTrue(replies[1], replies[1].contains("\"status\":\"ok\""));

        FakeSocket http = command(LoopbackPeerAuthTest.MAIN_APP,
                "POST / HTTP/1.1\r\nHost: 127.0.0.1:19876\r\n\r\n{\"cmd\":\"ping\"}\n");
        assertEquals(0, http.replies().length);
    }

    @Test public void theShellGetsOnlyTheCommandsItsToolsSend() throws Exception {
        String[] replies = command(OverDriveApps.SHELL_UID,
                "{\"cmd\":\"disableSurveillance\"}\n{\"cmd\":\"getFrame\"}\n{\"cmd\":\"ping\"}\n").replies();
        assertEquals(3, replies.length);
        assertTrue(replies[0], replies[0].contains("Not permitted for this caller"));
        assertTrue(replies[1], replies[1].contains("Not permitted for this caller"));
        assertTrue(replies[2], replies[2].contains("pong"));
        // One log slot for all of the shell's refused commands, and the command shown on one line.
        assertFalse(IpcCallerPolicy.logNow(OverDriveApps.SHELL_UID, "tcp-shell-cmd", System.currentTimeMillis()));
        assertEquals("a?b?...", TcpCommandServer.forLog("a\nb\u0085cd", 4));

        // The DiLink 5 dashcam probe (adb shell) stops the daemon here.
        Matcher sent = Pattern.compile("\\{\"cmd\":\"(\\w+)\"").matcher(read("tools/dilink5/od_dashcam_probe.sh"));
        int found = 0;
        for (; sent.find(); found++) {
            assertTrue(sent.group(1), TcpCommandServer.SHELL_COMMANDS.contains(sent.group(1)));
        }
        assertTrue(found > 0);
        assertTrue(TcpCommandServer.SHELL_COMMANDS.contains("shutdown"));
    }

    // ---- 19878 ----

    private Socket connect(int port, int uid) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (true) {
            Socket socket = new Socket();
            socket.bind(new InetSocketAddress(loopback(), 0));
            own(socket.getLocalPort(), port, uid);
            try {
                socket.connect(new InetSocketAddress(loopback(), port), 1000);
                return socket;
            } catch (ConnectException notListeningYet) {
                socket.close();
                if (System.currentTimeMillis() > deadline) throw notListeningYet;
                Thread.sleep(20);
            }
        }
    }

    private static Socket activeClient(AacIngestServer server) throws Exception {
        Field field = AacIngestServer.class.getDeclaredField("activeClient");
        field.setAccessible(true);
        return (Socket) field.get(server);
    }

    // Binds the real port on 127.0.0.1, so it fails if something on this machine already holds 19878.
    @Test public void theAudioPortClosesOtherCallersWithoutDroppingTheApp() throws Exception {
        AacIngestServer server = new AacIngestServer();
        Thread accept = new Thread(server, "AacIngestTest");
        accept.setDaemon(true);
        accept.start();
        try (Socket app = connect(AacIngestServer.PORT, LoopbackPeerAuthTest.MAIN_APP)) {
            Socket active = null;
            for (long end = System.currentTimeMillis() + 3000; active == null && System.currentTimeMillis() < end; ) {
                active = activeClient(server);
                if (active == null) Thread.sleep(10);
            }
            assertNotNull("the app's client was not taken", active);

            for (int uid : new int[]{LoopbackPeerAuthTest.OTHER_APP, OverDriveApps.SHELL_UID, PeerUid.UNKNOWN}) {
                // The server drops a client silent for 5 s: a LISTENER_ONLY frame (length 4, type 4) each round.
                app.getOutputStream().write(new byte[]{0, 0, 0, 4, 0, 0, 0, 4});
                try (Socket other = connect(AacIngestServer.PORT, uid)) {
                    other.setSoTimeout(3000);
                    assertEquals("uid " + uid, -1, other.getInputStream().read());
                }
                assertSame("uid " + uid, active, activeClient(server));
                assertFalse("uid " + uid, active.isClosed());
            }
        } finally {
            server.stop();
            accept.join(5000);
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
