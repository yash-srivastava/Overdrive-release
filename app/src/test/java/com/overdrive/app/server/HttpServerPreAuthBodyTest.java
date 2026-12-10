package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/**
 * A body over 64 KB is read only for a caller its route admits; a refused caller gets the route's
 * own refusal with the body unread. Small bodies, public routes and admitted callers read as before.
 */
public class HttpServerPreAuthBodyTest {

    /** Request bytes, then an endless body of 'x', counting what the server takes. */
    private static final class Wire extends InputStream {
        private final byte[] head;
        private final long bodyBytes;
        long consumed;

        Wire(String head, long bodyBytes) {
            this.head = head.getBytes(StandardCharsets.ISO_8859_1);
            this.bodyBytes = bodyBytes;
        }

        Wire(byte[] head) {
            this.head = head;
            this.bodyBytes = 0;
        }

        @Override public int read() {
            if (consumed >= head.length + bodyBytes) return -1;
            int b = consumed < head.length ? head[(int) consumed] & 0xff : 'x';
            consumed++;
            return b;
        }

        @Override public int read(byte[] b, int off, int len) {
            if (len == 0) return 0;
            int n = 0;
            while (n < len) {
                int v = read();
                if (v < 0) break;
                b[off + n++] = (byte) v;
            }
            return n == 0 ? -1 : n;
        }

        int headLength() { return head.length; }
    }

    /** handleClient's socket: the wire as input, the reply captured. */
    private static final class FakeSocket extends Socket {
        final Wire in;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final InetSocketAddress remote;
        boolean closed;

        FakeSocket(Wire in, String peer) throws Exception {
            this.in = in;
            this.remote = new InetSocketAddress(InetAddress.getByName(peer), 50123);
        }

        @Override public InputStream getInputStream() { return in; }
        @Override public OutputStream getOutputStream() { return out; }
        @Override public InetAddress getInetAddress() { return remote.getAddress(); }
        @Override public SocketAddress getRemoteSocketAddress() { return remote; }
        @Override public int getPort() { return remote.getPort(); }
        @Override public int getLocalPort() { return 8080; }
        @Override public InetAddress getLocalAddress() { return InetAddress.getLoopbackAddress(); }
        @Override public void setSoTimeout(int timeout) {}
        @Override public void setTcpNoDelay(boolean on) {}
        @Override public synchronized void close() { closed = true; }
        @Override public boolean isClosed() { return closed; }

        String reply() { return new String(out.toByteArray(), StandardCharsets.UTF_8); }
    }

    private static FakeSocket serve(Wire wire, String peer) throws Exception {
        FakeSocket socket = new FakeSocket(wire, peer);
        Method handle = HttpServer.class.getDeclaredMethod("handleClient", Socket.class);
        handle.setAccessible(true);
        handle.invoke(new HttpServer(8080), socket);
        assertTrue(socket.closed);
        return socket;
    }

    private static String post(String target, String extraHeaders, long length) {
        return post(target, "192.168.43.1:8080", extraHeaders, length);
    }

    private static String post(String target, String host, String extraHeaders, long length) {
        return "POST " + target + " HTTP/1.1\r\nHost: " + host + "\r\n" + extraHeaders
                + "Content-Type: application/octet-stream\r\nContent-Length: " + length + "\r\n\r\n";
    }

    /** What the route's own check sends this caller, for comparison. */
    private static String routeRefusal(String path, String peer, boolean jwtOnly) throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        MarkerHeaderOutputStream marked = new MarkerHeaderOutputStream(raw);
        boolean admitted = jwtOnly
                ? AuthMiddleware.checkJwtOnly(path, null, null, marked)
                : AuthMiddleware.checkAuth(path, null, null, marked,
                        new InetSocketAddress(InetAddress.getByName(peer), 50123), false, null, 8080,
                        "192.168.43.1:8080");
        assertFalse(admitted);
        marked.flush();
        return new String(raw.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test public void anOversizedBodyFromACallerTheRouteRefusesIsNotRead() throws Exception {
        long declared = 20L * 1024 * 1024; // within the backup import's 32 MiB limit
        Wire wire = new Wire(post("/api/backup/import", "", declared), declared);
        FakeSocket socket = serve(wire, "192.168.43.20");
        assertTrue(socket.reply(), socket.reply().startsWith("HTTP/1.1 401 "));
        assertEquals(routeRefusal("/api/backup/import", "192.168.43.20", false), socket.reply());
        // The head and at most one 2 KB read-ahead fill; none of the 20 MB.
        assertTrue("consumed " + wire.consumed,
                wire.consumed <= wire.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);

        // A JWT-only route refuses with its own reply too, an invalid token included.
        Wire jwtOnly = new Wire(post("/api/remote-access/config", "Cookie: byd_session=not-a-jwt\r\n",
                200_000), 200_000);
        FakeSocket refused = serve(jwtOnly, "192.168.43.20");
        assertTrue(refused.reply().startsWith("HTTP/1.1 401 "));
        assertTrue(jwtOnly.consumed <= jwtOnly.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
    }

    @Test public void aSmallBodyIsStillReadBeforeTheSameRefusal() throws Exception {
        Wire wire = new Wire(post("/api/backup/import", "", 1024), 1024);
        FakeSocket socket = serve(wire, "192.168.43.20");
        assertEquals(routeRefusal("/api/backup/import", "192.168.43.20", false), socket.reply());
        assertEquals(wire.headLength() + 1024, wire.consumed);

        Wire limit = new Wire(post("/api/backup/import", "", HttpServer.PRE_AUTH_BODY_BYTES),
                HttpServer.PRE_AUTH_BODY_BYTES);
        serve(limit, "192.168.43.20");
        assertEquals(limit.headLength() + HttpServer.PRE_AUTH_BODY_BYTES, limit.consumed);
    }

    @Test public void aChunkedBodyIsRefusedBeforeTheChunkThatPassesSixtyFourKb() throws Exception {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.write(("POST /api/backup/import HTTP/1.1\r\nHost: 192.168.43.1:8080\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        int headLength = request.size();
        byte[] chunk = new byte[30_000];
        java.util.Arrays.fill(chunk, (byte) 'y');
        for (int i = 0; i < 10; i++) {
            request.write("7530\r\n".getBytes(StandardCharsets.ISO_8859_1));
            request.write(chunk);
            request.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        request.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        Wire wire = new Wire(request.toByteArray());
        FakeSocket socket = serve(wire, "192.168.43.20");
        assertEquals(routeRefusal("/api/backup/import", "192.168.43.20", false), socket.reply());
        // Two 30,000-byte chunks fit in 64 KB; the third is refused before its data is read.
        long beforeThirdData = headLength + 2L * (6 + 30_000 + 2) + 6;
        assertTrue("consumed " + wire.consumed,
                wire.consumed <= beforeThirdData + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
    }

    /** The kernel's socket table with the fake loopback client's row (port 50123 to 8080) owned by {@code uid}. */
    private static void peerOwnedBy(int uid) throws Exception {
        java.io.File table = java.io.File.createTempFile("tcp6", null);
        table.deleteOnExit();
        String row = String.format("   0: 0000000000000000FFFF00000100007F:%04X 0000000000000000FFFF00000100007F:%04X 01"
                + " 00000000:00000000 00:00000000 00000000 %5d        0 4242 1 0 20 4 30 10 -1\n", 50123, 8080, uid);
        java.nio.file.Files.write(table.toPath(), ("  sl  local_address remote_address st\n" + row)
                .getBytes(StandardCharsets.US_ASCII));
        PeerUid.setTablesForTest(table.getPath());
        OverDriveApps.setPackagesForTest(new LoopbackPeerAuthTest.FakePackages());
    }

    @org.junit.After public void restorePeers() {
        PeerUid.setTablesForTest((String[]) null);
        OverDriveApps.setPackagesForTest(null);
    }

    @Test public void callersTheRouteAdmitsAndPublicRoutesStillHaveTheirBodiesRead() throws Exception {
        long declared = 300_000;
        // OverDrive's app over loopback with no tunnel headers: the loopback rule admits it, so it is
        // read; the route then answers as before (no such route: 404).
        peerOwnedBy(LoopbackPeerAuthTest.MAIN_APP);
        Wire local = new Wire(post("/api/no-such-route", "127.0.0.1:8080", "", declared), declared);
        FakeSocket admitted = serve(local, "127.0.0.1");
        assertEquals(local.headLength() + declared, local.consumed);
        assertTrue(admitted.reply(), admitted.reply().startsWith("HTTP/1.1 404 "));

        // The same request from the shell UID (adb shell, a tunnel helper) has no session: refused unread.
        peerOwnedBy(OverDriveApps.SHELL_UID);
        Wire shell = new Wire(post("/api/no-such-route", "127.0.0.1:8080", "", declared), declared);
        assertTrue(serve(shell, "127.0.0.1").reply().startsWith("HTTP/1.1 401 "));
        assertTrue(shell.consumed <= shell.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
        peerOwnedBy(LoopbackPeerAuthTest.MAIN_APP);

        // A tunnel header turns the loopback rule off: refused unread.
        Wire tunnel = new Wire(post("/api/no-such-route", "127.0.0.1:8080", "X-Forwarded-For: 203.0.113.9\r\n",
                declared), declared);
        assertTrue(serve(tunnel, "127.0.0.1").reply().startsWith("HTTP/1.1 401 "));
        assertTrue(tunnel.consumed <= tunnel.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);

        // Public routes take no credential and are read as before (within the shared budget).
        Wire shared = new Wire(post("/shared/missing-asset.js", "", declared), declared);
        FakeSocket asset = serve(shared, "192.168.43.20");
        assertEquals(shared.headLength() + declared, shared.consumed);
        assertTrue(asset.reply(), asset.reply().startsWith("HTTP/1.1 404 "));
    }

    @Test public void largePublicBodiesShareABudget() throws Exception {
        Field field = HttpServer.class.getDeclaredField("unverifiedBodyBytes");
        field.setAccessible(true);
        AtomicLong inFlight = (AtomicLong) field.get(null);
        long declared = 300_000;
        inFlight.addAndGet(HttpServer.UNVERIFIED_BODY_BUDGET_BYTES - 100_000);
        try {
            Wire busy = new Wire(post("/shared/missing-asset.js", "", declared), declared);
            FakeSocket socket = serve(busy, "192.168.43.20");
            assertTrue(socket.reply(), socket.reply().startsWith("HTTP/1.1 503 "));
            assertTrue(busy.consumed <= busy.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
        } finally {
            inFlight.addAndGet(-(HttpServer.UNVERIFIED_BODY_BUDGET_BYTES - 100_000));
        }
        // Every reservation is returned when its request ends.
        serve(new Wire(post("/shared/missing-asset.js", "", declared), declared), "192.168.43.20");
        assertEquals(0L, inFlight.get());
    }

    @Test public void aMalformedRequestLineWithALargeBodyIsAnsweredUnread() throws Exception {
        Wire wire = new Wire("PUT\r\nHost: 192.168.43.1:8080\r\nContent-Length: 500000\r\n\r\n", 500_000);
        FakeSocket socket = serve(wire, "192.168.43.20");
        assertTrue(socket.reply(), socket.reply().startsWith("HTTP/1.1 400 Bad Request"));
        assertTrue(wire.consumed <= wire.headLength() + HttpServer.REQUEST_INPUT_BUFFER_BYTES);
    }

    @Test public void chunkedReaderAsksTheGateOnceBeforeThePassingChunk() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        for (int i = 0; i < 5; i++) {
            wire.write("4000\r\n".getBytes(StandardCharsets.ISO_8859_1)); // 16 KB chunks
            byte[] data = new byte[0x4000];
            java.util.Arrays.fill(data, (byte) ('a' + i));
            wire.write(data);
            wire.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        wire.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        byte[] bytes = wire.toByteArray();
        String ungated = HttpRequestHead.readChunkedUtf8Body(new ByteArrayInputStream(bytes), 1 << 20);
        long[] asked = new long[2];
        String gated = HttpRequestHead.readChunkedUtf8Body(new ByteArrayInputStream(bytes), 1 << 20, 64 * 1024,
                total -> { asked[asked[0] == 0 ? 0 : 1] = total; return true; });
        assertEquals(ungated, gated);
        assertEquals(5L * 0x4000, asked[0]); // the fifth chunk takes the body past 64 KB
        try {
            HttpRequestHead.readChunkedUtf8Body(new ByteArrayInputStream(bytes), 1 << 20, 64 * 1024,
                    total -> false);
            throw new AssertionError("refused");
        } catch (HttpRequestHead.BodyRefused expected) {
            // refused before the fifth chunk's data
        }
        // A body that never passes the size never asks.
        assertEquals(ungated, HttpRequestHead.readChunkedUtf8Body(new ByteArrayInputStream(bytes), 1 << 20,
                5 * 0x4000, total -> { throw new IOException("asked"); }));
    }
}
